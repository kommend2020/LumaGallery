package com.luma.gallery.data

import android.content.Context
import android.net.Uri
import com.luma.gallery.model.MediaItem
import java.io.File
import java.util.Locale

/**
 * 相册修复：把「只剩一张空卡片」的系统相册，重新和磁盘上的目录对上，并把文件装回去。
 *
 * 背景：`.nomedia` 反复开关之后，媒体库里那批文件可能整批不见了，
 * 相册卡片还在（`bucket:<旧 id>`），但既没有名字也没有内容，显示成「未命名」。
 * 文件其实一直在磁盘上。
 *
 * 两条路，先后都走：
 *
 * **A. 反推 bucketId。** MediaStore 的 `BUCKET_ID` 是<b>父目录全路径</b>的 `String.hashCode()`，
 * 不是目录名的哈希（v1.7.3 只算了目录名，所以永远对不上）。这里把「全路径小写 / 原样 /
 * 带末尾斜杠 / 无符号」等十来种写法都算一遍，用你手里那些还活着的相册当样本投票，
 * 谁能解释最多空卡片就用谁。对上之后卡片身份、名字、所属文件夹都不用变。
 *
 * **B. 对不上就按目录直接重建。** 判据很简单也更可靠：某个目录里的文件，
 * 系统索引里**一条都没有**——那这个目录就是被媒体库弄丢的那批。
 * 直接按目录名建一张相册，把文件从磁盘读回来。不依赖任何哈希。
 *
 * 全程只读磁盘 + 只往列表里**加**数据，不删任何文件，也不删任何用户相册。
 */
object AlbumRepair {

    private const val MAX_IMPORT = 30000
    private const val MAX_NEW_ALBUMS = 200

    data class Report(
        val scannedFiles: Int,
        val indexedFiles: Int,
        val hiddenDirs: Int,
        val orphanAlbums: Int,
        val lostDirs: Int,
        val recoveredAlbums: Int,
        val renamedAlbums: Int,
        val createdAlbums: Int,
        val importedFiles: Int,
        val matchedBy: String,
        /** 还带着 .nomedia 的目录（给人看的相对路径），要能指名道姓地说出来 */
        val hiddenDirList: List<String> = emptyList(),
        val notes: List<String> = emptyList()
    ) {
        fun text(): String {
            val sb = StringBuilder()
            sb.append("磁盘上扫到 ").append(scannedFiles).append(" 个文件")
            if (hiddenDirs > 0) sb.append("，其中 ").append(hiddenDirs).append(" 个目录还带着 .nomedia")
            sb.append("\n系统索引里现有 ").append(indexedFiles).append(" 条")
            sb.append("\n只剩空卡片、没有内容的相册：").append(orphanAlbums).append(" 个")
            sb.append("\n系统索引里一条都没有的目录：").append(lostDirs).append(" 个")
            sb.append("\n匹配方式：").append(matchedBy)
            sb.append("\n\n恢复了 ").append(recoveredAlbums).append(" 个相册")
            sb.append("，装回 ").append(importedFiles).append(" 个文件")
            if (createdAlbums > 0) sb.append("\n其中按目录新建 ").append(createdAlbums).append(" 个相册")
            if (renamedAlbums > 0) sb.append("\n补上名字 ").append(renamedAlbums).append(" 个")
            if (hiddenDirList.isNotEmpty()) {
                sb.append("\n\n还有 ").append(hiddenDirList.size).append(" 个目录带着 .nomedia：")
                sb.append("\n这些目录里的内容在 Luma 里能看到，但在系统相册、文件管理器等")
                sb.append("别的应用里仍然是隐藏的。具体是：")
                hiddenDirList.take(15).forEach { sb.append("\n· ").append(it) }
                if (hiddenDirList.size > 15) {
                    sb.append("\n· …等 ").append(hiddenDirList.size).append(" 个")
                }
                sb.append("\n\n点下面的「解除这些目录的隐藏」，Luma 会删掉这些目录里的")
                sb.append(" .nomedia 并重新扫描一次；之后它们在别的应用里也会重新出现。")
                sb.append("\n如果这些目录本来就该保持隐藏，点「知道了」即可，什么都不用做。")
            }
            if (notes.isNotEmpty()) {
                sb.append("\n\n")
                notes.forEach { sb.append("· ").append(it).append("\n") }
            }
            return sb.toString().trim()
        }
    }

