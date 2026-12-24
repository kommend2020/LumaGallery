package com.luma.gallery.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout

/**
 * 预览/播放用的播放器：TextureView + MediaPlayer，接口刻意做得和 VideoView 接近。
 *
 * 为什么不用系统 VideoView：
 * 1. 它内部是 SurfaceView，画面由系统合成器单独贴屏，**不参与 View 的变换矩阵**——
 *    视频编辑器的旋转、播放页的双指放大都作用不到画面上；
 * 2. 它的错误处理是「自己弹一句『无法播放此视频』」，外面拿不到错误码，
 *    出了问题完全没法定位；
 * 3. Surface 的生命周期由它自己管，个别机型上会在 Surface 还没就绪时就开始播放，
 *    表现就是「只有声音、没有画面」。
 */
class TextureVideoView(context: Context) : FrameLayout(context) {

    private val texture = TextureView(context)
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    /**
     * Surface 还没就绪时暂存的「绑定数据源」动作。
     *
     * 这是「视频无法预览」的真正原因：页面刚建好、视图还没 attach 时就去
     * `prepareAsync()`，播放器会按「没有画面输出」的路径解码，部分机型直接
     * 抛 MEDIA_ERROR_UNKNOWN / 只出声音不出画面。等 SurfaceTexture 可用再 prepare，
     * 这条错误路径就没了。
     */
    private var pendingBind: ((MediaPlayer) -> Unit)? = null
    /** 还没准备好之前收到的播放/定位请求，先记下来，prepared 之后补做 */
    private var wantPlay = false
    private var pendingSeek = -1
    private var onPreparedListener: ((MediaPlayer) -> Unit)? = null
    private var onErrorListener: ((MediaPlayer, Int, Int) -> Boolean)? = null
    private var onCompletionListener: (() -> Unit)? = null
    private var onVideoSizeListener: ((Int, Int) -> Unit)? = null

    /**
     * true 时整个控件按视频真实比例收缩（播放页用，配合 MATCH_PARENT 的父布局居中）。
     * 视频编辑器里尺寸由外层 [RotatedVideoBox] 决定，保持 false。
     */
    var aspectFit = false
    private var aspectW = 0
    private var aspectH = 0

    /** 播完自动重播（设置里的「视频循环播放」） */
    var loop = false
        set(value) {
            field = value
            runCatching { player?.isLooping = value }
        }

    /** 静音播放（设置里的「视频默认静音」，播放页也能随时切） */
    var muted = false
        set(value) {
            field = value
            runCatching {
                val v = if (value) 0f else 1f
                player?.setVolume(v, v)
            }
        }

    init {
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                if (surface == null) surface = Surface(st)
                // 先有 surface 再播放，否则画面出不来（只剩声音）
                val p = player
                if (p != null) runCatching { p.setSurface(surface) }
                // 之前因为没有 Surface 而缓下来的 prepare，现在补上
                val bind = pendingBind ?: return
                pendingBind = null
                if (p != null) prepare(p, bind)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                // 先把引用摘掉再释放，避免播放器拿着已释放的 Surface 崩掉
                runCatching { player?.setSurface(null) }
                runCatching { surface?.release() }
                surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
    }

