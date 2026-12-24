package com.luma.gallery.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import com.luma.gallery.model.MediaItem
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.withLock

/**
 * 三级缩略图缓存：内存 LruCache → 磁盘（cacheDir/thumbs）→ 系统 MediaStore。
 * 保证滑动时不卡顿，二次进入无需重复解码。
 */
object ThumbLoader {

    /**
     * 缩略图缓存版本。取帧/解码逻辑一改就要 +1：
     * 旧版本写进磁盘的「黑图」「绿屏」不换名字会一直被读出来，
     * 用户看到的就是「怎么刷新都没变化」。
     */
    private const val CACHE_VER = 3

    private lateinit var app: Context
    private var mem: LruCache<String, Bitmap>? = null
    private var fullMem: LruCache<Long, Bitmap>? = null
    private val main = Handler(Looper.getMainLooper())
    private val seq = AtomicInteger(0)

    private val executor by lazy {
        ThreadPoolExecutor(
            // 2 条就够：缩略图解码本身很快，线程多了只会让瞬时内存翻倍
            2, 2, 30L, TimeUnit.SECONDS,
            LinkedBlockingDeque(48),
            { r -> Thread(r, "luma-thumb-${seq.incrementAndGet()}").apply { priority = Thread.NORM_PRIORITY - 1 } },
            ThreadPoolExecutor.DiscardOldestPolicy()
        )
    }

