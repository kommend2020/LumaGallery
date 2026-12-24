package com.luma.gallery.data

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.luma.gallery.model.MediaItem
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 「还原日期补偿」账本。
 *
 * 为什么必须有这一层：Android 的媒体库时间字段（DATE_ADDED / DATE_TAKEN /
 * DATE_MODIFIED）**不在文件里**，是 MediaStore 数据库的行。文件一离开原路径，
 * 那一行就被清掉；还原时我们重新 insert 一列并显式写入这些字段，但结果并不总是
 * 由我们决定：
 *
 *  - 目标目录上有 `.nomedia`（相册还在私密文件夹里）时，系统扫描器会跳过整个目录，
 *    刚插进去的行随后可能被删；
 *  - 用户过一阵把相册移出私密，`.nomedia` 被清掉，系统重新扫一遍，
 *    新行的 DATE_ADDED 就是「此刻」——表现就是「日期全变成今天了」；
 *  - 个别 ROM 会忽略 insert / update 里的 DATE_ADDED，自己按当前时间填。
 *
 * 所以还原时把原始时间记在这里，之后**每次刷新只要看到这个路径的行，
 * 就把时间压回去并核对**。核对通过才删记录，因此哪怕中间被系统重建过，
 * 最终也会被修回来。
 *
 * 记录按路径（小写绝对路径）索引，和 [IdLedger] 用的是同一把尺子。
 */
object RestoreMeta {

    private const val FILE = "restore_dates.json"

    /** 最多留这么多条，防止异常情况下无限增长 */
    private const val MAX_ENTRIES = 5000

    /** 超过这个时间还没核对成功就放弃（文件可能已被用户删了） */
    private const val EXPIRE_MS = 30L * 24 * 60 * 60 * 1000

    private const val DAY = 24L * 60 * 60 * 1000
    private const val DAY_SEC = 24L * 60 * 60

    /**
     * 从文件名里抠时间戳，按本地时区解释。
     *
     * 覆盖常见的相机 / 录屏 / 截图命名：
     *  `VID_20240513_010857_481.mp4`、`IMG_20240513_010857.jpg`、
     *  `2024-05-13_01-08-57.mp4`、`Screenshot_20240513_010857.png`。
     *
     * 抠不出合法时间就返回 0——宁可漏修也不猜。
     */
    private fun timeFromName(name: String): Long {
        val m = NAME_TIME.find(name) ?: return 0L
        val (y, mo, d, h, mi, s) = m.destructured
        val year = y.toIntOrNull() ?: return 0L
        val month = mo.toIntOrNull() ?: return 0L
        val day = d.toIntOrNull() ?: return 0L
        val hour = h.toIntOrNull() ?: return 0L
        val min = mi.toIntOrNull() ?: return 0L
        val sec = s.toIntOrNull() ?: return 0L
        if (year !in 2000..2100) return 0L
        if (month !in 1..12 || day !in 1..31) return 0L
        if (hour !in 0..23 || min !in 0..59 || sec !in 0..59) return 0L
        val cal = java.util.Calendar.getInstance()
        cal.clear()
        cal.set(year, month - 1, day, hour, min, sec)
        return cal.timeInMillis
    }

    private val NAME_TIME =
        Regex("""(20\d{2})[-_.]?(\d{2})[-_.]?(\d{2})[-_ T]?(\d{2})[-_.:]?(\d{2})[-_.:]?(\d{2})""")

    class Rec(
        val path: String,
        val dateAdded: Long,
        val dateTaken: Long,
        val dateModified: Long,
        val at: Long
    )

    private val lock = Any()
    private var cache: MutableMap<String, Rec>? = null

