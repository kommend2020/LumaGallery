package com.luma.gallery.data

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import com.luma.gallery.model.MediaItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 方案 A：用 `.nomedia` 把私密内容所在的目录标记为「不是媒体目录」，
 * 再让媒体扫描把这些条目从媒体库剔除，别的相册应用（走媒体库的那些）就看不到它们了。
 *
 * 两个关键点（v1.7.2 修的）：
 * 1. **必须扫「目录」，不能逐个扫文件**。扫描器遇到 .nomedia 会把整个目录跳过，
 *    按文件扫等于让它挨个跳过，媒体库里原来的条目一个都不会被剔除——
 *    表现就是「别的应用照样能看到」。
 * 2. **文件本身一动不动**，只是从媒体库索引里摘掉；条目被摘掉期间 Luma 自己
 *    直接读磁盘把它们补回来（见 [merge]），并沿用隐藏前记下的 id，
 *    所以相册归属、私密关系、收藏都不受影响。
 *
 * 代价（界面上会写清楚）：
 * - 整个目录都会失效，不只是私密的那几张；
 * - 文件本身还在原处，文件管理器、电脑上仍然能翻到；
 * - 只是「系统媒体库不收录」，不是加密。
 */
object Nomedia {

    private const val FILE = "nomedia.json"
    private const val NOMEDIA = ".nomedia"

    private val imageExt = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif")
    private val videoExt = setOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")

    class DirMeta(
        val dir: String,
        var bucketId: Long,
        var bucketName: String,
        /** 文件名 → 原来的媒体库 id，保证重建后 id 不变 */
        val ids: MutableMap<String, Long> = LinkedHashMap(),
        /** .nomedia 是我们创建的吗？关闭时要区分，别删掉用户自己的 */
        var owned: Boolean = true
    )

    @Volatile
    private var cache: MutableList<DirMeta>? = null