    data class Outcome(
        val extraItems: List<MediaItem>,
        val newTags: List<BucketTag>,
        val report: Report
    )

    /** 与 [candidateIds] 一一对应，用来在结果里说清「靠哪种写法对上的」 */
    private val LABELS = listOf(
        "目录全路径（小写）",
        "目录全路径（原样）",
        "目录全路径（小写）+ 末尾斜杠",
        "存储根 + 相对路径（小写）",
        "/sdcard/ + 相对路径（小写）",
        "相对路径（小写）",
        "目录名（小写）",
        "目录名（原样）",
        "目录全路径（小写，按无符号解析）",
        "目录名（小写，按无符号解析）",
        "相对路径（原样）"
    )

    /**
     * 一个目录可能对应的 bucketId 候选。
     *
     * Android 各代 / 各 ROM 的算法不完全一样，但都是这几种字符串的 `hashCode()`：
     * 主流是 `父目录全路径.toLowerCase().hashCode()`；少数用原样大小写、
     * 或 `/sdcard/...` 这种别名路径；还有的把它当无符号数存。
     */
    internal fun candidateIds(absDir: String): List<Long> {
        val abs = absDir.trimEnd('/')
        val name = File(abs).name
        val rel = Nomedia.relDirOf(abs).trimEnd('/')
        val root = DiskIndex.storageRoot()?.absolutePath?.trimEnd('/') ?: "/storage/emulated/0"
        val lower = abs.lowercase(Locale.ROOT)
        val relLower = rel.lowercase(Locale.ROOT)
        fun signed(s: String) = s.hashCode().toLong()
        fun unsigned(s: String) = s.hashCode().toLong() and 0xFFFFFFFFL
        return listOf(
            signed(lower),
            signed(abs),
            signed("$lower/"),
            signed((root + "/" + rel).lowercase(Locale.ROOT)),
            signed("/sdcard/$relLower"),
            signed(relLower),
            signed(name.lowercase(Locale.ROOT)),
            signed(name),
            unsigned(lower),
            unsigned(name.lowercase(Locale.ROOT)),
            signed(rel)
        )
    }