    private fun keyOf(absPath: String): String = absPath.trim().lowercase(Locale.ROOT)

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /**
     * 读取账本。[cache] 一旦建好就不再重新读盘。
     *
     * **调用方必须已持有 [lock]**。以前这里挂 `@Synchronized`（锁的是 this），
     * 而外面用的是 `synchronized(lock)`（锁的是另一个对象）——两把不同的锁，
     * 看着像互斥其实不是。统一成 [lock] 一把。
     */
    private fun load(ctx: Context): MutableMap<String, Rec> {
        cache?.let { return it }
        val out = HashMap<String, Rec>(64)
        val f = file(ctx)
        if (f.exists() && f.length() > 0) {
            runCatching {
                val items = JSONObject(f.readText()).optJSONObject("items") ?: JSONObject()
                val keys = items.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = items.optJSONArray(k) ?: continue
                    if (arr.length() < 4) continue
                    out[k] = Rec(
                        path = k,
                        dateAdded = arr.optLong(0, 0L),
                        dateTaken = arr.optLong(1, 0L),
                        dateModified = arr.optLong(2, 0L),
                        at = arr.optLong(3, 0L)
                    )
                }
            }
        }
        cache = out
        return out
    }

    private fun persist(ctx: Context, map: Map<String, Rec>) {
        runCatching {
            val items = JSONObject()
            for ((k, r) in map) {
                val arr = org.json.JSONArray()
                arr.put(r.dateAdded)
                arr.put(r.dateTaken)
                arr.put(r.dateModified)
                arr.put(r.at)
                items.put(k, arr)
            }
            val root = JSONObject()
            root.put("v", 1)
            root.put("items", items)
            val f = file(ctx)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(root.toString())
            /*
             * 直接 rename 覆盖，不要先 delete。
             *
             * Linux 上 rename(2) 是原子的，能直接覆盖目标；先 delete 再 rename
             * 反而制造了一段「旧文件已删、新文件还没就位」的窗口，
             * 这期间进程被杀，账本就整个没了。
             */
            if (!tmp.renameTo(f)) {
                // 极少数文件系统不支持覆盖式 rename：退回直接写
                runCatching { f.writeText(root.toString()) }
                tmp.delete()
            }
        }
    }

    /** 还原前记一笔：这个文件原本的三个时间 */
    fun remember(ctx: Context, absPath: String, dateAdded: Long, dateTaken: Long, dateModified: Long) {
        if (absPath.isBlank()) return
        if (dateAdded <= 0 && dateTaken <= 0 && dateModified <= 0) return
        synchronized(lock) {
            val map = load(ctx)
            val k = keyOf(absPath)
            map[k] = Rec(absPath, dateAdded, dateTaken, dateModified, System.currentTimeMillis())
            // 超量时丢掉最老的
            if (map.size > MAX_ENTRIES) {
                map.entries.sortedBy { it.value.at }
                    .take(map.size - MAX_ENTRIES)
                    .forEach { map.remove(it.key) }
            }
            persist(ctx, map)
        }
    }

    /**
     * 丢掉一条记录。
     *
     * 用在「还原时目标重名、文件被改名」之后：账本里记的还是原路径，
     * 而磁盘上是 `xxx_1.mp4`，两边对不上，[apply] 就永远匹配不到。
     */
    fun forget(ctx: Context, absPath: String) {
        if (absPath.isBlank()) return
        synchronized(lock) {
            val map = load(ctx)
            if (map.remove(keyOf(absPath)) != null) persist(ctx, map)
        }
    }

    /**
     * 把还挂着的记录尽量压回媒体库。
     *
     * 调用时机：每次 [MediaRepository.refresh] 扫完之后（IO 线程）。
     * 只有「已经在索引里、且是 content:// 行」的才处理——文件还没被系统收录时
     * 什么也做不了，留着等下一次。
     *
     * @return 这次核对通过的条数
     */
    fun apply(ctx: Context, items: List<MediaItem>): Int {
        val pending = synchronized(lock) {
            val map = load(ctx)
            if (map.isEmpty()) return 0
            val now = System.currentTimeMillis()
            val gone = map.filterValues { now - it.at > EXPIRE_MS }.keys.toList()
            if (gone.isNotEmpty()) {
                gone.forEach { map.remove(it) }
                persist(ctx, map)
            }
            if (map.isEmpty()) return 0
            map.values.toList()
        }
        // 路径 → 当前条目。只认能用 ContentResolver 更新的那种
        val byPath = HashMap<String, MediaItem>(pending.size * 2)
        for (m in items) {
            if (m.uri.scheme != "content") continue
            val dir = Nomedia.absoluteDirOf(m) ?: continue
            byPath[keyOf("$dir/${m.name}")] = m
        }
        if (byPath.isEmpty()) return 0
        val resolver = ctx.contentResolver
        val done = ArrayList<String>(pending.size)
        var fixed = 0
        for (r in pending) {
            val m = byPath[keyOf(r.path)] ?: continue
            val ok = runCatching {
                val proj = arrayOf(
                    MediaStore.MediaColumns.DATE_ADDED,
                    MediaStore.MediaColumns.DATE_MODIFIED,
                    MediaStore.MediaColumns.DATE_TAKEN
                )
                var needFix = false
                var found = false
                resolver.query(m.uri, proj, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        found = true
                        val curAdded = c.getLong(0)
                        val curModified = c.getLong(1)
                        val curTaken = c.getLong(2)
                        val wantAdded = if (r.dateAdded > 0) r.dateAdded / 1000L else 0L
                        val wantModified = if (r.dateModified > 0) r.dateModified / 1000L else 0L
                        val wantTaken = r.dateTaken
                        // 允许 2 秒误差：有的 ROM 会把秒级时间按整分/整秒做近似
                        var allMatch = true
                        if (wantAdded > 0 && kotlin.math.abs(curAdded - wantAdded) > 2) allMatch = false
                        if (wantModified > 0 && kotlin.math.abs(curModified - wantModified) > 2) allMatch = false
                        if (wantTaken > 0 && kotlin.math.abs(curTaken - wantTaken) > 2000) allMatch = false
                        needFix = !allMatch
                    }
                }
                if (!found) return@runCatching false
                if (!needFix) return@runCatching true
                val v = ContentValues()
                if (r.dateAdded > 0) v.put(MediaStore.MediaColumns.DATE_ADDED, r.dateAdded / 1000L)
                if (r.dateModified > 0) v.put(MediaStore.MediaColumns.DATE_MODIFIED, r.dateModified / 1000L)
                if (r.dateTaken > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    v.put(MediaStore.MediaColumns.DATE_TAKEN, r.dateTaken)
                }
                if (v.size() == 0) return@runCatching true
                resolver.update(m.uri, v, null, null)
                // 再核对一次：更新被 ROM 忽略时就先留着，下次刷新继续试
                var verified = false
                resolver.query(m.uri, proj, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val okAdded = r.dateAdded <= 0 ||
                            kotlin.math.abs(c.getLong(0) - r.dateAdded / 1000L) <= 2
                        val okModified = r.dateModified <= 0 ||
                            kotlin.math.abs(c.getLong(1) - r.dateModified / 1000L) <= 2
                        verified = okAdded && okModified
                    }
                }
                verified
            }.getOrDefault(false)
            if (ok) {
                done.add(keyOf(r.path))
                if (r.dateAdded > 0 || r.dateTaken > 0) fixed++
            }
        }
        if (done.isEmpty()) return 0
        synchronized(lock) {
            val map = load(ctx)
            done.forEach { map.remove(it) }
            persist(ctx, map)
        }
        return fixed
    }

    /**
     * 直接按目录修文件 mtime，不看索引。
     *
     * 为什么要单独一条路：[repairFromDisk] 只能修「索引里有的条目」，而
     * `.nomedia` 目录里的文件是 Luma 自己从磁盘补回来的，索引重建之前
     * 根本不在列表里。用户的相册正好就是这种情况——文件在、索引没跟上，
     * 修复入口就空转了。
     *
     * 只动 mtime 明显是「刚写入」且文件名能给出更早时间的文件，不碰别的。
     */
    fun repairDir(ctx: Context, absDir: String): Int {
        val dir = File(absDir)
        val files = dir.listFiles() ?: return 0
        val now = System.currentTimeMillis()
        var fixed = 0
        for (f in files) {
            if (!f.isFile || f.name.startsWith(".")) continue
            val mtime = f.lastModified()
            // mtime 离现在超过一天就是可信的，不动
            if (mtime > 0 && now - mtime > DAY) continue
            val fromName = timeFromName(f.name)
            if (fromName <= 0 || now - fromName <= DAY) continue
            if (runCatching { f.setLastModified(fromName) }.getOrDefault(false)) fixed++
        }
        // 文件时间修好了，媒体库（尤其 media_type=0 的 files 行）也跟着压回去
        runCatching { stampFilesByPath(ctx, listOf(absDir)) }
        return fixed
    }

    /**
     * 兜底修复：账本里没有记录、时间已经被写成「此刻」的文件。
     *
     * 这里要修两层，缺一层都白干：
     *
     *  1. **文件自身的 mtime**。1.10.0 的还原走 `MediaStore.openOutputStream` 写内容，
     *     写完没调 `setLastModified`，mtime 就停在写入那一刻。所以「日期变成今天」
     *     不是数据库的问题，文件本身的时间戳就已经丢了。
     *  2. **媒体库的 DATE_ADDED / DATE_MODIFIED**。`.nomedia` 目录重扫后系统按当下填。
     *
     * 时间从哪来，按可信度排：
     *  - mtime 离现在超过一天 → 可信，直接用（正常拍摄/下载的文件都这样）；
     *  - 否则从文件名抠（`VID_20240513_010857_481.mp4` 这种相机/录屏命名，带完整到秒的时间）；
     *  - 都没有就不动，宁可漏修也不猜。
     *
     * 只在「候选时间比当前记录早一天以上」时才动手，今天真拍的照片不会被误改。
     * 不删任何文件。
     */
    fun repairFromDisk(ctx: Context, items: List<MediaItem>): Int {
        val resolver = ctx.contentResolver
        val proj = arrayOf(
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val now = System.currentTimeMillis()
        var fixed = 0
        for (m in items) {
            /*
             * 这里不能只认 content://。
             *
             * `.nomedia` 目录里的条目是 Luma 自己从磁盘补回来的，uri 是 file://，
             * 媒体库根本没有它们的行——而这正是「日期变今天」的重灾区。
             * 只修文件 mtime 就能让 Luma 里显示正确，等目录解除隐藏、系统收录时
             * 再由 [apply] 把时间压进数据库。
             */
            val scheme = m.uri.scheme
            if (scheme != "content" && scheme != "file") continue
            val dir = Nomedia.absoluteDirOf(m) ?: continue
            val f = File("$dir/${m.name}")
            if (!f.isFile) continue
            val mtime = f.lastModified()
            val mtimeTrusted = mtime > 0 && now - mtime > DAY
            val fromName = timeFromName(m.name)
            val want = when {
                mtimeTrusted -> mtime
                fromName > 0 && now - fromName > DAY -> fromName
                else -> continue
            }
            var touched = false
            // 第一层：文件本身的时间戳坏了就写回去
            if (!mtimeTrusted && runCatching { f.setLastModified(want) }.getOrDefault(false)) {
                touched = true
            }
            // 第二层：媒体库里有行就一起压回去
            if (scheme == "content") {
                val curAdded = runCatching {
                    resolver.query(m.uri, proj, null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getLong(0) else -1L
                    } ?: -1L
                }.getOrDefault(-1L)
                if (curAdded > 0L && curAdded > want / 1000L + DAY_SEC) {
                    val v = ContentValues().apply {
                        put(MediaStore.MediaColumns.DATE_ADDED, want / 1000L)
                        put(MediaStore.MediaColumns.DATE_MODIFIED, want / 1000L)
                    }
                    if (runCatching { resolver.update(m.uri, v, null, null) > 0 }.getOrDefault(false)) {
                        touched = true
                    }
                }
            }
            if (touched) fixed++
        }
        return fixed
    }

    /**
     * 一个文件「真实」的时间。0 表示拿不准，调用方应当什么都不做。
     *
     * 顺序：mtime（离现在超过一天才算数）→ 文件名里的时间戳。
     * 都不成立就返回 0——宁可漏修，不能把今天拍的改成去年的。
     */
    private fun bestTime(f: File, now: Long): Long {
        val mt = f.lastModified()
        if (mt > 0 && now - mt > DAY) return mt
        val fn = timeFromName(f.name)
        if (fn > 0 && now - fn > DAY) return fn
        return 0L
    }

    /**
     * 系统刚扫完一批目录，立刻把入库时间压回文件自身的真实时间。
     *
     * 为什么必须有这一步：`MediaScanner` 新建行时 `DATE_ADDED` 取的是**扫描那一刻**，
     * 不是文件的 mtime。所以「移出私密文件夹」「关掉 .nomedia」这类操作做完，
     * 系统一重扫，日期必然全变成今天——用户之前来回切一遍、日期就坏一次，就是这个。
     *
     * 扫描器只给路径和 uri，所以这里按路径对回去，拿 mtime 覆盖
     * `DATE_ADDED` / `DATE_MODIFIED`。拿不准时间的文件不动，交给系统默认。
     */
    fun stampAfterScan(ctx: Context, dirs: Collection<String>): Int {
        val now = System.currentTimeMillis()
        val files = ArrayList<File>(256)
        for (d in dirs) {
            if (d.isBlank()) continue
            val list = File(d).listFiles() ?: continue
            for (f in list) {
                if (!f.isFile || f.name.startsWith(".")) continue
                if (!MEDIA_EXT.any { f.name.endsWith(it, ignoreCase = true) }) continue
                files.add(f)
            }
        }
        if (files.isEmpty()) return 0
        val byPath = HashMap<String, File>(files.size * 2)
        for (f in files) byPath[f.absolutePath] = f
        val uris = HashMap<String, android.net.Uri>(files.size * 2)
        val latch = java.util.concurrent.CountDownLatch(files.size)
        runCatching {
            android.media.MediaScannerConnection.scanFile(
                ctx, files.map { it.absolutePath }.toTypedArray(), null
            ) { path, uri ->
                if (path != null && uri != null) synchronized(uris) { uris[path] = uri }
                latch.countDown()
            }
            latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
        }
        if (uris.isEmpty()) return 0
        val resolver = ctx.contentResolver
        var fixed = 0
        for ((path, uri) in uris) {
            val f = byPath[path] ?: continue
            val want = bestTime(f, now)
            if (want <= 0L) continue
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DATE_ADDED, want / 1000L)
                put(MediaStore.MediaColumns.DATE_MODIFIED, want / 1000L)
            }
            if (runCatching { resolver.update(uri, v, null, null) > 0 }.getOrDefault(false)) {
                fixed++
            }
        }
        // scanFile 只回媒体类型的行，media_type=0 的那批要按路径单独兜
        fixed += runCatching { stampFilesByPath(ctx, dirs) }.getOrDefault(0)
        return fixed
    }

    /**
     * 按磁盘路径直接改 `files` 表的入库时间。
     *
     * 为什么需要这条：`video` / `images` 表查不到的行，`files` 表里可能还在。
     * 实测过一个相册——`.nomedia` 目录被扫描器登记成 `media_type=0` 的普通文件，
     * `video` 表空空，`files` 表里 4 行齐全，`date_added` 全是还原那一刻。
     * 系统相册读的正是 `files`，所以界面上就是「今天添加」。
     *
     * 按 `_data` 匹配，一次 update 覆盖该路径的所有行。拿不准时间的文件不动。
     */
    fun stampFilesByPath(ctx: Context, dirs: Collection<String>): Int {
        val now = System.currentTimeMillis()
        val resolver = ctx.contentResolver
        val base = MediaStore.Files.getContentUri("external")
        var fixed = 0
        for (d in dirs) {
            if (d.isBlank()) continue
            val list = File(d).listFiles() ?: continue
            for (f in list) {
                if (!f.isFile || f.name.startsWith(".")) continue
                val want = bestTime(f, now)
                if (want <= 0L) continue
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATE_ADDED, want / 1000L)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, want / 1000L)
                }
                val n = runCatching {
                    resolver.update(base, v, "${MediaStore.MediaColumns.DATA} = ?", arrayOf(f.absolutePath))
                }.getOrDefault(0)
                if (n > 0) fixed++
            }
        }
        return fixed
    }

    private val MEDIA_EXT = listOf(
        ".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif", ".gif", ".bmp", ".dng",
        ".mp4", ".mov", ".mkv", ".avi", ".3gp", ".webm", ".m4v", ".ts"
    )

    /** 「重建索引」时一起清掉 */
    fun clear(ctx: Context) {
        synchronized(lock) {
            cache = HashMap()
            file(ctx).delete()
        }
    }
}