    fun dirs(ctx: Context): List<DirMeta> {
        cache?.let { return it }
        val out = ArrayList<DirMeta>()
        val f = File(ctx.filesDir, FILE)
        if (f.exists() && f.length() > 0) {
            try {
                val root = JSONObject(f.readText())
                val arr = root.optJSONArray("dirs") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val meta = DirMeta(
                        dir = o.optString("dir"),
                        bucketId = o.optLong("bucketId", 0L),
                        bucketName = o.optString("name", "相册"),
                        owned = o.optBoolean("owned", true)
                    )
                    o.optJSONObject("ids")?.let { ids ->
                        val keys = ids.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            meta.ids[k] = ids.optLong(k, 0L)
                        }
                    }
                    if (meta.dir.isNotBlank()) out.add(meta)
                }
            } catch (_: Throwable) {
            }
        }
        cache = out
        return out
    }

    fun enabled(ctx: Context, extraDirs: Collection<String> = emptyList()): Boolean =
        dirs(ctx).isNotEmpty() || extraDirs.any { hasNomedia(it) }

    /** 目录里到底有没有 .nomedia —— 直接看磁盘，不信记录 */
    fun hasNomedia(dir: String): Boolean =
        dir.isNotBlank() && runCatching { File(dir, NOMEDIA).exists() }.getOrDefault(false)

    private fun persist(ctx: Context, list: List<DirMeta>) {
        cache = list.toMutableList()
        try {
            val root = JSONObject()
            val arr = JSONArray()
            for (m in list) {
                val o = JSONObject()
                o.put("dir", m.dir)
                o.put("bucketId", m.bucketId)
                o.put("name", m.bucketName)
                o.put("owned", m.owned)
                val ids = JSONObject()
                for ((k, v) in m.ids) ids.put(k, v)
                o.put("ids", ids)
                arr.put(o)
            }
            root.put("dirs", arr)
            val f = File(ctx.filesDir, FILE)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(root.toString())
            if (f.exists()) f.delete()
            tmp.renameTo(f)
        } catch (_: Throwable) {
        }
    }

    /** 存储根，例如 /storage/emulated/0 */
    @Suppress("DEPRECATION")
    private fun storageRoot(): String = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')

    /** 给界面看的相对路径，例如 DCIM/Camera */
    fun displayDir(absDir: String): String = relPathOf(absDir).trimEnd('/').ifEmpty { absDir }

    /** 媒体条目用的相对目录（带结尾斜杠），与 [MediaItem.path] 保持一致 */
    fun relDirOf(absDir: String): String = relPathOf(absDir)

    /** 媒体条目所在的真实目录（绝对路径） */
    fun absoluteDirOf(item: MediaItem): String? {
        val rel = item.path.trim().trimEnd('/')
        if (rel.isEmpty()) return null
        if (rel.startsWith("/")) return rel
        return storageRoot() + "/" + rel
    }

    /**
     * 相对路径 → 绝对目录。
     *
     * 「从搜索页存到相册列表」的文件夹记的是相对路径（`DCIM/Camera`），
     * 也可能是用户粘进来的绝对路径（`/storage/emulated/0/DCIM/Camera`）。
     * 写 .nomedia 只认绝对目录，这里统一换算。
     */
    fun absoluteOf(path: String): String? {
        val p = path.trim().replace('\\', '/').trim('/')
        if (p.isEmpty()) return null
        if (p.startsWith("/")) return p
        // 粘进来的写法可能已经把 storage/ 这一段带上了
        if (p.startsWith("storage/", ignoreCase = true)) return "/$p"
        if (p.startsWith("sdcard/", ignoreCase = true)) return "/$p"
        return storageRoot() + "/" + p
    }

    private fun relPathOf(absDir: String): String {
        val root = storageRoot()
        val rel = if (absDir.length > root.length && absDir.startsWith(root, ignoreCase = true)) {
            absDir.substring(root.length).trimStart('/')
        } else {
            absDir.trimStart('/')
        }
        return if (rel.isEmpty()) "" else "$rel/"
    }

    /**
     * 打开隐藏：把 [hideDirs] 里的目录标记成 .nomedia，
     * 并用 [allItems] 记住目录里每个文件原来的 id。
     * 返回处理成功的目录数与记录到的文件数。
     */
    /** 某个目录为什么没成功 */
    class DirFailure(val dir: String, val reason: String, val fixable: Boolean)

    /**
     * 打开隐藏的结果。
     *
     * [indexedBefore]/[indexedAfter] 是「处理前 / 处理后这些目录在系统索引里还有多少条」。
     * 单独给一个「还剩 N 条」没有意义——用户看到「全部成功」旁边跟着几千条残留，
     * 只会以为前后矛盾。有前后两个数，才能说清「已经剔除多少、还剩多少、为什么还剩」。
     */
    class EnableResult(
        val okDirs: Int,
        val files: Int,
        val failures: List<DirFailure>,
        val indexedBefore: Int = 0,
        val indexedAfter: Int = 0,
        /** 哪个目录在系统索引里还留着多少条（只为还留着的目录保留） */
        val leftovers: Map<String, Int> = emptyMap()
    )

    fun enable(
        ctx: Context,
        allItems: List<MediaItem>,
        hideDirs: Set<String>,
        onProgress: ((label: String, done: Int, total: Int) -> Unit)? = null
    ): EnableResult {
        if (hideDirs.isEmpty()) return EnableResult(0, 0, emptyList())
        val targets = hideDirs.toList()
        // 先量一次「处理前系统索引里有多少条」。写在 .nomedia 之前，这样才有得对照。
        onProgress?.invoke("正在核对当前状态…", 0, targets.size)
        val indexedBefore = runCatching { remainingVisible(ctx, targets) }.getOrDefault(0)
        val list = dirs(ctx).toMutableList()
        var fileCount = 0
        var okDirs = 0
        val done = ArrayList<String>()
        val failures = ArrayList<DirFailure>()
        onProgress?.invoke("正在标记隐藏目录…", 0, targets.size)
        var step = 0
        for (absDir in targets) {
            step++
            onProgress?.invoke("正在处理 ${displayDir(absDir)}", step, targets.size)
            val inDir = allItems.filter { absoluteDirOf(it)?.equals(absDir, ignoreCase = true) == true }
            val dirFile = File(absDir)
            if (!dirFile.isDirectory) {
                failures.add(DirFailure(absDir, "目录不存在或已经被移动/改名", false))
                continue
            }

            val existing = list.firstOrNull { it.dir.equals(absDir, ignoreCase = true) }
            val meta = existing ?: DirMeta(absDir, 0L, "相册")
            val head = inDir.firstOrNull()
            if (head != null) {
                meta.bucketId = head.bucketId
                meta.bucketName = head.bucketName.ifBlank { dirFile.name }
            }

            // 先记录 id：媒体库条目一旦被移除，就再也查不回来了。
            // 只记「正数 id」——负数是隐藏之后临时算出来的，不能覆盖掉真正的原始 id
            dirFile.listFiles()?.forEach { f ->
                if (f.isFile && !f.name.startsWith(".")) {
                    val id = inDir.firstOrNull { it.name == f.name }?.id
                    if (id != null && id > 0) {
                        if (!meta.ids.containsKey(f.name)) meta.ids[f.name] = id
                        fileCount++
                    }
                }
            }

            val nomedia = File(dirFile, NOMEDIA)
            val existedBefore = nomedia.exists()
            if (!existedBefore) runCatching { nomedia.createNewFile() }
            if (!nomedia.exists()) {
                // 没有目录写权限（Android 11+ 未授权「所有文件访问」），这个目录先跳过
                failures.add(DirFailure(absDir, "没有写入权限，无法创建 .nomedia", true))
                continue
            }
            meta.owned = !existedBefore
            if (existing == null) list.add(meta)
            okDirs++
            done.add(absDir)
        }
        persist(ctx, list)

        // 关键：**扫目录**，不要扫单个文件。
        // 扫描器遇到 .nomedia 会把整个目录当成「非媒体目录」跳过；
        // 以前按文件逐个 scan，等于让它逐个跳过，媒体库里原来那些条目一个都没被剔除，
        // 于是「别的应用照样能看到」。扫目录才会真正把那批条目摘掉（文件本身不动）。
        //
        // 等待时间按目录数放大：几十个目录时固定 8 秒根本不够，扫描器还在排队，
        // 回查就会看到几千条残留，用户以为隐藏没生效。
        onProgress?.invoke("正在通知系统重新索引媒体库（这一步最慢，通常 5~10 秒）…", 0, 0)
        scanDirs(ctx, done, waitMs = (4000L + done.size * 500L).coerceIn(8000L, 20000L))
        onProgress?.invoke("正在核对隐藏结果…", 0, 0)
        var perDir = runCatching { remainingByDir(ctx, done) }
            .getOrDefault(emptyMap())
        if (perDir.isNotEmpty()) {
            // 还有残留就再补扫一次。系统媒体库是后台慢慢处理的，
            // 补一次能把大部分排队的条目吃掉，剩下的就只能等它自己扫完。
            onProgress?.invoke("系统索引还在处理，再等一会儿…", 0, 0)
            scanDirs(ctx, done, waitMs = 6000L)
            perDir = runCatching { remainingByDir(ctx, done) }.getOrDefault(perDir)
        }
        val indexedAfter = perDir.values.sum()
        return EnableResult(okDirs, fileCount, failures, indexedBefore, indexedAfter, perDir)
    }

    /** 关闭隐藏的结果：删掉了几个 / 删不掉哪几个（带原因）/ 重扫后有多少条重新可见 */
    class DisableResult(
        val removed: Int,
        val failures: List<DirFailure>,
        val visible: Int
    ) {
        val failed: Int get() = failures.size
    }

    /** 对账结果：新补了几个目录、撤掉了几个目录 */
    class ReconcileResult(
        val added: Int,
        val removed: Int,
        val failures: List<DirFailure>
    ) {
        val changed: Boolean get() = added > 0 || removed > 0
    }

    /**
     * 让「磁盘上的 .nomedia」和「当前私密内容所在的目录」重新对齐。
     *
     * 两种对不上的情况，以前都得用户自己把开关关一次再开一次：
     * 1. **新加进私密文件夹的内容在别的目录里**——那个目录还没写 .nomedia，
     *    于是「新放进去的照片没有跟着一起隐藏」；
     * 2. **内容已经搬出私密文件夹**——目录上还挂着 .nomedia，
     *    那些照片在别的应用里凭空消失，Luma 自己也看不见。
     *
     * 只做加法与撤销，不碰用户自己放的 .nomedia（[DirMeta.owned] 为 false 的不删）。
     * 不等待系统索引清理：这一步在后台跑，界面不必卡在那里等十几秒。
     */
    fun reconcile(
        ctx: Context,
        allItems: List<MediaItem>,
        wantDirs: Set<String>
    ): ReconcileResult {
        val list = dirs(ctx).toMutableList()
        var added = 0
        var removed = 0
        val failures = ArrayList<DirFailure>()
        val touched = ArrayList<String>()
        /** 这一轮撤掉了 .nomedia 的目录：扫完要立刻把入库时间压回去 */
        val restored = ArrayList<String>()

        // ① 该隐藏、却还没隐藏的目录
        for (abs in wantDirs) {
            val existing = list.firstOrNull { it.dir.equals(abs, ignoreCase = true) }
            if (hasNomedia(abs)) {
                // 目录里已经有 .nomedia（可能是早几个版本写的，记录里没留下）：
                // 补一条归属记录，将来搬出私密文件夹时才有办法清掉
                if (existing == null) {
                    list.add(DirMeta(abs, 0L, File(abs).name, owned = true))
                }
                continue
            }
            val dirFile = File(abs)
            if (!dirFile.isDirectory) {
                failures.add(DirFailure(abs, "目录不存在或已经被移动/改名", false))
                continue
            }
            val nomedia = File(dirFile, NOMEDIA)
            runCatching { nomedia.createNewFile() }
            if (!nomedia.exists()) {
                failures.add(DirFailure(abs, "没有写入权限，无法创建 .nomedia", true))
                continue
            }
            val meta = existing ?: DirMeta(abs, 0L, dirFile.name, owned = true).also { list.add(it) }
            meta.owned = true
            val inDir = allItems.filter { absoluteDirOf(it)?.equals(abs, ignoreCase = true) == true }
            inDir.firstOrNull()?.let { head ->
                meta.bucketId = head.bucketId
                meta.bucketName = head.bucketName.ifBlank { dirFile.name }
            }
            dirFile.listFiles()?.forEach { f ->
                if (f.isFile && !f.name.startsWith(".")) {
                    val id = inDir.firstOrNull { it.name == f.name }?.id
                    if (id != null && id > 0 && !meta.ids.containsKey(f.name)) meta.ids[f.name] = id
                }
            }
            added++
            touched.add(abs)
        }

        // ② 已经不再是私密目录、却还挂着我们写的 .nomedia
        val wantLower = wantDirs.map { it.lowercase(Locale.ROOT) }.toHashSet()
        val keep = ArrayList<DirMeta>(list.size)
        for (meta in list) {
            val stillWanted = wantLower.contains(meta.dir.lowercase(Locale.ROOT))
            if (!stillWanted && meta.owned && hasNomedia(meta.dir)) {
                /*
                 * 撤隐藏前先确认「这个目录里的文件，索引里全都有」。
                 *
                 * 索引不完整时（刚启动、私密内容还在从磁盘补、媒体库刚把行摘掉），
                 * 目录里会有一批「索引里看不到」的文件。这时候按 wantDirs 判断会得出
                 * 「这目录已经不私密了」——把 .nomedia 删掉，私密内容立刻回到系统相册，
                 * 下一轮对账又把它加回去。来回一遍，用户看到的就是内容一会儿多一会儿少、
                 * 还总得再点一次修复。
                 *
                 * 看不全就什么都别动：多留一个 .nomedia 只是别的应用暂时看不到，
                 * 删错一个就是把私密照片放出去。
                 */
                val onDisk = runCatching {
                    File(meta.dir).listFiles()?.filter { it.isFile && !it.name.startsWith(".") }
                }.getOrNull()
                if (!onDisk.isNullOrEmpty()) {
                    val indexed = allItems
                        .filter { absoluteDirOf(it)?.equals(meta.dir, ignoreCase = true) == true }
                        .mapTo(HashSet(onDisk.size * 2)) { it.name }
                    if (onDisk.any { it.name !in indexed }) {
                        keep.add(meta)
                        continue
                    }
                }
                val f = File(meta.dir, NOMEDIA)
                runCatching { f.delete() }
                if (f.exists()) {
                    failures.add(DirFailure(meta.dir, "没有删除权限，.nomedia 仍然存在", true))
                    keep.add(meta)
                    continue
                }
                removed++
                touched.add(meta.dir)
                restored.add(meta.dir)
                continue
            }
            keep.add(meta)
        }
        persist(ctx, keep)
        if (touched.isNotEmpty()) {
            // 只通知、不等：等系统索引清完要十几秒，这一步在后台做，界面不该陪着卡
            scanDirs(ctx, touched, waitMs = 1200L)
        }
        if (restored.isNotEmpty()) {
            /*
             * 撤掉 .nomedia 之后系统会重扫，而重扫建出来的行 DATE_ADDED 是「此刻」。
             * 不压回去，「移出私密文件夹」就等于把日期改成今天——用户来回切一遍坏一次。
             */
            runCatching { RestoreMeta.stampAfterScan(ctx, restored) }
        }
        return ReconcileResult(added, removed, failures)
    }

    /** 关闭隐藏：删掉我们创建过的 .nomedia，再扫一次目录让媒体库重新收录 */
    fun disableAll(ctx: Context): DisableResult = disableDirs(ctx, emptyList())

    /**
     * 按目录关闭隐藏。
     *
     * [extraDirs] 是调用方算出来的「当前私密内容所在的目录」。
     * 之所以需要它：`nomedia.json` 里的记录在早几个版本里被清空过，
     * 只按记录删的话，残留的 `.nomedia` 一个都清不掉，用户看到的就是
     * 「点了关闭隐藏，别处还是看不到」。
     */
    fun disableDirs(
        ctx: Context,
        extraDirs: Collection<String>,
        onProgress: ((label: String, done: Int, total: Int) -> Unit)? = null
    ): DisableResult {
        val seen = HashSet<String>()
        val all = ArrayList<String>()
        for (m in dirs(ctx)) {
            if (seen.add(m.dir.lowercase(Locale.ROOT))) all.add(m.dir)
        }
        for (d in extraDirs) {
            val t = d.trim()
            if (t.isEmpty()) continue
            if (seen.add(t.lowercase(Locale.ROOT))) all.add(t)
        }
        var removed = 0
        val failures = ArrayList<DirFailure>()
        val left = ArrayList<DirMeta>()
        onProgress?.invoke("正在移除 .nomedia…", 0, all.size)
        var step = 0
        for (d in all) {
            step++
            onProgress?.invoke("正在处理 ${displayDir(d)}", step, all.size)
            val f = File(d, NOMEDIA)
            if (!f.exists()) continue
            runCatching { f.delete() }
            // 删不掉要如实记下来：这就是「点了取消隐藏，内容却还是看不到」的原因
            if (f.exists()) {
                failures.add(DirFailure(d, "没有删除权限，.nomedia 仍然存在", true))
                // 记录里留一条，下次开关还能知道这里仍然是隐藏状态
                left.add(DirMeta(d, 0L, File(d).name, owned = true))
            } else {
                removed++
            }
        }
        persist(ctx, left)
        // 同样扫目录：删掉 .nomedia 之后，一次目录扫描就会把里面的文件重新收录
        onProgress?.invoke("正在通知系统重新索引媒体库（这一步最慢，通常 5~10 秒）…", 0, 0)
        scanDirs(ctx, all, waitMs = 12000L)
        /*
         * 扫描器建行时 DATE_ADDED 取的是「扫描那一刻」，不是文件 mtime。
         * 不在这里压回去，用户看到的就是「一移出私密文件夹，日期全变成今天」——
         * 这也是他之前来回切一遍、日期就坏一次的成因。
         */
        onProgress?.invoke("正在恢复入库时间…", 0, 0)
        runCatching { RestoreMeta.stampAfterScan(ctx, all) }
        onProgress?.invoke("正在核对结果…", 0, 0)
        val visible = runCatching { remainingVisible(ctx, all) }.getOrDefault(0)
        return DisableResult(removed, failures, visible)
    }

    /**
     * 扫目录并等它跑完。
     *
     * 以前这里是「发出去就不管」，于是刷新紧跟着跑，
     * 媒体库还没更新完，界面就先按旧数据算了一遍——用户看到的就是
     * 「相册数量一会儿 14 个、一会儿 35 个」。
     */
    private fun scanDirs(ctx: Context, dirs: List<String>, waitMs: Long) {
        val paths = dirs.filter { it.isNotBlank() }.distinct()
        if (paths.isEmpty()) return
        val latch = java.util.concurrent.CountDownLatch(paths.size)
        try {
            MediaScannerConnection.scanFile(ctx, paths.toTypedArray(), null) { _, _ ->
                latch.countDown()
            }
            latch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    /**
     * 回查这些目录在媒体库里还剩多少条。
     *
     * 用来给用户一个**真实**的结果：写入 `.nomedia` 之后，如果扫描器还没跑完，
     * 媒体库里其实还留着旧条目，别的应用照样能看到。以前这里一律报「已隐藏」，
     * 用户看到的就是「明明提示成功，别的相册还是能打开」。
     */
    fun remainingVisible(ctx: Context, absDirs: Collection<String>): Int =
        remainingByDir(ctx, absDirs).values.sum()

    /** 每个目录在系统媒体库里还留着多少条（只为还留着的目录返回，全清了就是空 map） */
    fun remainingByDir(ctx: Context, absDirs: Collection<String>): Map<String, Int> {
        if (absDirs.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Int>()
        val bases = listOf(
            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
        for (abs in absDirs) {
            val rel = relPathOf(abs)
            if (rel.isBlank()) continue
            var n = 0
            for (base in bases) {
                runCatching {
                    val sel = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q)
                        "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH}=?"
                    else null
                    ctx.contentResolver.query(
                        base,
                        arrayOf(android.provider.MediaStore.MediaColumns._ID),
                        sel,
                        if (sel == null) null else arrayOf(rel),
                        null
                    )?.use { n += it.count }
                }
            }
            if (n > 0) out[abs] = n
        }
        return out
    }

    /**
     * 一次补回的上限。
     *
     * 以前是 6000：私密内容超过这个数时，每次刷新只能补回前 6000 条，
     * 剩下的要等后台一轮轮刷新慢慢叠上来（用户看到的就是「打开只有一部分，
     * 过一会儿一点点变多」）。实际上这里只是几次目录遍历，放宽到两万足够覆盖
     * 绝大多数手机，也仍然能挡住某个异常目录把内存吃满。
     */
    private const val RESTORE_LIMIT = 20000

    /**
     * 从磁盘把这些目录补回列表里（**连同子目录整棵树**）。
     * 已经在媒体库里的（同路径）以媒体库那条为准，避免重复。
     *
     * 以前这里只扫 `meta.dir` 这一层。把一个大文件夹（下面几十个子目录）移进
     * 私密文件夹时，隐藏记录往往只落在上层目录上，于是子目录里的文件一个都补
     * 不回来——界面上就是「私密里的相册一层层变少」，而且每刷新一次只多认出
     * 上一次碰巧补回来的那几个目录，看起来像「刷新一下多几个」。
     *
     * [previous] 是上一轮的索引：同一个文件如果上一轮还在，id、所属相册、分辨率
     * 全部沿用。否则补回来的条目宽高是空的，会被「隐藏打不开的媒体」当成坏图
     * 藏起来，刚补回来又消失。
     */
    fun merge(
        ctx: Context,
        storeItems: List<MediaItem>,
        previous: List<MediaItem> = emptyList()
    ): List<MediaItem> {
        val metas = dirs(ctx)
        if (metas.isEmpty()) return storeItems
        val known = HashSet<String>(storeItems.size)
        // 已经占用的 id 不能再分配第二次：媒体库把旧条目删掉之后，
        // 同一个 id 有可能被别的文件重新用上，硬套会撞车（两张图共用一个 id）
        val usedIds = HashSet<Long>(storeItems.size)
        // 目录 → 这一轮已知的 bucket 身份。补回来的文件必须落回原来那张相册卡片，
        // 不能因为「是补回来的」就换一个新 bucket，否则同一目录会凭空多出一张同名相册
        val identity = HashMap<String, Pair<Long, String>>()
        for (m in storeItems) {
            absoluteDirOf(m)?.let { d ->
                known.add("$d/${m.name}".lowercase(Locale.ROOT))
                if (m.bucketId != 0L) {
                    identity.putIfAbsent(d.lowercase(Locale.ROOT), m.bucketId to m.bucketName)
                }
            }
            usedIds.add(m.id)
        }
        // 上一轮索引里的同路径条目：id / 相册归属 / 宽高时长都能直接沿用
        val before = HashMap<String, MediaItem>(previous.size)
        for (m in previous) {
            absoluteDirOf(m)?.let { before.putIfAbsent("$it/${m.name}".lowercase(Locale.ROOT), m) }
        }
        val extra = ArrayList<MediaItem>()

        // 同一个目录只走一次：上层目录递归下来时可能和子目录自己的记录重叠
        val walked = HashSet<String>()

        fun walk(dir: File, meta: DirMeta, depth: Int) {
            if (extra.size >= RESTORE_LIMIT || depth > 8) return
            val abs = dir.absolutePath.trimEnd('/')
            val lower = abs.lowercase(Locale.ROOT)
            if (!walked.add(lower)) return
            val files = runCatching { dir.listFiles() }.getOrNull() ?: return
            val top = abs.equals(meta.dir.trimEnd('/'), ignoreCase = true)
            val idPair = identity[lower]
            val bucketId = idPair?.first
                ?: meta.bucketId.takeIf { top && it != 0L }
                ?: lower.hashCode().toLong()
            val bucketName = idPair?.second
                ?: (if (top) meta.bucketName else "").takeIf { it.isNotBlank() }
                ?: dir.name
            for (f in files) {
                if (f.isDirectory) {
                    if (!f.name.startsWith(".")) walk(f, meta, depth + 1)
                    continue
                }
                if (extra.size >= RESTORE_LIMIT) return
                if (f.name.startsWith(".")) continue
                val ext = f.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val isVideo = ext in videoExt
                if (!isVideo && ext !in imageExt) continue
                val key = "${f.parentFile?.absolutePath ?: abs}/${f.name}".lowercase(Locale.ROOT)
                if (!known.add(key)) continue
                val old = before[key]
                if (old != null && old.id != 0L && !usedIds.contains(old.id)) {
                    usedIds.add(old.id)
                    extra.add(
                        old.copy(
                            uri = Uri.fromFile(f),
                            size = f.length(),
                            dateModified = f.lastModified()
                        )
                    )
                    continue
                }
                // 优先沿用隐藏前记下的 id（相册、私密关系都还认这个号）；
                // 那个号已经被别人占了，或者这是隐藏之后新出现的文件，就现算一个稳定负数
                val recorded = if (top) meta.ids[f.name] else null
                val id = if (recorded != null && recorded != 0L && !usedIds.contains(recorded)) {
                    recorded
                } else {
                    stableId(f.absolutePath)
                }
                usedIds.add(id)
                extra.add(
                    MediaItem(
                        id = id,
                        uri = Uri.fromFile(f),
                        isVideo = isVideo,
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
                        mime = mimeOf(ext, isVideo),
                        path = relPathOf(abs)
                    )
                )
            }
        }

        for (meta in metas) {
            if (meta.dir.isBlank()) continue
            val root = File(meta.dir)
            if (root.isDirectory) walk(root, meta, 0)
        }
        if (extra.isEmpty()) return storeItems
        return (storeItems + extra).sortedByDescending { it.sortTime }
    }

    /** 新出现在隐藏目录里的文件：给一个稳定的负数 id，不会和媒体库的正数 id 撞 */
    internal fun stableId(path: String): Long {
        val h = path.lowercase(Locale.ROOT).hashCode().toLong()
        val v = -((if (h == Long.MIN_VALUE) 1L else Math.abs(h)) + 1L)
        return v
    }

    private fun mimeOf(ext: String, video: Boolean): String {
        if (video) {
            return when (ext) {
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "3gp" -> "video/3gpp"
                "mov" -> "video/quicktime"
                else -> "video/mp4"
            }
        }
        return when (ext) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            else -> "image/jpeg"
        }
    }
}
