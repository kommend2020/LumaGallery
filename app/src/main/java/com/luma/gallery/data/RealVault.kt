package com.luma.gallery.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.luma.gallery.model.MediaItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 真隐藏：把文件从公开路径**搬进应用内部私有目录**（`filesDir/vault`）。
 *
 * 和 `.nomedia` 那套的区别就一句话：`.nomedia` 只是让系统扫描器跳过目录，
 * 文件还在原地，任何有存储权限的程序/电脑/root 都能拿走；这里文件真的离开了
 * 那块存储，只有本进程能读到。
 *
 * 三条铁律，全部为了「一定能还原」：
 *
 * 1. **先写清单，再动文件**。每一项在搬运之前就以 `PENDING` 落盘，断电之后
 *    可以靠「源文件还在不在 / 副本长度对不对」判断该继续还是回滚，不会出现
 *    「文件搬走了但没人记得它原来在哪」。
 * 2. **复制成功才删源**。跨分区只能复制，复制完比对长度，长度不对立刻删副本、
 *    保留源文件并报失败。任何一步失败，原文件一个字节都不动。
 * 3. **还原成功才删私有副本**。还原走 MediaStore 插入（Android 10+），行建好、
 *    内容写完、长度核对通过，才删掉私有库里的那份。
 *
 * 文件内容是纯字节搬运，不经过任何图像库，所以 EXIF / GPS / 拍摄时间 / 视频
 * 码率全部原样保留。
 */
object RealVault {

    /** 清单里的项：刚写下、还没搬完 */
    private const val STATE_PENDING = 0

    /** 已搬进私有库，可正常显示/还原 */
    private const val STATE_OK = 1

    /** 私有副本不见了（被清理/写坏），只剩一条记录用来告诉用户 */
    private const val STATE_MISSING = 2

    private const val DIR = "vault"
    private const val OBJ = "objects"
    private const val MANIFEST = "manifest.json"
    private const val MANIFEST_TMP = "manifest.tmp"

    class Entry(
        val key: String,
        val sid: Long,
        val origPath: String,
        val name: String,
        val relPath: String,
        var size: Long,
        val isVideo: Boolean,
        val mime: String,
        val dateTaken: Long,
        val dateAdded: Long,
        val dateModified: Long,
        val bucketId: Long,
        val bucketName: String,
        val width: Int,
        val height: Int,
        val duration: Long,
        val folderId: Long,
        /**
         * 这个文件原来挂在哪个相册里：`bucket:123` / `user:45` / 空串（不属于任何相册）。
         *
         * 为什么必须记下来：真隐藏把文件搬走之后，它就不在媒体索引里了。
         * 系统相册的成员关系是「bucketId 推出成员」、自建相册是「mediaId 列表」，
         * 两条路都依赖索引，文件一搬走相册立刻变成空壳，内容全掉到文件夹底部。
         * 有了这个字段，相册卡就能直接从清单里取回自己的人。
         */
        val albumKey: String,
        var state: Int
    ) {
        /** 私有库里的那份文件（清单只存 key 和原名，扩展名现拼） */
        fun objectFile(ctx: Context): File = File(objDir(ctx), key + extOf(name))
    }

    class Result(
        val ok: Int,
        val failed: Int,
        val bytes: Long = 0L,
        /**
         * 还原成功的那些文件里，有多少个落在**仍然带 `.nomedia`** 的目录里。
         *
         * 这种「还原了但系统相册看不到」不是失败：文件确实回到原路径了，
         * 只是那一整个目录还在私密文件夹里，系统扫描器照旧跳过它。
         * 界面必须把这件事说清楚，否则用户只会以为还原没生效。
         */
        val stillHidden: Int = 0
    ) {
        val total: Int get() = ok + failed
    }

    /** 清单里一条的可查询快照：界面要按「相册 / 文件夹」重新归组时用 */
    class Snap(val albumKey: String, val folderId: Long, val item: MediaItem)

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    @Volatile
    private var loaded = false

    /** 缓存的查询结果，hide / restore 之后作废 */
    @Volatile
    private var sidCache: Set<Long>? = null
    @Volatile
    private var pathCache: Set<String>? = null
    @Volatile
    private var relCache: List<String>? = null
    @Volatile
    private var bucketCache: Set<Long>? = null

    private val listeners = ArrayList<() -> Unit>(4)

    /** 数据变了（搬进/还原/修复）通知界面重画 */
    fun addListener(l: () -> Unit) {
        synchronized(listeners) { if (!listeners.contains(l)) listeners.add(l) }
    }