    /** 全尺寸解码只允许一张同时进行（见 requestFull 里的说明） */
    private val fullLock = java.util.concurrent.locks.ReentrantLock()

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        val heap = Runtime.getRuntime().maxMemory() / 1024
        val cacheSize = (heap / 6).toInt()
        mem = object : LruCache<String, Bitmap>(cacheSize) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
        }
        fullMem = object : LruCache<Long, Bitmap>((heap / 5).toInt()) {
            override fun sizeOf(key: Long, value: Bitmap) = value.byteCount / 1024
        }
    }

    private fun thumbDir(): File {
        val d = File(app.cacheDir, "thumbs")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun request(item: MediaItem, sizePx: Int, target: ImageView) {
        if (!::app.isInitialized) init(target.context)
        val bucket = normalize(sizePx)
        val key = "${item.id}@$bucket"
        /*
         * 这一格已经绑着同一张图（不管是已显示还是正在解码）→ 直接返回。
         *
         * 滚动时 RecyclerView 会把同一个格子反复 bind（只是换了数据位置），
         * 以前每次都会先 setImageDrawable(null) 再排队解码：画面先闪一下白，
         * 再淡入；缓存刚好被 trim 掉时，滑回来还要重解一次。
         * 失败时会把 tag 清空（见下面的 post），所以「解不出来」不会卡死重试。
         */
        if (target.tag == key) return
        val cached = mem?.get(key)
        target.tag = key
        if (cached != null) {
            target.setImageBitmap(cached)
            target.alpha = 1f
            return
        }
        target.setImageDrawable(null)
        executor.execute {
            val bmp = load(item, bucket)
            if (bmp == null) {
                // 解不出来：放开这个格子的绑定，下次 bind 还能再试一次
                main.post { if (target.tag == key) target.tag = null }
                return@execute
            }
            mem?.put(key, bmp)
            main.post {
                if (target.tag == key) {
                    target.setImageBitmap(bmp)
                    target.alpha = 0f
                    target.animate().alpha(1f).setDuration(180).start()
                }
            }
        }
    }

    private fun normalize(sizePx: Int): Int {
        var s = 128
        while (s < sizePx && s < 1024) s *= 2
        return s
    }

    /** 同步拿一张首帧/缩略图（编辑器预览失败时用它铺一张静帧，别留纯黑） */
    fun frameFor(item: MediaItem, sizePx: Int = 720): Bitmap? {
        if (!::app.isInitialized) return null
        return runCatching { load(item, normalize(sizePx)) }.getOrNull()
    }

    private fun load(item: MediaItem, size: Int): Bitmap? {
        // 缓存文件名带版本号：取帧逻辑一变，旧的「黑图 / 绿屏」必须自动作废。
        // 以前缓存名只有 id+尺寸，一旦写进去一张坏帧，之后无论怎么刷新都是它。
        val f = File(thumbDir(), "v${CACHE_VER}_${item.id}_$size.jpg")
        if (f.exists() && f.length() > 0) {
            val b = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            if (b != null && !looksBroken(b)) return b
            // 缓存里是坏图就删掉重新解，别继续用它
            runCatching { f.delete() }
        }
        val bmp = capBitmap(decodeFromStore(item, size)) ?: return null
        runCatching {
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        }
        return bmp
    }

    /**
     * 统一取流：`file://`（.nomedia 隐藏期间从磁盘补回来的条目）直接读文件，
     * 其余走 ContentResolver。以前一律用 openInputStream，个别机型对 file:// 会抛
     * FileNotFoundException，表现就是「隐藏之后图片打不开」。
     */
    fun openStream(item: MediaItem): java.io.InputStream? {
        if (item.uri.scheme == "file") {
            val p = item.uri.path
            if (p != null) {
                val f = java.io.File(p)
                if (f.exists() && f.length() > 0) return java.io.FileInputStream(f)
            }
        } else {
            // content:// 正常路径
            val fromProvider = runCatching {
                app.contentResolver.openInputStream(item.uri)
            }.getOrNull()
            if (fromProvider != null) return fromProvider
        }
        /*
         * 兜底：ContentResolver 打不开时改用磁盘上的真实文件。
         *
         * 触发场景很常见：MediaStore 里的 id 被系统重新分配过、或者条目是从索引
         * 里重建出来的（id 是算出来的负数），content:// 就指向了一个不存在的行。
         * 以前这里直接返回 null，界面上就是「有缩略图、点开什么都没有」。
         * 文件还在硬盘上，按 path + name 拼出来照样能读。
         */
        val abs = absolutePathOf(item) ?: return null
        return runCatching { java.io.FileInputStream(java.io.File(abs)) }.getOrNull()
    }

    private fun decodeFromStore(item: MediaItem, size: Int): Bitmap? {
        // .nomedia 隐藏掉的条目只有 file:// 地址，loadThumbnail 用不了，直接解码文件
        val isFile = item.uri.scheme == "file"

        // ① Q+ 的 content://：先问系统要缩略图，快，而且系统对超大图有专门处理。
        //    但它在超大分辨率 / 特殊编码的图上会抛异常或返回空图，**必须**有退路，
        //    否则就成了「某些大图永远没有缩略图」。
        if (!isFile && !item.isVideo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val quick = try {
                app.contentResolver.loadThumbnail(item.uri, Size(size, size), null)
            } catch (_: Throwable) {
                null
            }
            if (quick != null && quick.width >= 2 && quick.height >= 2) return quick
        }

        // ② 自己降采样解码（file:// 或系统缩略图失败时）
        if (!item.isVideo) return decodeSampled(item, size)

        return videoFrame(item, size)
    }

    /**
     * 视频取帧。
     *
     * 以前的写法只有一句 `mmr.frameAtTime`，等于 `OPTION_CLOSEST_SYNC`：只取关键帧。
     * 这带来三类问题，正好对上用户反馈的三种现象：
     * · 第一个关键帧不在 0 秒 → 取到 null → **外面预览是黑的**；
     * · HDR / 10bit / 特殊 profile 解码出半帧 → **全绿扫描线**；
     * · 只解一帧，失败就没有第二选择 → 只能一直黑着。
     *
     * 现在按「系统缩略图 → 多时间点 + 两种 option → 坏帧检测」的顺序来。
     */
    private fun videoFrame(item: MediaItem, size: Int): Bitmap? {
        // A. 系统视频缩略图（Android 10+）。系统那条管线对 HDR、10bit、厂商私有
        //    profile 的处理比 MediaMetadataRetriever 稳得多，绿屏基本都出在这里。
        if (item.uri.scheme != "file" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val sys = runCatching {
                app.contentResolver.loadThumbnail(item.uri, Size(size, size), null)
            }.getOrNull()
            if (sys != null && !looksBroken(sys) && !looksBlack(sys)) {
                return scaleToLong(sys, size)
            }
            // 系统给的是黑图就先留着当保底，接着自己再找一个更亮的
            if (sys != null) runCatching { sys.recycle() }
        }

        val mmr = MediaMetadataRetriever()
        try {
            if (!openRetriever(mmr, item)) return null
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L

            // 候选时间点：从 0 开始，再往深处找。很多视频开头是黑场淡入，
            // 或者第一个 I 帧在 1~2 秒之后，只看 0 秒就会误判成「没有首帧」。
            val times = LinkedHashSet<Long>()
            times.add(0L)
            times.add(1_000L)
            times.add(100L)
            if (durMs > 2_000L) times.add(durMs / 10)
            if (durMs > 4_000L) times.add(durMs / 4)

            var fallback: Bitmap? = null
            for (t in times) {
                for (opt in intArrayOf(
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MediaMetadataRetriever.OPTION_CLOSEST
                )) {
                    val b = frameAt(mmr, t * 1000L, opt, size) ?: continue
                    // 绿屏 / 花屏直接丢掉，它比黑块更难看，宁可显示视频图标
                    if (looksBroken(b)) {
                        runCatching { b.recycle() }
                        continue
                    }
                    // 先判断再回收：recycle 之后再去 getPixel 会直接崩
                    if (!looksBlack(b)) {
                        val prev = fallback
                        fallback = null
                        if (prev != null) runCatching { prev.recycle() }
                        return scaleToLong(b, size)
                    }
                    // 黑场：先留着当保底，继续往后找更亮的
                    val prev = fallback
                    if (prev == null) {
                        fallback = b
                    } else if (avgLuma(b) > avgLuma(prev) + 6) {
                        runCatching { prev.recycle() }
                        fallback = b
                    } else {
                        runCatching { b.recycle() }
                    }
                }
            }
            return fallback?.let { scaleToLong(it, size) }
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { mmr.release() }
        }
    }

    /**
     * 给 retriever 挂数据源。
     * content:// 打不开时用绝对路径再试一次：部分机型上媒体库条目被重建过，
     * 旧 uri 已经失效，但文件本身还好好躺在原处。
     */
    private fun openRetriever(mmr: MediaMetadataRetriever, item: MediaItem): Boolean {
        val ok = runCatching {
            val p = item.uri.path
            if (item.uri.scheme == "file" && p != null) mmr.setDataSource(p)
            else mmr.setDataSource(app, item.uri)
            true
        }.getOrDefault(false)
        if (ok) return true
        val abs = absolutePathOf(item) ?: return false
        if (!File(abs).exists()) return false
        return runCatching { mmr.setDataSource(abs); true }.getOrDefault(false)
    }

    /**
     * 由「相对目录 + 文件名」还原出磁盘上的绝对路径。
     *
     * `path` 有时是 RELATIVE_PATH（`DCIM/Camera/`），有时是从索引里重建出来的
     * 绝对路径，两种都要认；拼出来的文件必须真的存在才算数，免得把症状
     * 从「打不开」换成「读到一半报错」。
     */
    fun absolutePathOf(item: MediaItem): String? {
        val rel = item.path.trim()
        if (rel.isBlank()) return null
        val root = android.os.Environment.getExternalStorageDirectory().absolutePath
        val dir = if (rel.startsWith("/")) rel.trimEnd('/') else "$root/${rel.trimEnd('/')}"
        val direct = java.io.File(dir, item.name)
        if (direct.exists() && direct.length() > 0) return direct.absolutePath
        // RELATIVE_PATH 偶尔会带重复层级（`storage/emulated/0/DCIM/...`），再试一种拼法
        val alt = java.io.File(root, rel.trimEnd('/') + "/" + item.name)
        if (alt.exists() && alt.length() > 0) return alt.absolutePath
        return null
    }

    /**
     * 取一帧。API 27+ 优先用 `getScaledFrameAtTime`：
     * 让解码器直接输出目标尺寸，既省内存，也避开了「解出超大一帧再缩」时
     * 硬件解码器给半帧 / 绿帧的情况。
     */
    private fun frameAt(
        mmr: MediaMetadataRetriever,
        timeUs: Long,
        option: Int,
        size: Int
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching { mmr.getScaledFrameAtTime(timeUs, option, size, size) }
                .getOrNull()?.let { return it }
        }
        return runCatching { mmr.getFrameAtTime(timeUs, option) }.getOrNull()
    }

    /** 按长边等比缩到目标尺寸，别把竖屏视频拉成正方形 */
    private fun scaleToLong(bmp: Bitmap, size: Int): Bitmap {
        val long = maxOf(bmp.width, bmp.height).coerceAtLeast(1)
        if (long <= size) return bmp
        val scale = size.toFloat() / long
        return runCatching {
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true
            ).also { bmp.recycle() }
        }.getOrDefault(bmp)
    }

    /**
     * 绿屏 / 花屏检测。
     *
     * 硬件解码器在 HDR、10bit、非关键帧上失败时，最常见的产物就是整帧被填成
     * 0x00FF00（或者只剩 G 通道）。采样中心区域，如果绝大多数像素都是
     * 「绿色通道远高于红和蓝」，就认为这一帧不能看，换时间点重取。
     */
    private fun looksBroken(bmp: Bitmap): Boolean {
        if (bmp.width < 4 || bmp.height < 4) return true
        var green = 0
        var total = 0
        val stepX = (bmp.width / 12).coerceAtLeast(1)
        val stepY = (bmp.height / 12).coerceAtLeast(1)
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                val c = runCatching { bmp.getPixel(x, y) }.getOrDefault(0)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (g > 90 && g > r * 2 + 16 && g > b * 2 + 16) green++
                total++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && green * 100 / total >= 70
    }

    /** 平均亮度（0~255），用来比较哪个候选帧更适合当封面 */
    private fun avgLuma(bmp: Bitmap): Int {
        var sum = 0L
        var n = 0
        val stepX = (bmp.width / 8).coerceAtLeast(1)
        val stepY = (bmp.height / 8).coerceAtLeast(1)
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                val c = runCatching { bmp.getPixel(x, y) }.getOrDefault(0)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                sum += (r * 299 + g * 587 + b * 114) / 1000
                n++
                x += stepX
            }
            y += stepY
        }
        return if (n == 0) 0 else (sum / n).toInt()
    }

    /** 几乎是纯黑：这种帧当封面等于没有封面，继续找更亮的 */
    private fun looksBlack(bmp: Bitmap): Boolean = avgLuma(bmp) < 10

    /**
     * 降采样解码一张图。
     *
     * 两个要点：
     * 1. 先读边界再按长边算 `inSampleSize`，绝不整图解码（超大图会直接把进程打死）；
     * 2. 解不出来（OOM、编码特殊）就**加倍降采样重试**，
     *    而不是一次失败就当作「这张图坏了」返回 null——那正是「有的图永远没缩略图」的原因。
     */
    private fun decodeSampled(item: MediaItem, target: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            openStream(item)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        } catch (_: Throwable) {
            return null
        }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = sampleSize(w, h, target)
        repeat(4) {
            val opts = BitmapFactory.Options()
            opts.inSampleSize = sample
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888
            val bmp = try {
                openStream(item)?.use { BitmapFactory.decodeStream(it, null, opts) }
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) return bmp
            if (sample >= 128) return null
            sample *= 2
        }
        return null
    }

    /**
     * 按「长边」算降采样倍数。
     * 以前按两条边一起判断，遇到超宽全景图（比如 20000×3000）就会退化成 1，
     * 直接解出上亿像素的位图，一画到 Canvas 上就崩（trying to draw too large bitmap）。
     */
    private fun sampleSize(w: Int, h: Int, target: Int): Int {
        if (w <= 0 || h <= 0 || target <= 0) return 1
        var sample = 1
        val longest = maxOf(w, h)
        while (longest / sample > target && sample < 64) sample *= 2
        return sample
    }

    /**
     * 兜底：解出来还是太大就整体缩一次，绝不让它进 Canvas。
     * Canvas 对单张位图有硬上限（约 100MB 像素/纹理），超了会直接抛
     * RuntimeException 把整个应用带崩，所以这里按「长边」和「总字节」双重卡住。
     */
    private fun capBitmap(
        bmp: Bitmap?,
        maxBytes: Int = 32 * 1024 * 1024,
        maxDim: Int = 4096
    ): Bitmap? {
        if (bmp == null) return null
        val longest = maxOf(bmp.width, bmp.height)
        val dimScale = if (longest > maxDim) maxDim.toFloat() / longest else 1f
        val byteScale = if (bmp.byteCount > maxBytes) {
            kotlin.math.sqrt(maxBytes.toFloat() / bmp.byteCount.toFloat())
        } else 1f
        val scale = minOf(dimScale, byteScale)
        if (scale >= 0.999f) return bmp
        return try {
            val w = (bmp.width * scale).toInt().coerceAtLeast(1)
            val h = (bmp.height * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            bmp.recycle()
            scaled
        } catch (t: Throwable) {
            bmp
        }
    }

    /** 可用内存里拿出多少给「一张全屏大图」：越多越清楚，但别把进程顶死 */
    private fun fullBudgetBytes(): Int {
        val max = Runtime.getRuntime().maxMemory()
        return (max / 5).coerceIn(24L * 1024 * 1024, 128L * 1024 * 1024).toInt()
    }

    /** 查看大图 */
    fun requestFull(item: MediaItem, maxDim: Int, onReady: (Bitmap?) -> Unit) {
        if (!::app.isInitialized) return
        val cached = fullMem?.get(item.id)
        if (cached != null) {
            onReady(cached)
            return
        }
        executor.execute {
            /*
             * 大图解码一次就要几十上百 MB 的**瞬时**内存（libjpeg 的内部缓冲 + 目标位图），
             * 四个线程同时解四张 4800 万像素的照片，峰值直接冲到 GB 级：
             * 系统开始杀进程、反复 GC，用户看到的就是「点开相册手机死机」。
             * 这里用一把全局闩，保证同一时刻只有一张大图在解。
             */
            val bmp = fullLock.withLock {
                val b = if (item.isVideo) decodeFromStore(item, maxDim)
                else capBitmap(decodeSampled(item, maxDim), fullBudgetBytes(), 6144)
                b
            }
            if (bmp != null) fullMem?.put(item.id, bmp)
            main.post { onReady(bmp) }
        }
    }

    /**
     * 让出缓存，配合 `Application.onTrimMemory`。
     * 这些都是可重建的缓存，丢掉只会让下次加载慢一点，不会丢用户数据。
     */
    fun trimMemory(clearThumbs: Boolean) {
        fullMem?.evictAll()
        if (clearThumbs) mem?.evictAll()
    }

    fun prefetch(items: List<MediaItem>, sizePx: Int, limit: Int = 12) {
        if (!::app.isInitialized) return
        items.take(limit).forEach { item ->
            val bucket = normalize(sizePx)
            val key = "${item.id}@$bucket"
            if (mem?.get(key) == null) {
                executor.execute { load(item, bucket)?.let { mem?.put(key, it) } }
            }
        }
    }

    /** 磁盘缩略图占用的空间，设置页显示用 */
    fun diskSizeText(context: Context): String {
        val dir = File(context.applicationContext.cacheDir, "thumbs")
        var total = 0L
        dir.listFiles()?.forEach { total += it.length() }
        return when {
            total <= 0L -> "空"
            total < 1024L * 1024L -> "${total / 1024} KB"
            else -> String.format(java.util.Locale.US, "%.1f MB", total / 1048576.0)
        }
    }

    fun clearDisk() {
        if (!::app.isInitialized) return
        thumbDir().listFiles()?.forEach { it.delete() }
        mem?.evictAll()
        fullMem?.evictAll()
    }
}