    fun run(
        ctx: Context,
        items: List<MediaItem>,
        tags: Collection<BucketTag>,
        scan: DiskIndex.Scan
    ): Outcome {
        val notes = ArrayList<String>()
        val extra = ArrayList<MediaItem>()
        val newTags = ArrayList<BucketTag>()

        if (scan.count == 0) {
            return Outcome(
                emptyList(), emptyList(),
                Report(0, items.size, scan.hiddenDirs.size, 0, 0, 0, 0, 0, 0,
                    "无法读取存储（缺权限）", emptyList())
            )
        }

        // 已经在列表里的文件（按绝对路径判定），用来去重；id 用来避免撞号
        val present = HashSet<String>(items.size * 2)
        val usedItemIds = HashSet<Long>(items.size * 2)
        val liveBuckets = HashSet<Long>()
        for (m in items) {
            usedItemIds.add(m.id)
            liveBuckets.add(m.bucketId)
            val dir = Nomedia.absoluteDirOf(m) ?: continue
            present.add("$dir/${m.name}".lowercase(Locale.ROOT))
        }
        val ledger = IdLedger.load(ctx)

        val bucketTags = tags.filter { it.key.startsWith("bucket:") }
        val orphan = bucketTags.filter { t ->
            val id = t.key.removePrefix("bucket:").toLongOrNull() ?: return@filter false
            !liveBuckets.contains(id)
        }

        val allDirs = scan.byPath.entries.filter { it.value.isNotEmpty() }
        fun isPresent(f: File) = present.contains(f.absolutePath.lowercase(Locale.ROOT))

        // 目录分三类：系统索引里全覆盖 / 全丢 / 只丢一部分
        val lostDirs = ArrayList<Pair<String, List<File>>>()
        for ((dir, files) in allDirs) {
            var hit = 0
            for (f in files) if (isPresent(f)) hit++
            if (hit == 0) lostDirs.add(dir to files)
        }

        // ---- A. 投票选出能解释最多空卡片的写法 ----
        var bestHits = 0
        var bestLabel = ""
        var bestMap: Map<Long, String>? = null
        if (orphan.isNotEmpty() && allDirs.isNotEmpty()) {
            val perDir = allDirs.map { it.key to candidateIds(it.key) }
            val kinds = perDir.first().second.size
            for (k in 0 until kinds) {
                val map = HashMap<Long, String>(perDir.size * 2)
                for ((dir, ids) in perDir) map.putIfAbsent(ids[k], dir)
                var hits = 0
                for (t in orphan) {
                    val id = t.key.removePrefix("bucket:").toLongOrNull() ?: continue
                    if (map.containsKey(id)) hits++
                }
                if (hits > bestHits) {
                    bestHits = hits
                    bestMap = map
                    bestLabel = LABELS.getOrElse(k) { "候选 $k" }
                }
            }
        }

        var recovered = 0
        var renamed = 0
        var imported = 0
        val usedDirs = HashSet<String>()
        val usedNames = HashSet<String>()
        val dirFiles = HashMap<String, List<File>>(allDirs.size * 2)
        for ((d, f) in allDirs) dirFiles[d] = f

        // ---- A. 对得上的卡片：装回文件 + 补名字，卡片身份和所属文件夹都不动 ----
        if (bestMap != null) {
            for (t in orphan) {
                if (imported >= MAX_IMPORT) break
                val id = t.key.removePrefix("bucket:").toLongOrNull() ?: continue
                val dir = bestMap[id] ?: continue
                val files = dirFiles[dir] ?: continue
                if (files.isEmpty()) continue
                if (!usedDirs.add(dir.lowercase(Locale.ROOT))) continue
                val dirName = File(dir).name
                usedNames.add(dirName.lowercase(Locale.ROOT))
                if (t.lastKnownName.isBlank() && t.alias.isBlank()) {
                    t.lastKnownName = dirName
                    renamed++
                }
                var added = 0
                for (f in files) {
                    if (imported >= MAX_IMPORT) break
                    if (isPresent(f)) continue
                    present.add(f.absolutePath.lowercase(Locale.ROOT))
                    extra.add(toItem(f, id, dirName, ledger, usedItemIds))
                    added++
                    imported++
                }
                if (added > 0) recovered++
            }
        }

        // ---- B. 哈希对不上：按「系统索引里一条都没有」这个判据，按目录重建 ----
        // 这条不依赖任何算法，也是真正兜底的那条。
        var created = 0
        var skippedByCap = 0
        val createdNames = ArrayList<String>()
        for ((dir, files) in lostDirs) {
            if (imported >= MAX_IMPORT) break
            if (usedDirs.contains(dir.lowercase(Locale.ROOT))) continue
            val dirName = File(dir).name
            if (dirName.isBlank()) continue
            if (!usedNames.add(dirName.lowercase(Locale.ROOT))) continue
            if (created >= MAX_NEW_ALBUMS) {
                skippedByCap++
                continue
            }
            val id = syntheticId(dir, usedItemIds, liveBuckets)
            liveBuckets.add(id)
            newTags.add(
                BucketTag(key = "bucket:$id", folderId = VAULT_FOLDER_ID, lastKnownName = dirName)
            )
            created++
            createdNames.add(dirName)
            var added = 0
            for (f in files) {
                if (imported >= MAX_IMPORT) break
                if (isPresent(f)) continue
                present.add(f.absolutePath.lowercase(Locale.ROOT))
                extra.add(toItem(f, id, dirName, ledger, usedItemIds))
                added++
                imported++
            }
            if (added > 0) recovered++
        }

        if (bestMap == null && orphan.isNotEmpty()) {
            bestLabel = "哈希对不上（已改用「按目录重建」）"
        } else if (bestMap == null) {
            bestLabel = "没有空卡片需要匹配（直接按目录重建）"
        } else {
            bestLabel = "$bestLabel，对上 ${bestHits}/${orphan.size} 个空卡片"
        }

        if (imported >= MAX_IMPORT) notes.add("文件太多，只处理了前 $MAX_IMPORT 个，可以再点一次继续")
        if (skippedByCap > 0) notes.add("还有 $skippedByCap 个目录超过单次上限，再点一次可以继续")
        if (createdNames.isNotEmpty()) {
            val head = createdNames.take(10).joinToString("、")
            val tail = if (createdNames.size > 10) "…等 ${createdNames.size} 个" else ""
            notes.add("新建的相册：$head$tail")
        }
        if (scan.hiddenDirs.isNotEmpty()) {
            notes.add("${scan.hiddenDirs.size} 个目录仍带 .nomedia，原因见上面的清单")
        }

        return Outcome(
            extraItems = extra,
            newTags = newTags,
            report = Report(
                scannedFiles = scan.count,
                indexedFiles = items.size,
                hiddenDirs = scan.hiddenDirs.size,
                orphanAlbums = orphan.size,
                lostDirs = lostDirs.size,
                recoveredAlbums = recovered,
                renamedAlbums = renamed,
                createdAlbums = created,
                importedFiles = imported,
                matchedBy = bestLabel,
                // 排序后给人看：相对路径，尽量短一点，一眼能认出是哪个文件夹
                hiddenDirList = scan.hiddenDirs
                    .map { Nomedia.displayDir(it) }
                    .sortedBy { it.lowercase(Locale.ROOT) },
                notes = notes
            )
        )
    }