    private fun notifyChanged() {
        val copy: List<() -> Unit>
        synchronized(listeners) { copy = ArrayList(listeners) }
        for (l in copy) runCatching { l() }
    }

    // ------------------------------------------------------------------ 目录

    private fun rootDir(ctx: Context) = File(ctx.filesDir, DIR)
    private fun objDir(ctx: Context) = File(rootDir(ctx), OBJ)
    private fun manifestFile(ctx: Context) = File(rootDir(ctx), MANIFEST)

    private fun extOf(name: String): String {
        val i = name.lastIndexOf('.')
        if (i <= 0 || name.length - i > 9) return ""
        return name.substring(i).lowercase(Locale.ROOT)
    }

    /** 路径 → 私有库文件名。用哈希而不是原文件名：防止同名/非法字符/超长路径 */
    private fun keyOf(absPath: String): String {
        return try {
            val md = MessageDigest.getInstance("MD5")
            val d = md.digest(absPath.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(24)
            for (i in 0 until 12) sb.append("%02x".format(d[i]))
            sb.toString()
        } catch (_: Throwable) {
            Integer.toHexString(absPath.lowercase(Locale.ROOT).hashCode()) + "0000"
        }
    }

    // ------------------------------------------------------------------ 读写

    /**
     * 读操作用的加载入口：**主线程直接返回**。
     *
     * 清单可能上千条、上百 KB，解析 JSON 是几十毫秒级别的 IO；界面每重画一屏都会
     * 问「有多少项」，绝对不能在这儿同步读盘。没加载完时读到的就是空，等
     * [warmUp] 的回调一到，界面会重画一次补上。
     */
    fun ensure(ctx: Context) {
        if (loaded) return
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return
        ensureForce(ctx)
    }

    /** 写操作用的加载入口：不管在哪个线程都必须真的读到清单，否则会把清单覆盖成空的 */
    private fun ensureForce(ctx: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val app = ctx.applicationContext
            loadLocked(app)
            repairLocked(app)
            loaded = true
        }
    }

    /** 启动时在后台把清单读进来，读完在主线程回调，界面再重画一次 */
    fun warmUp(ctx: Context, onReady: () -> Unit) {
        if (loaded) {
            onReady()
            return
        }
        Thread {
            runCatching { ensureForce(ctx) }
            android.os.Handler(android.os.Looper.getMainLooper()).post { runCatching { onReady() } }
        }.start()
    }

