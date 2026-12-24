package com.luma.gallery.data

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import com.luma.gallery.model.MediaItem
import com.luma.gallery.ui.ThumbLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「打不开的照片 / 播不了的视频」的识别与隐藏。
 *
 * 判定分两步，尽量把开销压到最低：
 *
 * 1. **先看媒体库给的元数据**（纯内存，零 IO）：宽高缺失、大小为 0、视频时长为空。
 *    MediaStore 扫描时就解析过一遍，它都拿不到宽高说明这个文件当时就读不通——
 *    用户看到的那批「分辨率未知 / 时长空白 / 轨道数 0」正是这一类。
 * 2. **再后台真读一次**：只有被 1 判为可疑的才去解码（图片读尺寸、视频数轨道），
 *    一次最多两百多个、整体限时 6 秒，读完把结论缓存下来。真能读的会被放回列表，
 *    免得「文件其实没问题、只是媒体库没索引好」的也被误伤。
 *
 * 结论只存在内存里，进程重启后重新判；文件本身不会被删除、移动或修改。
 */
object BrokenMedia {

    private const val UNKNOWN = 0
    private const val OK = 1
    private const val BAD = 2

    /** id → 结论，值见上面三个常量。只存「可疑项」的结论，正常项不占地方 */
    private val verdicts = HashMap<Long, Int>()
    private val lock = Any()

    /** 开关的进程内缓存：`isHidden` 会在列表构建时被调用上千次，不能每次都读 XML */
    @Volatile
    private var cachedEnabled: Boolean? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)

    fun enabled(ctx: Context): Boolean {
        cachedEnabled?.let { return it }
        val v = runCatching { Settings.hideBroken(ctx) }.getOrDefault(false)
        cachedEnabled = v
        return v
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        cachedEnabled = on
        Settings.setHideBroken(ctx, on)
        // 关掉之后结论就不用留了；重新打开时按当时的媒体库重算一遍更准
        if (!on) synchronized(lock) { verdicts.clear() }
    }

    /** 元数据就可疑：宽高缺失 / 0 字节 / 视频没时长 */
    fun suspect(m: MediaItem): Boolean {
        /*
         * 从磁盘补回来的条目（file://）本来就没有分辨率和时长——那是「媒体库没索引
         * 它」，不是「文件打不开」。私密文件夹里的内容全走这条路，以前它们一律被
         * 判成可疑、在验证出结果之前先藏起来，于是刚打开时整片私密相册是空的，
         * 每次刷新只验两三百条，看起来就是「刷新一下多几个」。
         */
        if (m.uri.scheme == "file") return false
        return when {
            m.size <= 0L -> true
            m.width <= 0 || m.height <= 0 -> true
            m.isVideo && m.duration <= 0L -> true
            else -> false
        }
    }

    /** 界面用这个判断要不要显示；只在开关打开时才隐藏 */
    fun isHidden(ctx: Context, m: MediaItem): Boolean {
        if (!enabled(ctx)) return false
        return when (synchronized(lock) { verdicts[m.id] } ?: UNKNOWN) {
            OK -> false
            BAD -> true
            // 还没验过：先按元数据判，可疑的先藏起来，验完确实能读的会自动回来
            else -> suspect(m)
        }
    }

    /**
     * 后台把「可疑但还没验过」的读一遍。可以在任何线程调用，重复调用会被合并。
     */
    fun verifySoon(ctx: Context, all: List<MediaItem>) {
        if (all.isEmpty() || !enabled(ctx)) return
        if (!running.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        val targets = ArrayList<MediaItem>()
        synchronized(lock) {
            for (m in all) {
                if (!suspect(m)) continue
                if (verdicts.containsKey(m.id)) continue
                targets.add(m)
                // 一次验太多会把 IO 按住不放：剩下的等下一次刷新再说
                if (targets.size >= 240) break
            }
        }
        if (targets.isEmpty()) {
            running.set(false)
            return
        }
        scope.launch {
            var rescued = false
            val started = SystemClock.elapsedRealtime()
            for (m in targets) {
                // 整体限时：个别文件读起来很慢时不要拖住整轮，剩下的下次再验
                if (SystemClock.elapsedRealtime() - started > 6000) break
                val ok = runCatching { probe(app, m) }.getOrDefault(false)
                synchronized(lock) { verdicts[m.id] = if (ok) OK else BAD }
                if (ok) rescued = true
            }
            running.set(false)
            // 有「其实能读」的被救回来 → 让界面重画，把它们放回列表
            if (rescued) {
                withContext(Dispatchers.Main) {
                    runCatching { MediaRepository.get(app).refreshBrokenFilter() }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 真读一次

    private fun probe(ctx: Context, m: MediaItem): Boolean =
        if (m.isVideo) probeVideo(ctx, m) else probeImage(ctx, m)

    private fun probeImage(ctx: Context, m: MediaItem): Boolean {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            ThumbLoader.openStream(m)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }
        if (opts.outWidth > 0 && opts.outHeight > 0) return true
        // 媒体库那条记录读不通时，再按磁盘上的真实文件试一次
        val abs = ThumbLoader.absolutePathOf(m) ?: return false
        val o2 = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(abs, o2) }
        return o2.outWidth > 0 && o2.outHeight > 0
    }

    private fun probeVideo(ctx: Context, m: MediaItem): Boolean {
        val ex = MediaExtractor()
        try {
            var opened = runCatching {
                if (m.uri.scheme == "file") {
                    val p = m.uri.path ?: return@runCatching false
                    ex.setDataSource(p)
                } else {
                    ex.setDataSource(ctx, m.uri, null)
                }
                true
            }.getOrDefault(false)
            if (!opened) {
                val abs = ThumbLoader.absolutePathOf(m) ?: return false
                opened = runCatching { ex.setDataSource(abs); true }.getOrDefault(false)
            }
            if (!opened) return false
            for (i in 0 until ex.trackCount) {
                val mime = runCatching {
                    ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                }.getOrNull() ?: continue
                if (mime.startsWith("video/")) return true
            }
            return false
        } finally {
            runCatching { ex.release() }
        }
    }
}
