package com.luma.gallery.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Movie
import android.graphics.PixelFormat
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.luma.gallery.model.MediaItem
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 动图（GIF）播放。
 *
 * 图片页原来的取图链路是「解一张位图 → 交给 ZoomableImageView」，
 * 位图天生只有一帧，所以 GIF 打开后只会停在第一帧。
 * 这里不碰那条链路，只是**多给一个 Drawable 出口**：
 *
 * · Android 9（API 28）+：系统自带的 [AnimatedImageDrawable]，
 *   逐帧解码是原生的，内存只跟单帧有关，大 GIF 也不会把堆顶爆；
 * · 更老的系统：退回 [Movie]。它同样是「按时间画帧」，只是解码在 Java 层，
 *   大文件会慢一点，但至少能动，而不是一张静止图。
 *
 * 加载顺序：后台线程把字节读进内存 → 回主线程建 Drawable。
 * 建 Drawable 必须在主线程：动画帧的回调要靠主线程的 Choreographer 驱动。
 */
object GifPlayer {

    /** 单个文件的读取上限：真实 GIF 极少超过这个数，超了多半不是动图 */
    private const val MAX_BYTES = 64L * 1024 * 1024

    /** 帧尺寸上限：再大就按比例缩，缩放预览不需要原尺寸 */
    private const val MAX_DIM = 2048

    private val main = Handler(Looper.getMainLooper())

    private val io: ThreadPoolExecutor = ThreadPoolExecutor(
        1, 1, 20L, TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        { r -> Thread(r, "luma-gif").apply { priority = Thread.NORM_PRIORITY - 1 } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    /** 列表里判断要不要走动图分支 */
    fun isGif(item: MediaItem): Boolean = item.isGif

    /**
     * 读文件并造一个可播放的 Drawable。
     *
     * [onReady] 一定回主线程；失败时给 null，调用方退回静态首帧即可。
     * 调用方要用 `item.id` 自己校验回调是否过期（翻页很快时会串页）。
     */
    fun load(item: MediaItem, onReady: (Drawable?) -> Unit) {
        io.execute {
            val bytes = runCatching { readBytes(item) }.getOrNull()
            if (bytes == null || bytes.size < 16) {
                main.post { onReady(null) }
                return@execute
            }
            main.post {
                val d = runCatching { build(bytes) }.getOrNull()
                onReady(d)
            }
        }
    }

    private fun readBytes(item: MediaItem): ByteArray? {
        val input = ThumbLoader.openStream(item) ?: return null
        input.use { ins ->
            val size = if (item.size in 1..MAX_BYTES) item.size.toInt() else 64 * 1024
            val out = ByteArrayOutputStream(size)
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_BYTES) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun build(bytes: ByteArray): Drawable? {
        // 只在 28+ 才碰 ImageDecoder 这条链路：老系统上这些类根本不存在，
        // 连方法都不进去，类校验也就不会碰到它们
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            buildAnimated(bytes)?.let { return it }
        }
        // 老系统，或新系统这条文件解不出动图：交给 Movie 再试一次
        return buildMovie(bytes)
    }

    /** API 28+ 的原生动画解码 */
    private fun buildAnimated(bytes: ByteArray): Drawable? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        // 少数机型不允许对动图做目标尺寸缩放，失败时退回原尺寸再解一次
        decodeAnimated(bytes, resize = true)?.let { return it }
        return decodeAnimated(bytes, resize = false)
    }

    private fun decodeAnimated(bytes: ByteArray, resize: Boolean): Drawable? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val d = runCatching {
            val source = android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))
            android.graphics.ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                if (!resize) return@decodeDrawable
                val w = info.size.width
                val h = info.size.height
                val longest = maxOf(w, h)
                // 尺寸特别夸张的动图缩一下：缩放预览用不到原尺寸，
                // 但每帧都是整张位图，尺寸翻倍内存就是四倍
                if (w > 0 && h > 0 && longest > MAX_DIM) {
                    val k = MAX_DIM.toFloat() / longest
                    decoder.setTargetSize(
                        (w * k).toInt().coerceAtLeast(1),
                        (h * k).toInt().coerceAtLeast(1)
                    )
                }
            }
        }.getOrNull() ?: return null

        if (d is AnimatedImageDrawable) {
            // 默认只播一遍；相册里的动图应当一直循环
            runCatching { d.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE }
        }
        // 单帧 GIF 会解成 BitmapDrawable：能显示就行，交给外层当静态图用
        return d
    }

    @Suppress("DEPRECATION")
    private fun buildMovie(bytes: ByteArray): Drawable? {
        val movie = runCatching { Movie.decodeByteArray(bytes, 0, bytes.size) }.getOrNull() ?: return null
        if (movie.width() <= 0 || movie.height() <= 0) return null
        return MovieDrawable(movie)
    }

    /** 开始播放；对象不对（静态位图）就什么都不做 */
    fun start(d: Drawable?) {
        when (d) {
            is AnimatedImageDrawable -> runCatching { if (!d.isRunning) d.start() }
            is MovieDrawable -> d.start()
        }
    }

    /** 暂停 / 离开页面时停掉，避免不可见的页面还在逐帧解码耗电 */
    fun stop(d: Drawable?) {
        when (d) {
            is AnimatedImageDrawable -> runCatching { d.stop() }
            is MovieDrawable -> d.stop()
        }
    }

    /**
     * 老系统的动图 Drawable。
     *
     * [Movie] 只提供「把第 N 毫秒画到画布上」，没有自己的时钟，
     * 所以这里按 `uptimeMillis` 算当前该画哪一帧，画完再请求下一次重绘。
     * 时间用取模而不是累加：页面切走再回来不会因为「欠了几秒」一下跳很多帧。
     */
    private class MovieDrawable(private val movie: Movie) : Drawable() {

        private var startedAt = 0L
        private var running = false

        private val duration: Int = movie.duration().coerceAtLeast(0)

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            if (running) {
                if (startedAt == 0L) startedAt = SystemClock.uptimeMillis()
                val t = if (duration > 0) {
                    ((SystemClock.uptimeMillis() - startedAt) % duration).toInt()
                } else 0
                runCatching { movie.setTime(t) }
            } else {
                runCatching { movie.setTime(0) }
            }

            val sx = b.width().toFloat() / movie.width()
            val sy = b.height().toFloat() / movie.height()
            val save = canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(sx, sy)
            runCatching { movie.draw(canvas, 0f, 0f) }
            canvas.restoreToCount(save)

            // 只有真的在播、且不止一帧时才继续要下一帧
            if (running && duration > 0) invalidateSelf()
        }

        fun start() {
            running = true
            startedAt = SystemClock.uptimeMillis()
            invalidateSelf()
        }

        fun stop() {
            running = false
            invalidateSelf()
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun getIntrinsicWidth(): Int = movie.width()

        override fun getIntrinsicHeight(): Int = movie.height()
    }
}