    private fun loadLocked(ctx: Context) {
        entries.clear()
        val f = manifestFile(ctx)
        if (!f.exists() || f.length() == 0L) return
        runCatching {
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("items") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("k")
                val orig = o.optString("p")
                if (key.isBlank() || orig.isBlank()) continue
                entries[key] = Entry(
                    key = key,
                    sid = o.optLong("sid", Nomedia.stableId(orig)),
                    origPath = orig,
                    name = o.optString("n"),
                    relPath = o.optString("r"),
                    size = o.optLong("s", 0L),
                    isVideo = o.optBoolean("vv", false),
                    mime = o.optString("m"),
                    dateTaken = o.optLong("tk", 0L),
                    dateAdded = o.optLong("da", 0L),
                    dateModified = o.optLong("dm", 0L),
                    bucketId = o.optLong("b", 0L),
                    bucketName = o.optString("bn"),
                    width = o.optInt("w", 0),
                    height = o.optInt("h", 0),
                    duration = o.optLong("du", 0L),
                    folderId = o.optLong("f", VAULT_FOLDER_ID),
                    albumKey = o.optString("ak"),
                    state = o.optInt("st", STATE_OK)
                )
            }
        }
    }

    /** 原子写：先写临时文件再改名，断电不会留下半个 JSON */
    private fun saveLocked(ctx: Context) {
        val root = JSONObject()
        root.put("v", 1)
        val arr = JSONArray()
        for (e in entries.values) {
            val o = JSONObject()
            o.put("k", e.key)
            o.put("sid", e.sid)
            o.put("p", e.origPath)
            o.put("n", e.name)
            o.put("r", e.relPath)
            o.put("s", e.size)
            o.put("vv", e.isVideo)
            o.put("m", e.mime)
            o.put("tk", e.dateTaken)
            o.put("da", e.dateAdded)
            o.put("dm", e.dateModified)
            o.put("b", e.bucketId)
            o.put("bn", e.bucketName)
            o.put("w", e.width)
            o.put("h", e.height)
            o.put("du", e.duration)
            o.put("f", e.folderId)
            o.put("ak", e.albumKey)
            o.put("st", e.state)
            arr.put(o)
        }
        root.put("items", arr)
        runCatching {
            val dir = rootDir(ctx)
            if (!dir.exists()) dir.mkdirs()
            val f = manifestFile(ctx)
            val tmp = File(dir, MANIFEST_TMP)
            tmp.writeText(root.toString())
            if (f.exists() && !f.delete()) {
                // 删不掉就退回直接覆盖，至少内容是对的
                f.writeText(root.toString())
                tmp.delete()
                return
            }
            if (!tmp.renameTo(f)) {
                f.writeText(root.toString())
                tmp.delete()
            }
        }
        invalidateCaches()
    }

    private fun invalidateCaches() {
        sidCache = null
        pathCache = null
        relCache = null
        bucketCache = null
    }

    /**
     * 修正清单和磁盘的一致性。每次进程起来跑一遍，代价只是几次 `exists()`。
     *
     * - `PENDING` + 副本长度对 → 其实是搬完了，转 `OK`；
     * - `PENDING` + 源文件还在 → 那一步没做完，删掉残副本、把记录撤掉（等于回滚）；
     * - `PENDING` + 两边都没有 → 记 `MISSING`，留着提示用户；
     * - `OK` + 副本没了 → 记 `MISSING`。
     */
    private fun repairLocked(ctx: Context) {
        var changed = false
        val it = entries.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val obj = e.objectFile(ctx)
            val src = File(e.origPath)
            when (e.state) {
                STATE_PENDING -> {
                    val objOk = obj.exists() && obj.length() > 0
                    val srcOk = src.exists() && src.length() > 0
                    /*
                     * 能确认搬完了就转 OK。判据按可信度排：
                     * 源已经没了（只剩这一份）→ 无条件接受，此时别拿 size 卡自己；
                     * 源还在、两边长度一致 → 确实复制完了；
                     * 源还在、长度不一致 → 那一步没走完，删残副本回滚。
                     */
                    if (objOk && (!srcOk || e.size <= 0 || obj.length() == e.size)) {
                        e.size = obj.length()
                        e.state = STATE_OK
                        changed = true
                    } else if (srcOk) {
                        runCatching { obj.delete() }
                        it.remove()
                        changed = true
                    } else {
                        e.state = STATE_MISSING
                        changed = true
                    }
                }
                STATE_OK -> if (!obj.exists()) {
                    e.state = STATE_MISSING
                    changed = true
                }
            }
        }
        if (changed) saveLocked(ctx)
    }

    // ------------------------------------------------------------------ 搬运

    /**
     * 把一个文件搬到目标位置；**只在目标确认完整之后才删源**。
     * 同分区走 rename（O(1)，属性原样保留），跨分区走复制 + 长度校验 + 删源。
     */
    private fun relocate(src: File, dst: File): Boolean {
        if (!src.exists() || src.length() <= 0) return false
        val len = src.length()
        val parent = dst.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false
        // 上一次失败的残片先清掉，否则 rename 会失败
        if (dst.exists()) runCatching { dst.delete() }
        if (src.renameTo(dst) && dst.length() == len) {
            runCatching { dst.setLastModified(src.lastModified()) }
            return true
        }
        /*
         * rename 返回 false 但在极少数文件系统上文件其实已经搬过去了。
         * 这时如果直接「删目标重新复制」，就会把唯一的那一份删掉 —— 先确认源还在。
         */
        if (!src.exists() || src.length() <= 0) {
            return dst.exists() && dst.length() == len
        }
        if (dst.exists()) runCatching { dst.delete() }
        val copied = try {
            src.inputStream().use { input ->
                dst.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
            }
            dst.length() == len
        } catch (_: Throwable) {
            false
        }
        if (!copied) {
            runCatching { dst.delete() }
            return false
        }
        runCatching { dst.setLastModified(src.lastModified()) }
        if (!src.delete()) {
            // 源删不掉说明这一份还在原处，删掉副本回滚，别留下两份
            runCatching { dst.delete() }
            return false
        }
        return true
    }

    /** 条目对应的磁盘绝对路径 */
    private fun absOf(m: MediaItem): String? {
        if (m.uri.scheme == "file") {
            val p = m.uri.path
            if (p != null && File(p).exists()) return p
        }
        val dir = Nomedia.absoluteDirOf(m) ?: return null
        val f = File(dir, m.name)
        return if (f.exists()) f.absolutePath else null
    }

    /**
     * 把一批媒体收进真隐藏。
     *
     * @param folderId 这些文件在私密文件夹里算「哪一层」的
     * @param albumKeyOf 每个文件原属哪个相册（`bucket:1` / `user:2` / 空串）。
     *        必须由调用方给：相册归属在媒体索引和相册表里，不在文件本身。
     * @return 成功/失败条数（失败不是异常：文件不在、被删了都会算失败）
     */
    fun hide(
        ctx: Context,
        items: List<MediaItem>,
        folderId: Long,
        albumKeyOf: (MediaItem) -> String = { "" }
    ): Result {
        if (items.isEmpty()) return Result(0, 0)
        ensureForce(ctx)
        val app = ctx.applicationContext
        var failed = 0
        val plan = ArrayList<Pair<MediaItem, Entry>>(items.size)

        // ① 先落盘意图：断电也能按 pending 规则恢复
        //
        // 候选筛选放在锁外（要碰文件系统），锁内只做内存登记，
        // 顺便避开 Kotlin 对「inline lambda 里用 continue」的实验性警告。
        val vaultRoot = objDir(ctx).parentFile?.absolutePath ?: "\u0000"
        val candidates = ArrayList<Pair<MediaItem, String>>(items.size)
        for (m in items) {
            val p = m.uri.path
            // 已经在私有库里的跳过：否则会把自己再搬一次
            if (m.uri.scheme == "file" && p != null && p.startsWith(vaultRoot)) {
                continue
            }
            val abs = absOf(m)
            if (abs == null) {
                failed++
            } else {
                candidates.add(m to abs)
            }
        }
        synchronized(lock) {
            for ((m, abs) in candidates) {
                val key = keyOf(abs)
                if (entries.containsKey(key)) {
                    // 已经在真隐藏里了
                } else {
                    val e = Entry(
                        key = key,
                        sid = Nomedia.stableId(abs),
                        origPath = abs,
                        name = File(abs).name,
                        relPath = Nomedia.relDirOf(File(abs).parent ?: ""),
                        size = if (m.size > 0) m.size else File(abs).length(),
                        isVideo = m.isVideo,
                        mime = m.mime,
                        dateTaken = m.dateTaken,
                        dateAdded = m.dateAdded,
                        dateModified = m.dateModified,
                        bucketId = m.bucketId,
                        bucketName = m.bucketName,
                        width = m.width,
                        height = m.height,
                        duration = m.duration,
                        folderId = folderId,
                        albumKey = albumKeyOf(m),
                        state = STATE_PENDING
                    )
                    entries[key] = e
                    plan.add(m to e)
                }
            }
            saveLocked(app)
        }
        if (plan.isEmpty()) return Result(0, failed)

        // ② 逐个搬。每 32 个落一次盘，几千张也不会每个都写一次 JSON
        var ok = 0
        var bytes = 0L
        var done = 0
        for ((m, e) in plan) {
            val src = File(e.origPath)
            val dst = e.objectFile(app)
            if (relocate(src, dst)) {
                e.size = dst.length()
                e.state = STATE_OK
                bytes += e.size
                ok++
                dropStoreRow(app, m)
            } else {
                synchronized(lock) { entries.remove(e.key) }
                failed++
            }
            if (++done % 32 == 0) synchronized(lock) { saveLocked(app) }
        }
        synchronized(lock) { saveLocked(app) }
        notifyChanged()
        return Result(ok, failed, bytes)
    }

    /**
     * 搬走之后把媒体库里那一行删掉。
     *
     * 不删的话系统相册会留一条指向不存在文件的「幽灵」，点开是裂图，直到系统重扫。
     * 删不掉（权限被拒）也无所谓：`.nomedia` 在那儿，重扫时一样会消失。
     */
    private fun dropStoreRow(ctx: Context, m: MediaItem) {
        if (m.uri.scheme != "content") return
        runCatching { ctx.contentResolver.delete(m.uri, null, null) }
    }

    // ------------------------------------------------------------------ 查询

    fun mediaItems(ctx: Context, folderId: Long? = null): List<MediaItem> {
        ensure(ctx)
        val app = ctx.applicationContext
        val out = ArrayList<MediaItem>(entries.size)
        synchronized(lock) {
            for (e in entries.values) {
                if (e.state == STATE_MISSING) continue
                if (folderId != null && e.folderId != folderId) continue
                out.add(toItem(app, e))
            }
        }
        out.sortByDescending { it.sortTime }
        return out
    }

    /**
     * 某个文件夹里「不属于任何相册」的真隐藏条目。
     *
     * 私密文件夹那一屏，上面是相册卡、下面是单独放进来的照片视频。
     * 相册里的人如果也从这里铺一遍，同一张图就会既在相册卡里、又在底部，
     * 用户看到的就是「内容被拆散了、掉到最下面」。
     */
    fun looseItems(ctx: Context, folderId: Long): List<MediaItem> {
        ensure(ctx)
        val app = ctx.applicationContext
        val out = ArrayList<MediaItem>(entries.size)
        synchronized(lock) {
            for (e in entries.values) {
                if (e.state == STATE_MISSING) continue
                if (e.folderId != folderId) continue
                if (e.albumKey.isNotBlank()) continue
                out.add(toItem(app, e))
            }
        }
        out.sortByDescending { it.sortTime }
        return out
    }

    /** 某个相册（`bucket:1` / `user:2`）在真隐藏里的成员 */
    fun itemsOfAlbum(ctx: Context, albumKey: String): List<MediaItem> {
        if (albumKey.isBlank()) return emptyList()
        ensure(ctx)
        val app = ctx.applicationContext
        val out = ArrayList<MediaItem>(8)
        synchronized(lock) {
            for (e in entries.values) {
                if (e.state == STATE_MISSING) continue
                if (e.albumKey != albumKey) continue
                out.add(toItem(app, e))
            }
        }
        out.sortByDescending { it.sortTime }
        return out
    }

    fun countOfAlbum(ctx: Context, albumKey: String): Int {
        if (albumKey.isBlank()) return 0
        ensure(ctx)
        synchronized(lock) {
            return entries.values.count { it.state != STATE_MISSING && it.albumKey == albumKey }
        }
    }

    /** 真隐藏里出现过的相册 key，界面重建相册卡时要用 */
    fun albumKeys(ctx: Context): Set<String> {
        ensure(ctx)
        val out = HashSet<String>(8)
        synchronized(lock) {
            for (e in entries.values) {
                if (e.state != STATE_MISSING && e.albumKey.isNotBlank()) out.add(e.albumKey)
            }
        }
        return out
    }

    fun count(ctx: Context): Int {
        ensure(ctx)
        synchronized(lock) { return entries.values.count { it.state != STATE_MISSING } }
    }

    /** 按稳定 id 取一条：真隐藏的文件不在媒体索引里，查看大图/编辑器只能从这里拿 */
    fun item(ctx: Context, sid: Long): MediaItem? {
        ensure(ctx)
        val app = ctx.applicationContext
        synchronized(lock) {
            for (e in entries.values) {
                if (e.sid == sid && e.state != STATE_MISSING) return toItem(app, e)
            }
        }
        return null
    }

    fun countIn(ctx: Context, folderId: Long): Int {
        ensure(ctx)
        synchronized(lock) {
            return entries.values.count { it.folderId == folderId && it.state != STATE_MISSING }
        }
    }

    fun totalBytes(ctx: Context): Long {
        ensure(ctx)
        var sum = 0L
        synchronized(lock) { for (e in entries.values) if (e.state == STATE_OK) sum += e.size }
        return sum
    }

    private fun toItem(ctx: Context, e: Entry): MediaItem = MediaItem(
        id = e.sid,
        uri = Uri.fromFile(e.objectFile(ctx)),
        isVideo = e.isVideo,
        bucketId = e.bucketId,
        bucketName = e.bucketName,
        name = e.name,
        dateTaken = e.dateTaken,
        dateAdded = e.dateAdded,
        dateModified = e.dateModified,
        size = e.size,
        width = e.width,
        height = e.height,
        duration = e.duration,
        mime = e.mime,
        // 注意：这里必须是**原来的相对目录**，不能是私有目录。
        // 否则同步逻辑会把私有库当成用户目录去扫，把同一张图再补一遍。
        path = e.relPath.trimEnd('/')
    )

    /** 这些 id（= 原路径算出的稳定负数）现在属于真隐藏 */
    fun sids(ctx: Context): Set<Long> {
        ensure(ctx)
        sidCache?.let { return it }
        val out = HashSet<Long>(entries.size * 2)
        synchronized(lock) { for (e in entries.values) if (e.state != STATE_MISSING) out.add(e.sid) }
        sidCache = out
        return out
    }

    /** 原绝对路径（小写），用来把索引里残留的同名旧条目剔出去 */
    fun paths(ctx: Context): Set<String> {
        ensure(ctx)
        pathCache?.let { return it }
        val out = HashSet<String>(entries.size * 2)
        synchronized(lock) {
            for (e in entries.values) if (e.state != STATE_MISSING) out.add(e.origPath.lowercase(Locale.ROOT))
        }
        pathCache = out
        return out
    }

    fun hasPath(ctx: Context, abs: String?): Boolean {
        if (abs.isNullOrBlank()) return false
        return paths(ctx).contains(abs.lowercase(Locale.ROOT))
    }

    /** 这个相册里有没有真隐藏的成员（相册卡片画角标用） */
    fun hasInBucket(ctx: Context, bucketId: Long, key: String = ""): Boolean {
        if (bucketId == 0L && key.isBlank()) return false
        ensure(ctx)
        bucketCache?.let { return bucketId != 0L && it.contains(bucketId) }
        val out = HashSet<Long>(entries.size)
        synchronized(lock) {
            for (e in entries.values) if (e.state != STATE_MISSING && e.bucketId != 0L) out.add(e.bucketId)
        }
        bucketCache = out
        return bucketId != 0L && out.contains(bucketId)
    }

    /** 这个目录（含子目录）里有没有真隐藏的文件（文件夹卡片画角标用） */
    fun hasUnderPath(ctx: Context, relOrAbs: String?): Boolean {
        if (relOrAbs.isNullOrBlank()) return false
        ensure(ctx)
        // 传进来的可能是绝对路径（/storage/emulated/0/DCIM/X）也可能是相对路径
        val want = if (relOrAbs.startsWith("/")) {
            Nomedia.relDirOf(relOrAbs).lowercase(Locale.ROOT)
        } else {
            normalizeDir(relOrAbs)
        }
        if (want.isEmpty()) return false
        relCache?.let { cached -> return cached.any { it.startsWith(want) } }
        val list = ArrayList<String>(entries.size)
        synchronized(lock) {
            for (e in entries.values) if (e.state != STATE_MISSING) list.add(e.relPath.lowercase(Locale.ROOT))
        }
        relCache = list
        return list.any { it.startsWith(want) }
    }

    private fun normalizeDir(path: String): String {
        val p = path.trim().replace('\\', '/').trim('/').lowercase(Locale.ROOT)
        return if (p.isEmpty()) "" else "$p/"
    }

    fun allKeys(ctx: Context): List<String> {
        ensure(ctx)
        synchronized(lock) { return entries.values.filter { it.state == STATE_OK }.map { it.key } }
    }

    fun keysIn(ctx: Context, folderId: Long): List<String> {
        ensure(ctx)
        synchronized(lock) {
            return entries.values.filter { it.folderId == folderId && it.state == STATE_OK }.map { it.key }
        }
    }

    /** 按稳定 id 反查清单 key（单张还原时用） */
    fun keyOfId(ctx: Context, sid: Long): String? {
        ensure(ctx)
        synchronized(lock) {
            for (e in entries.values) if (e.sid == sid && e.state != STATE_MISSING) return e.key
        }
        return null
    }

    fun keysInBucket(ctx: Context, bucketId: Long): List<String> {
        if (bucketId == 0L) return emptyList()
        ensure(ctx)
        synchronized(lock) {
            return entries.values
                .filter { it.bucketId == bucketId && it.state == STATE_OK }
                .map { it.key }
        }
    }

    fun keysUnderPath(ctx: Context, relOrAbs: String?): List<String> {
        if (relOrAbs.isNullOrBlank()) return emptyList()
        ensure(ctx)
        val want = if (relOrAbs.startsWith("/")) {
            Nomedia.relDirOf(relOrAbs).lowercase(Locale.ROOT)
        } else {
            normalizeDir(relOrAbs)
        }
        if (want.isEmpty()) return emptyList()
        synchronized(lock) {
            return entries.values
                .filter { it.state == STATE_OK && it.relPath.lowercase(Locale.ROOT).startsWith(want) }
                .map { it.key }
        }
    }

    // ------------------------------------------------------------------ 清理

    /**
     * 用户把真隐藏的文件删掉了：清单里那条记录也必须跟着消失，
     * 否则体检会一直报「副本已丢失」，列表里还留着一条点开就报错的条目。
     */
    fun forget(ctx: Context, sids: Collection<Long>) {
        if (sids.isEmpty()) return
        ensureForce(ctx)
        val app = ctx.applicationContext
        synchronized(lock) {
            val ids = sids.toHashSet()
            val it = entries.values.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.sid in ids) {
                    runCatching { e.objectFile(app).delete() }
                    it.remove()
                }
            }
            saveLocked(app)
        }
        notifyChanged()
    }

    // ------------------------------------------------------------------ 还原

    /**
     * 还原一批。
     *
     * 顺序是**先建好目标、核对大小、再删私有副本**——中途失败不会两边都没有。
     */
    fun restore(ctx: Context, keys: Collection<String>): Result {
        if (keys.isEmpty()) return Result(0, 0)
        ensureForce(ctx)
        val app = ctx.applicationContext
        var ok = 0
        var failed = 0
        var bytes = 0L
        var stillHidden = 0
        var done = 0
        for (key in keys) {
            val e = synchronized(lock) { entries[key] }
            if (e == null) {
                failed++
            } else {
                val obj = e.objectFile(app)
                if (!obj.exists() || obj.length() <= 0) {
                    synchronized(lock) {
                        e.state = STATE_MISSING
                        saveLocked(app)
                    }
                    failed++
                } else {
                    /*
                     * 先把原始时间记进补偿账本，**再**动文件。
                     *
                     * 媒体库那三个时间字段不在文件里，只在 MediaStore 的行里。
                     * 还原时我们会显式写回去，但系统可能无视、也可能过一阵重扫时
                     * 把行重建一遍（DATE_ADDED 就成「此刻」了）。账本留着原始值，
                     * 之后每次刷新看到这条路径就把时间压回去并核对，直到对上为止。
                     */
                    runCatching {
                        RestoreMeta.remember(
                            app, e.origPath, e.dateAdded, e.dateTaken, e.dateModified
                        )
                    }
                    val success = runCatching { restoreOne(app, e, obj) }.getOrDefault(false)
                    if (success) {
                        ok++
                        bytes += obj.length()
                        // 落点目录里还有 .nomedia → 文件回去了，但系统相册看不见。
                        // 这不算失败，必须如实告诉用户，否则只会以为还原没生效。
                        val dir = File(e.origPath).parent
                        if (dir != null && Nomedia.hasNomedia(dir)) stillHidden++
                        synchronized(lock) {
                            entries.remove(key)
                            saveLocked(app)
                        }
                        runCatching { obj.delete() }
                    } else {
                        failed++
                    }
                }
            }
            if (++done % 16 == 0) synchronized(lock) { saveLocked(app) }
        }
        synchronized(lock) { saveLocked(app) }
        notifyChanged()
        return Result(ok, failed, bytes, stillHidden)
    }

    fun restoreAll(ctx: Context): Result = restore(ctx, allKeys(ctx))

    private fun restoreOne(ctx: Context, e: Entry, obj: File): Boolean {
        /*
         * 落点目录上还压着 `.nomedia`？那 MediaStore 这条路必须绕开。
         *
         * 以前这里无脑走 insert：行确实建出来了，但那个目录在系统眼里根本
         * 不是媒体目录，扫描器随后把行清掉，只剩一个文件躺在磁盘上——
         * 表现就是「文件管理器能看到、系统相册是空的」。而且行被清之后再重扫，
         * DATE_ADDED 就是「此刻」，日期全变成今天。
         *
         * 这种目录注定看不见，就别建行：直接把文件写回去（字节不变、mtime 恢复），
         * 原始时间记进 RestoreMeta。等用户把相册移出私密文件夹、`.nomedia` 被清掉，
         * 系统真正收录它的时候，[RestoreMeta.apply] 再把时间压回去。
         */
        val parentDir = File(e.origPath).parent
        val blocked = parentDir != null && Nomedia.hasNomedia(parentDir)
        if (!blocked) {
            val root = Environment.getExternalStorageDirectory().absolutePath
            val onPrimary = e.origPath.startsWith(root, ignoreCase = true)
            // Android 10+ 且在主存储：走 MediaStore 插入，字段能精确指定（含 DATE_ADDED）
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && onPrimary) {
                if (insertIntoStore(ctx, e, obj)) return true
            }
        }
        return plainRestore(ctx, e, obj)
    }

    private fun uniqueTarget(origPath: String): File {
        val want = File(origPath)
        if (!want.exists()) return want
        val dir = want.parentFile ?: return want
        val base = want.nameWithoutExtension
        val ext = want.extension
        for (i in 1..999) {
            val name = if (ext.isBlank()) "${base}_$i" else "${base}_$i.$ext"
            val f = File(dir, name)
            if (!f.exists()) return f
        }
        return File(dir, "${base}_${System.currentTimeMillis()}.$ext")
    }

    /**
     * Android 10+：先插入一条 pending 行（所有时间字段由我们指定），
     * 再把内容写进去，最后取消 pending。这样 DATE_ADDED / DATE_TAKEN 不会变成「现在」。
     */
    private fun insertIntoStore(ctx: Context, e: Entry, obj: File): Boolean {
        val resolver = ctx.contentResolver
        val collection = if (e.isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val rel = e.relPath.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, e.name)
            put(MediaStore.MediaColumns.MIME_TYPE, e.mime.ifBlank {
                if (e.isVideo) "video/mp4" else "image/jpeg"
            })
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            put(MediaStore.MediaColumns.DATE_ADDED, e.dateAdded / 1000L)
            put(MediaStore.MediaColumns.DATE_MODIFIED, e.dateModified / 1000L)
            if (e.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, e.dateTaken)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return false
        val len = obj.length()
        val wrote = runCatching {
            resolver.openOutputStream(uri)?.use { out ->
                obj.inputStream().use { input -> input.copyTo(out, 1 shl 16) }
            } != null
        }.getOrDefault(false)
        if (!wrote) {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        val finish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        runCatching { resolver.update(uri, finish, null, null) }
        // 核对：长度对不上说明写坏了，删掉这条行，私有副本保留
        val good = runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                c.moveToFirst() && c.getLong(0) == len
            } ?: false
        }.getOrDefault(false)
        if (!good) {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        // 回写时间字段（个别 ROM 会忽略 insert 里的 DATE_ADDED，这里再压一次）
        runCatching {
            val fix = ContentValues().apply {
                put(MediaStore.MediaColumns.DATE_ADDED, e.dateAdded / 1000L)
                put(MediaStore.MediaColumns.DATE_MODIFIED, e.dateModified / 1000L)
                if (e.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, e.dateTaken)
            }
            resolver.update(uri, fix, null, null)
        }
        return true
    }

    /** 老系统 / 非主存储：直接写回原路径，再让系统扫一次并回写时间 */
    private fun plainRestore(ctx: Context, e: Entry, obj: File): Boolean {
        val target = uniqueTarget(e.origPath)
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        if (!relocate(obj, target)) return false
        /*
         * 把 mtime 写回原始值。这一步是「日期变今天」的最后一道闸：
         * 落盘是字节复制，新文件的 mtime 天然是「此刻」，不显式恢复就永久丢了。
         *
         * dateModified 为 0 的（老清单 / 从磁盘补回的条目）退回 dateAdded，
         * 两个都是 0 就跳过——绝不能拿 0 去 set，那会把时间打到 1970。
         */
        val stamp = if (e.dateModified > 0) e.dateModified else e.dateAdded
        if (stamp > 0) runCatching { target.setLastModified(stamp) }
        /*
         * 原路径已经被占用时 [uniqueTarget] 会给文件改名（`xxx_1.mp4`）。
         * 账本里记的还是原路径，磁盘上却是新名字，[RestoreMeta.apply] 按路径
         * 永远对不上，日期补偿就失效了。这里把记录挪到实际落点上。
         */
        if (!target.absolutePath.equals(e.origPath, ignoreCase = true)) {
            runCatching { RestoreMeta.forget(ctx, e.origPath) }
            runCatching {
                RestoreMeta.remember(
                    ctx, target.absolutePath, e.dateAdded, e.dateTaken, e.dateModified
                )
            }
        }
        val latch = CountDownLatch(1)
        var uri: Uri? = null
        runCatching {
            MediaScannerConnection.scanFile(ctx, arrayOf(target.absolutePath), null) { _, u ->
                if (u != null) uri = u
                latch.countDown()
            }
            latch.await(3, TimeUnit.SECONDS)
        }
        val scanned = uri
        if (scanned != null) {
            runCatching {
                val fix = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATE_ADDED, e.dateAdded / 1000L)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, e.dateModified / 1000L)
                    if (e.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, e.dateTaken)
                }
                ctx.contentResolver.update(scanned, fix, null, null)
            }
        }
        // 文件确实落到原位置了就算成功（媒体库收录与否不影响文件本身）
        return target.exists() && target.length() > 0
    }

    // ------------------------------------------------------------------ 体检

    /** 逐项核对清单和磁盘，返回问题描述（空表示全部一致） */
    fun verify(ctx: Context): List<String> {
        ensureForce(ctx)
        val app = ctx.applicationContext
        val problems = ArrayList<String>()
        synchronized(lock) {
            for (e in entries.values) {
                when (e.state) {
                    STATE_MISSING -> problems.add("${e.name}：私有副本已丢失，无法还原")
                    STATE_OK -> {
                        val obj = e.objectFile(app)
                        if (!obj.exists() || obj.length() != e.size) {
                            problems.add("${e.name}：副本大小与记录不符")
                        }
                    }
                    STATE_PENDING -> problems.add("${e.name}：上次搬运未完成")
                }
            }
        }
        return problems
    }
}