    /** 视频真实宽高变化（部分视频 onPrepared 时还拿不到，要等这个回调） */
    fun setAspect(w: Int, h: Int) {
        if (w > 0 && h > 0 && (w != aspectW || h != aspectH)) {
            aspectW = w
            aspectH = h
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (aspectFit && aspectW > 0 && aspectH > 0) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec)
            if (w > 0 && h > 0) {
                val scale = minOf(w.toFloat() / aspectW, h.toFloat() / aspectH)
                val mw = (aspectW * scale).toInt().coerceAtLeast(1)
                val mh = (aspectH * scale).toInt().coerceAtLeast(1)
                super.onMeasure(
                    MeasureSpec.makeMeasureSpec(mw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(mh, MeasureSpec.EXACTLY)
                )
                return
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /**
     * 用绝对文件路径播放。
     * 给 `.nomedia` 隐藏期间从磁盘补回来的条目用：它们只有 file:// 地址，
     * 走 `setDataSource(context, uri)` 在部分机型上会直接抛 FileNotFoundException。
     */
    fun setVideoPath(path: String) {
        startWith { p -> p.setDataSource(path) }
    }

    fun setVideoURI(uri: Uri) {
        startWith { p -> p.setDataSource(context, uri) }
    }

    private fun startWith(bind: (MediaPlayer) -> Unit) {
        prepared = false
        wantPlay = false
        pendingSeek = -1
        releasePlayer()
        pendingBind = null

        val p = MediaPlayer()
        player = p
        p.setOnPreparedListener { mp ->
            prepared = true
            // 循环与静音都由外部给：以前这里写死 false，设置里的「循环播放」等于没接上
            mp.isLooping = loop
            mp.setVolume(if (muted) 0f else 1f, if (muted) 0f else 1f)
            // TextureView 可能是后建的，这里再绑一次最稳
            surface?.let { s -> runCatching { mp.setSurface(s) } }
            runCatching { setAspect(mp.videoWidth, mp.videoHeight) }
            onVideoSizeListener?.invoke(mp.videoWidth, mp.videoHeight)
            // 停在 0 时 seekTo(0) 不会触发解码，预览就是一片黑。
            // 先挪 1ms，外面再 seek 回起点时才有帧可画。
            if (!wantPlay) runCatching { mp.seekTo(1) }
            onPreparedListener?.invoke(mp)
            if (pendingSeek >= 0) {
                runCatching { mp.seekTo(pendingSeek) }
                pendingSeek = -1
            }
            if (wantPlay) runCatching { mp.start() }
        }
        p.setOnErrorListener { mp, what, extra ->
            // 把错误码原样交给上层：上层要拿它去生成诊断报告
            onErrorListener?.invoke(mp, what, extra) ?: false
        }
        p.setOnCompletionListener { onCompletionListener?.invoke() }
        p.setOnVideoSizeChangedListener { _, w, h ->
            setAspect(w, h)
            onVideoSizeListener?.invoke(w, h)
        }
        // 有 Surface 就立刻绑数据源并准备；没有就先记下来，等 SurfaceTexture 可用
        val s = surface
        if (s != null) {
            runCatching { p.setSurface(s) }
            prepare(p, bind)
        } else {
            pendingBind = bind
        }
    }

    /** 真正发起 prepareAsync：此时 Surface 一定已经就绪 */
    private fun prepare(p: MediaPlayer, bind: (MediaPlayer) -> Unit) {
        try {
            bind(p)
            p.prepareAsync()
        } catch (t: Throwable) {
            onErrorListener?.invoke(p, 0, 0)
        }
    }

    fun setOnPreparedListener(l: (MediaPlayer) -> Unit) {
        onPreparedListener = l
    }

    fun setOnErrorListener(l: ((MediaPlayer, Int, Int) -> Boolean)?) {
        onErrorListener = l
    }

    fun setOnCompletionListener(l: (() -> Unit)?) {
        onCompletionListener = l
    }

    fun setOnVideoSizeChangedListener(l: ((Int, Int) -> Unit)?) {
        onVideoSizeListener = l
    }

    val isPlaying: Boolean
        get() = runCatching { player?.isPlaying == true }.getOrDefault(false)

    val currentPosition: Int
        get() = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)

    val duration: Int
        get() = runCatching { player?.duration ?: 0 }.getOrDefault(0)

    fun start() {
        wantPlay = true
        if (prepared) runCatching { player?.start() }
    }

    fun pause() {
        wantPlay = false
        runCatching { player?.pause() }
    }

    fun seekTo(ms: Int) {
        val p = player ?: return
        if (prepared) runCatching { p.seekTo(ms) } else pendingSeek = ms
    }

    /** 页面销毁时调用，释放解码器 */
    fun release() {
        wantPlay = false
        prepared = false
        pendingBind = null
        releasePlayer()
        runCatching { surface?.release() }
        surface = null
    }

    private fun releasePlayer() {
        val p = player ?: return
        player = null
        runCatching { p.setOnPreparedListener(null) }
        runCatching { p.setOnErrorListener(null) }
        runCatching { p.setOnCompletionListener(null) }
        runCatching { p.setOnVideoSizeChangedListener(null) }
        runCatching { p.setSurface(null) }
        runCatching { p.reset() }
        runCatching { p.release() }
    }
}