    /** 给没有历史身份的目录造一个稳定 id：既要能当 key，又不能和真实 bucket 撞 */
    private fun syntheticId(absDir: String, itemIds: Set<Long>, liveBuckets: Set<Long>): Long {
        var h = ("luma|" + absDir.trimEnd('/').lowercase(Locale.ROOT)).hashCode().toLong()
        if (h == 0L) h = -7L
        var guard = 0
        while ((itemIds.contains(h) || liveBuckets.contains(h)) && guard < 64) {
            h = h * 31 + 17
            guard++
        }
        return h
    }

    private fun toItem(
        f: File,
        bucketId: Long,
        bucketName: String,
        ledger: Map<String, Long>,
        usedIds: MutableSet<Long>
    ): MediaItem {
        val rel = Nomedia.relDirOf(f.parentFile?.absolutePath ?: "")
        val key = (rel.trimEnd('/') + "/" + f.name).lowercase(Locale.ROOT)
        val recorded = ledger[key]
        val id = if (recorded != null && recorded != 0L && !usedIds.contains(recorded)) {
            recorded
        } else {
            Nomedia.stableId(f.absolutePath)
        }
        usedIds.add(id)
        return MediaItem(
            id = id,
            uri = Uri.fromFile(f),
            isVideo = DiskIndex.isVideo(f),
            bucketId = bucketId,
            bucketName = bucketName,
            name = f.name,
            dateTaken = 0L,
            dateAdded = f.lastModified(),
            dateModified = f.lastModified(),
            size = f.length(),
            width = 0,
            height = 0,
            duration = 0L,
            mime = DiskIndex.mimeOf(f),
            path = rel
        )
    }
}
