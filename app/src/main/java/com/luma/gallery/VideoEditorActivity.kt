package com.luma.gallery

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem as M3MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.effect.Crop
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.luma.gallery.data.MediaExport
import com.luma.gallery.model.MediaItem
import com.luma.gallery.model.formatDuration
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.Sheets
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 视频编辑：裁剪时长 + 裁切尺寸 + 旋转。
 *
 * 预览区用 [RotatedVideoBox]：旋转时整个画布跟着换宽高，
 * 视频本身只做贴图旋转，不会被拉伸成别的比例。
 * 导出走官方 Media3 Transformer（解码 → GL 变换 → 重新编码）：
 * 旋转用 ScaleAndRotateTransformation（它会把输出宽高互换），
 * 裁切用 Crop（NDC 坐标），最后用 Presentation 定死输出像素。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VideoEditorActivity : GalleryActivity() {

    companion object {
        private const val EXTRA_ID = "id"
        private const val MIN_TRIM_MS = 300L
        private const val MIN_CROP_FRACTION = 0.12f

        fun intent(ctx: Context, item: MediaItem): Intent =
            Intent(ctx, VideoEditorActivity::class.java).putExtra(EXTRA_ID, item.id)
    }

    private lateinit var item: MediaItem
    private lateinit var box: RotatedVideoBox
    private lateinit var video: com.luma.gallery.ui.TextureVideoView
    private lateinit var guide: CropGuideView
    private lateinit var trim: TrimBarView
    private lateinit var startText: TextView
    private lateinit var endText: TextView
    private lateinit var lengthText: TextView
    private lateinit var rotateText: TextView
    private lateinit var cropHint: TextView
    private lateinit var saveBtn: TextView
    private lateinit var progressBox: LinearLayout
    private lateinit var progressLabel: TextView
    private lateinit var playBig: View
    private lateinit var previewStill: ImageView

    private var durationMs = 0L
    private var srcW = 0
    private var srcH = 0
    /** 容器里记录的旋转角（很多竖屏视频是把画面横着存 + 这个角度） */
    private var metaRotation = 0
    private var rotation = 0                 // 用户累计旋转（90 的倍数）
    private var cropAspect = 0f              // 0 = 原尺寸，>0 = 固定比例，<0 = 自由
    private var exporting = false
    private var previewErrorShown = false
    /** 这次编辑的成果已经写进相册了——退出时不能再问「是不是要放弃」 */
    private var exported = false
    private var transformer: Transformer? = null
    private var pendingExportFile: File? = null

    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val media = repo.item(intent.getLongExtra(EXTRA_ID, 0L))
        if (media == null || !media.isVideo) {
            toast("找不到这个视频")
            finish()
            return
        }
        item = media
        readMetadata()
        buildUi()
        setupPlayback()
        updateTrimTexts()
        handler.post(ticker)
    }

    private fun readMetadata() {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(this, item.uri)
            durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: item.duration
            srcW = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: item.width
            srcH = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: item.height
            // 有些视频的旋转写在容器里，取出来的宽高已经是「转正」的，
            // 用元数据里的旋转角把它还原成解码后的原始宽高，避免再转一次。
            metaRotation = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0).let { ((it % 360) + 360) % 360 }
        } catch (t: Throwable) {
            durationMs = item.duration
            srcW = item.width
            srcH = item.height
        } finally {
            runCatching { r.release() }
        }
        if (durationMs <= 0) durationMs = 1000
        if (srcW <= 0 || srcH <= 0) {
            srcW = 1280
            srcH = 720
        }
    }

    // ---------------------------------------------------------------- 界面

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Palette.BG)
        setContentView(root)

        val top = FrameLayout(this)
        root.addView(top, LinearLayout.LayoutParams(-1, -2))
        val close = iconView(R.drawable.ic_close, 20f, Palette.TEXT)
        close.background = rippleBg(Color.TRANSPARENT, dpf(20f), Palette.PRESS)
        close.setPadding(dpf(9f), dpf(9f), dpf(9f), dpf(9f))
        val closeLp = FrameLayout.LayoutParams(dpf(38f), dpf(38f), Gravity.START or Gravity.CENTER_VERTICAL)
        closeLp.setMargins(dpf(10f), dpf(6f), 0, dpf(6f))
        top.addView(close, closeLp)
        close.setOnClickListener { confirmExit() }

        val title = textView("视频编辑", 15.5f, Palette.TEXT, true)
        title.gravity = Gravity.CENTER
        top.addView(title, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).also {
            it.topMargin = dpf(14f)
            it.bottomMargin = dpf(14f)
        })

        saveBtn = textView("导出", 13.5f, Color.WHITE, true)
        saveBtn.gravity = Gravity.CENTER
        saveBtn.background = rippleBg(Palette.ACCENT, dpf(999f))
        saveBtn.setPadding(dpf(16f), 0, dpf(16f), 0)
        val saveLp = FrameLayout.LayoutParams(-2, dpf(34f), Gravity.END or Gravity.CENTER_VERTICAL)
        saveLp.setMargins(0, dpf(6f), dpf(12f), dpf(6f))
        top.addView(saveBtn, saveLp)
        saveBtn.setOnClickListener { startExport() }

        // 预览区
        val previewWrap = FrameLayout(this)
        previewWrap.setBackgroundColor(0xFF000000.toInt())
        root.addView(previewWrap, LinearLayout.LayoutParams(-1, 0, 1f))

        box = RotatedVideoBox(this)
        // 兜底静帧：播放器彻底打不开时至少能看到画面
        previewStill = ImageView(this)
        previewStill.scaleType = ImageView.ScaleType.FIT_CENTER
        previewStill.visibility = View.GONE
        box.addView(previewStill, FrameLayout.LayoutParams(-2, -2))
        box.addView(
            // 必须是 TextureView 系（普通 View），否则旋转只作用于画布、不作用于画面
            com.luma.gallery.ui.TextureVideoView(this).also { video = it },
            FrameLayout.LayoutParams(-2, -2)
        )
        video.setBackgroundColor(Color.TRANSPARENT)
        // 设置里的「视频默认静音」对编辑页的预览同样生效：
        // 以前这里没读，一进编辑页预览就有声音，和看图页静悄悄的状态不一致
        video.muted = com.luma.gallery.data.Settings.videoMuted(this)
        video.setOnClickListener { togglePlay() }
        previewWrap.addView(
            box,
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)
        )
        // 首帧就按「转正后」的宽高摆好。以前这里什么都不设，box 的源尺寸是 0，
        // 只能先铺满整个预览区，等 onPrepared 才纠正——竖屏视频就会先闪一下横屏。
        box.setSource(uprightW(), uprightH())

        guide = CropGuideView(this)
        // 自由裁切模式下自己处理拖动，其它时候点一下就是播放/暂停
        guide.setOnClickListener { togglePlay() }
        previewWrap.addView(guide, FrameLayout.LayoutParams(-1, -1))

        playBig = iconView(R.drawable.ic_play, 26f, 0xE6FFFFFF.toInt()).also { v ->
            v.background = roundedDrawable(0x66000000, dpf(99f), dpf(1.2f), 0x66FFFFFF)
            v.setPadding(dpf(14f), dpf(14f), dpf(14f), dpf(14f))
            v.setOnClickListener {
                v.visibility = View.GONE
                video.seekTo(trim.startMs.toInt())
                video.start()
            }
            previewWrap.addView(v, FrameLayout.LayoutParams(dpf(58f), dpf(58f), Gravity.CENTER))
        }

        video.setOnPreparedListener { mp ->
            mp.isLooping = false
            // 播放器报的是解码后的真实宽高，比元数据可靠，用它校正一次
            val vw = mp.videoWidth
            val vh = mp.videoHeight
            if (vw > 0 && vh > 0) {
                /*
                 * 竖屏视频被摆成横屏，根因就在这里。
                 *
                 * 容器里的 rotation=90 表示「解码出来的 1920×1080 要转 90° 才是正的」。
                 * 但不少播放器（包括 MediaPlayer 自己）**已经把 rotation 应用过了**，
                 * 报出来的 videoWidth/Height 就是转正后的 1080×1920。
                 * 这时 srcW/srcH 被改成 1080×1920，而 metaRotation 还留着 90，
                 * uprightW() 于是再按 90° 交换一次 → 又变回 1920×1080。
                 *
                 * 判据：旋转不是 180 的整数倍，且播放器报的宽高比 ≈「转正后」的宽高比
                 * （也就是源宽高的倒数比），说明这一层已经转过了，把 metaRotation 归零。
                 */
                val rotated = metaRotation % 180 != 0
                val alreadyUpright = rotated && srcW > 0 && srcH > 0 &&
                    abs(vw.toFloat() / vh - srcH.toFloat() / srcW) < 0.02f
                if (alreadyUpright) {
                    metaRotation = 0
                    val changedRatio = abs(vw.toFloat() / vh - srcW.toFloat() / srcH) > 0.02f
                    srcW = vw
                    srcH = vh
                    refreshRotation()
                    if (changedRatio) resetCropToAspect()
                } else if (vw != srcW || vh != srcH) {
                    val changedRatio = abs(vw.toFloat() / vh - srcW.toFloat() / srcH) > 0.02f
                    srcW = vw
                    srcH = vh
                    refreshRotation()
                    if (changedRatio) resetCropToAspect()
                }
            }
            box.setSource(uprightW(), uprightH())
            video.seekTo(trim.startMs.toInt())
        }

        video.setOnErrorListener { _, _, _ ->
            // 编码不被支持时预览可能真的是黑的；但也常见「这条数据源读不到」——
            // 先换一种取法（content:// ↔ 绝对路径）重试一次，别一上来就告诉用户预览不了。
            retryPreviewOrExplain()
            true
        }

        // 进度框
        progressBox = LinearLayout(this)
        progressBox.orientation = LinearLayout.VERTICAL
        progressBox.gravity = Gravity.CENTER
        progressBox.background = roundedDrawable(Palette.SURFACE, dpf(14f))
        progressBox.visibility = View.GONE
        progressLabel = textView("正在导出 0%", 13f, Palette.TEXT, true)
        progressLabel.gravity = Gravity.CENTER
        progressBox.addView(progressLabel, LinearLayout.LayoutParams(-1, -2))
        val tip = textView("视频越长、分辨率越高，需要的时间越久", 11.5f, Palette.TEXT_DIM)
        tip.gravity = Gravity.CENTER
        progressBox.addView(tip, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dpf(6f) })
        previewWrap.addView(
            progressBox,
            FrameLayout.LayoutParams(dpf(220f), -2, Gravity.CENTER).also { it.topMargin = dpf(40f) }
        )

        // 时间裁剪
        val trimWrap = LinearLayout(this)
        trimWrap.orientation = LinearLayout.VERTICAL
        trimWrap.setPadding(dpf(16f), dpf(8f), dpf(16f), 0)
        root.addView(trimWrap, LinearLayout.LayoutParams(-1, -2))

        val trimHead = LinearLayout(this)
        trimHead.orientation = LinearLayout.HORIZONTAL
        trimHead.gravity = Gravity.CENTER_VERTICAL
        trimHead.addView(textView("裁剪时长", 12.5f, Palette.TEXT_DIM, true), LinearLayout.LayoutParams(0, -2, 1f))
        lengthText = textView("", 12.5f, Palette.ACCENT, true)
        trimHead.addView(lengthText, LinearLayout.LayoutParams(-2, -2))
        trimWrap.addView(trimHead, LinearLayout.LayoutParams(-1, -2))

        trim = TrimBarView(this)
        trimWrap.addView(trim, LinearLayout.LayoutParams(-1, dpf(52f)).also { it.topMargin = dpf(4f) })
        trim.durationMs = durationMs
        trim.setRange(0L, durationMs)
        trim.onRangeChanged = { s, e, fromStart ->
            updateTrimTexts(s, e)
            // 拖哪个把手就预览哪一帧
            runCatching {
                video.seekTo((if (fromStart) s else e).toInt().coerceAtLeast(0))
                trim.progressMs = if (fromStart) s else e
            }
        }
        // 直接拖播放头可以快速定位
        trim.onSeek = { ms ->
            runCatching {
                video.seekTo(ms.toInt())
                if (video.isPlaying) video.pause()
                playBig.visibility = View.VISIBLE
            }
        }

        val times = LinearLayout(this)
        times.orientation = LinearLayout.HORIZONTAL
        times.gravity = Gravity.CENTER_VERTICAL
        startText = textView("0:00", 11.5f, Palette.TEXT_FAINT)
        endText = textView("0:00", 11.5f, Palette.TEXT_FAINT)
        endText.gravity = Gravity.END
        times.addView(startText, LinearLayout.LayoutParams(0, -2, 1f))
        times.addView(endText, LinearLayout.LayoutParams(0, -2, 1f))
        trimWrap.addView(times, LinearLayout.LayoutParams(-1, -2))

        // 旋转
        val rotWrap = LinearLayout(this)
        rotWrap.orientation = LinearLayout.VERTICAL
        rotWrap.setPadding(dpf(16f), dpf(10f), dpf(16f), 0)
        root.addView(rotWrap, LinearLayout.LayoutParams(-1, -2))
        val rotHead = LinearLayout(this)
        rotHead.orientation = LinearLayout.HORIZONTAL
        rotHead.gravity = Gravity.CENTER_VERTICAL
        rotHead.addView(textView("旋转", 12.5f, Palette.TEXT_DIM, true), LinearLayout.LayoutParams(0, -2, 1f))
        rotateText = textView("0°", 12.5f, Palette.ACCENT, true)
        rotHead.addView(rotateText, LinearLayout.LayoutParams(-2, -2))
        rotWrap.addView(rotHead, LinearLayout.LayoutParams(-1, -2))

        val rotRow = LinearLayout(this)
        rotRow.orientation = LinearLayout.HORIZONTAL
        rotRow.setPadding(0, dpf(6f), 0, 0)
        rotRow.addView(
            actionChip("左转 90°") { rotateBy(-90) },
            LinearLayout.LayoutParams(0, dpf(34f), 1f).also { it.rightMargin = dpf(8f) }
        )
        rotRow.addView(
            actionChip("右转 90°") { rotateBy(90) },
            LinearLayout.LayoutParams(0, dpf(34f), 1f).also { it.rightMargin = dpf(8f) }
        )
        rotRow.addView(
            actionChip("重置") {
                rotation = 0
                refreshRotation()
                resetCropToAspect()
            },
            LinearLayout.LayoutParams(0, dpf(34f), 1f)
        )
        rotWrap.addView(rotRow, LinearLayout.LayoutParams(-1, -2))

        // 裁切尺寸
        val cropWrap = LinearLayout(this)
        cropWrap.orientation = LinearLayout.VERTICAL
        cropWrap.setPadding(dpf(16f), dpf(10f), dpf(16f), dpf(12f))
        root.addView(cropWrap, LinearLayout.LayoutParams(-1, -2))
        val cropHead = LinearLayout(this)
        cropHead.orientation = LinearLayout.HORIZONTAL
        cropHead.gravity = Gravity.CENTER_VERTICAL
        cropHead.addView(textView("裁切尺寸", 12.5f, Palette.TEXT_DIM, true), LinearLayout.LayoutParams(0, -2, 1f))
        cropHint = textView("", 11f, Palette.TEXT_FAINT)
        cropHead.addView(cropHint, LinearLayout.LayoutParams(-2, -2))
        cropWrap.addView(cropHead, LinearLayout.LayoutParams(-1, -2))

        val cropScroll = HorizontalScrollView(this)
        cropScroll.isHorizontalScrollBarEnabled = false
        cropRow = LinearLayout(this)
        cropRow.orientation = LinearLayout.HORIZONTAL
        cropScroll.addView(cropRow, LinearLayout.LayoutParams(-2, -2))
        cropWrap.addView(cropScroll, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dpf(6f) })

        val aspects = listOf(
            0f to "原尺寸",
            -1f to "自由",
            1f to "1:1",
            4f / 3f to "4:3",
            16f / 9f to "16:9",
            9f / 16f to "9:16",
            3f / 4f to "3:4"
        )
        cropChips.clear()
        for ((value, label) in aspects) {
            val chip = actionChip(label) { selectCrop(value) }
            chip.tag = value
            cropRow.addView(
                chip,
                LinearLayout.LayoutParams(dpf(66f), dpf(34f)).also { it.rightMargin = dpf(6f) }
            )
            cropChips.add(chip)
        }

        installInsets(root) { t, b ->
            root.setPadding(0, t, 0, b)
        }
        guide.onRectChanged = { invalidateCropHint() }
        refreshRotation()
        resetCropToAspect()
        paintCropChips()
    }

    private val cropChips = ArrayList<TextView>()
    private lateinit var cropRow: LinearLayout

    private fun actionChip(label: String, onTap: () -> Unit): TextView {
        val tv = textView(label, 12.5f, Palette.TEXT, true)
        tv.gravity = Gravity.CENTER
        tv.setPadding(dpf(4f), 0, dpf(4f), 0)
        tv.background = rippleBg(Palette.PILL, dpf(999f))
        tv.setOnClickListener { onTap() }
        return tv
    }

    private fun paintCropChips() {
        for (chip in cropChips) {
            val value = chip.tag as? Float ?: 0f
            val on = abs(value - cropAspect) < 0.001f
            chip.setTextColor(if (on) Color.WHITE else Palette.TEXT)
            chip.background = if (on) rippleBg(Palette.ACCENT, dpf(999f))
            else rippleBg(Palette.PILL, dpf(999f))
        }
    }

    private fun selectCrop(value: Float) {
        cropAspect = value
        resetCropToAspect()
        paintCropChips()
    }

    /** 按当前旋转后的画面重算裁切框：固定比例居中取最大，自由模式保留原框 */
    private fun resetCropToAspect() {
        val w = displayW().toFloat()
        val h = displayH().toFloat()
        if (w <= 0f || h <= 0f) return
        if (cropAspect > 0f) {
            val cur = w / h
            var fw = 1f
            var fh = 1f
            if (cur > cropAspect) fw = cropAspect / cur else fh = cur / cropAspect
            guide.freeMode = false
            guide.setCrop((1f - fw) / 2f, (1f - fh) / 2f, (1f + fw) / 2f, (1f + fh) / 2f)
        } else if (cropAspect < 0f) {
            guide.freeMode = true
            guide.setCrop(0f, 0f, 1f, 1f)
        } else {
            guide.freeMode = false
            guide.setCrop(0f, 0f, 1f, 1f)
        }
        invalidateCropHint()
    }

    private fun invalidateCropHint() {
        cropHint.text = if (guide.freeMode) "拖动四个角自由裁切" else ""
    }

    /** 容器旋转 + 用户旋转后的总角度：裁切框、导出尺寸都按它算 */
    private fun totalRotation(): Int = ((metaRotation + rotation) % 360 + 360) % 360

    /**
     * 播放器实际吐出来的画面（已经按容器里的旋转角转正）的宽高。
     * 解码这一层自己就应用了 metaRotation，所以预览只需要再叠玩家旋转的角度，
     * 不能再把 metaRotation 算进画布旋转里，否则同一个角转两次，
     * 竖视频会被塞进一个横框里拉扁。
     */
    private fun uprightW(): Int = if (metaRotation % 180 == 0) srcW else srcH
    private fun uprightH(): Int = if (metaRotation % 180 == 0) srcH else srcW

    /** 用户在屏幕上看到的画面尺寸：把玩家旋转叠在「已转正」的画面上（等价于总共转 meta+user） */
    private fun displayW(): Int = if (rotation % 180 == 0) uprightW() else uprightH()
    private fun displayH(): Int = if (rotation % 180 == 0) uprightH() else uprightW()

    /**
     * 预览的数据源有两种给法：`content://` 和绝对路径。
     *
     * `.nomedia` 期间从磁盘补回来的条目只有 file://，走 ContentResolver 会在部分机型上
     * 直接抛 FileNotFoundException；反过来，某些 ROM 的 Scoped Storage 又只认 content://。
     * 所以第一次按 URI 打开，失败就换成路径再试一次；两次都失败才提示「预览不了」。
     */
    private var previewAttempt = 0

    private fun setupPlayback() {
        playPreview(useFile = item.uri.scheme == "file")
    }

    private fun playPreview(useFile: Boolean) {
        val absPath = item.path.ifBlank { item.uri.path.orEmpty() }
        try {
            if (useFile && absPath.isNotBlank()) video.setVideoPath(absPath)
            else video.setVideoURI(item.uri)
        } catch (t: Throwable) {
            retryPreviewOrExplain()
        }
    }

    private fun retryPreviewOrExplain() {
        if (previewAttempt == 0) {
            previewAttempt = 1
            // 换另一种取法再试
            playPreview(useFile = item.uri.scheme != "file")
            return
        }
        if (previewErrorShown) return
        previewErrorShown = true
        toast("这个视频预览不了，但仍然可以尝试导出")
        // 至少把首帧铺上，别让预览区是一片纯黑
        val bmp = runCatching { ThumbLoader.frameFor(item, 720) }.getOrNull()
        if (bmp != null) {
            playBig.visibility = View.VISIBLE
            previewStill.setImageBitmap(bmp)
            previewStill.visibility = View.VISIBLE
        }
    }

    private fun togglePlay() {
        if (video.isPlaying) {
            video.pause()
        } else {
            if (video.currentPosition < trim.startMs || video.currentPosition >= trim.endMs) {
                video.seekTo(trim.startMs.toInt())
            }
            video.start()
            playBig.visibility = View.GONE
        }
    }

    /** 80ms 一次：把播放位置画到裁剪条上，并在裁剪区间内循环 */
    private val ticker = object : Runnable {
        override fun run() {
            if (::video.isInitialized && ::trim.isInitialized) {
                val pos = runCatching { video.currentPosition.toLong() }.getOrDefault(0L)
                if (video.isPlaying) {
                    if (pos >= trim.endMs) {
                        runCatching { video.seekTo(trim.startMs.toInt()) }
                        trim.progressMs = trim.startMs
                    } else {
                        trim.progressMs = pos
                    }
                } else {
                    trim.progressMs = pos.coerceIn(trim.startMs, trim.endMs)
                }
            }
            handler.postDelayed(this, 80)
        }
    }

    private fun updateTrimTexts(s: Long = trim.startMs, e: Long = trim.endMs) {
        startText.text = formatDuration(s).ifBlank { "0:00" }
        endText.text = formatDuration(e).ifBlank { "0:00" }
        lengthText.text = "长度 " + formatDuration((e - s).coerceAtLeast(0)).ifBlank { "0:00" }
    }

    private fun rotateBy(delta: Int) {
        rotation = ((rotation + delta) % 360 + 360) % 360
        refreshRotation()
        resetCropToAspect()
    }

    private fun refreshRotation() {
        rotateText.text = "$rotation°"
        // 画布只负责「玩家旋转」这一份；metaRotation 已经体现在播放器输出的宽高里了
        box.setSource(uprightW(), uprightH())
        box.degrees = rotation
        guide.videoW = displayW()
        guide.videoH = displayH()
        guide.invalidate()
    }

    // ---------------------------------------------------------------- 导出

    private fun cropFractions(): FloatArray = guide.cropFractions()

    private fun hasChanges(): Boolean {
        // 已经导出过了：这次编辑已经「落地」，退出去不该再拦一道
        if (exported) return false
        val trimmed = trim.startMs > 50L || trim.endMs < durationMs - 50L
        val c = cropFractions()
        val cropped = c[0] > 0.002f || c[1] > 0.002f || c[2] < 0.998f || c[3] < 0.998f
        return trimmed || rotation != 0 || cropped
    }

    private fun confirmExit() {
        if (exporting) {
            toast("正在导出，请稍候")
            return
        }
        if (!hasChanges()) {
            finish()
            return
        }
        Sheets.showConfirm(this, "放弃这次编辑？", "还没有导出，改动会丢掉。", "放弃", danger = true) {
            finish()
        }
    }

    private fun startExport() {
        if (exporting) return
        if (!hasChanges()) {
            toast("先调整一下时间、尺寸或旋转再导出")
            return
        }
        exporting = true
        saveBtn.isEnabled = false
        saveBtn.alpha = 0.5f
        progressBox.visibility = View.VISIBLE
        updateProgressText(0)
        video.pause()
        playBig.visibility = View.VISIBLE

        val startMs = trim.startMs
        val endMs = max(trim.endMs, startMs + MIN_TRIM_MS)

        // 旋转后的显示宽高 + 裁切框（都是相对比例）
        val rotW = displayW()
        val rotH = displayH()
        val r = cropFractions()
        val outW = even((rotW * (r[2] - r[0])).roundToInt().coerceAtLeast(2))
        val outH = even((rotH * (r[3] - r[1])).roundToInt().coerceAtLeast(2))

        val outFile = File(cacheDir, "luma_trim_${System.currentTimeMillis()}.mp4")
        pendingExportFile = outFile

        val videoEffects = ArrayList<Effect>()
        if (rotation % 360 != 0) {
            videoEffects.add(
                ScaleAndRotateTransformation.Builder()
                    // 方向要和预览一致，但 Transformer 的正角度是**逆时针**，
                    // 而 View.rotation（预览用的那个）正角度是**顺时针**。
                    // 直接传 rotation 的话，右转 90° 导出来是左转 90°，所以要取反。
                    .setRotationDegrees(-rotation.toFloat())
                    .build()
            )
        }
        val fullFrame = r[0] < 0.002f && r[1] < 0.002f && r[2] > 0.998f && r[3] > 0.998f
        if (!fullFrame) {
            // Crop 用的是 NDC 坐标：-1..1，left/bottom 默认 -1，right/top 默认 1
            val left = -1f + 2f * r[0]
            val right = -1f + 2f * r[2]
            val top = 1f - 2f * r[1]
            val bottom = 1f - 2f * r[3]
            videoEffects.add(Crop(left, right, bottom, top))
        }
        videoEffects.add(
            Presentation.createForWidthAndHeight(outW, outH, Presentation.LAYOUT_SCALE_TO_FIT)
        )

        val m3 = M3MediaItem.fromUri(item.uri).buildUpon()
            .setClippingConfiguration(
                M3MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
            )
            .build()

        val edited = EditedMediaItem.Builder(m3)
            .setEffects(Effects(emptyList<AudioProcessor>(), videoEffects))
            .build()

        val t = Transformer.Builder(this)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (isFinishing || isDestroyed) return
                    finishExport(outFile)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    if (isFinishing || isDestroyed) return
                    failExport(exportException.message ?: "导出失败")
                }
            })
            .build()
        transformer = t
        try {
            t.start(edited, outFile.absolutePath)
        } catch (e: Throwable) {
            failExport(e.message ?: "无法启动导出")
            return
        }
        handler.post(pollProgress)
    }

    private val pollProgress = object : Runnable {
        override fun run() {
            val t = transformer ?: return
            val holder = ProgressHolder()
            val state = t.getProgress(holder)
            if (state == Transformer.PROGRESS_STATE_AVAILABLE) updateProgressText(holder.progress)
            if (exporting) handler.postDelayed(this, 300)
        }
    }

    private fun updateProgressText(p: Int) {
        progressLabel.text = "正在导出 ${p.coerceIn(0, 100)}%"
    }

    private fun finishExport(file: File) {
        exporting = false
        transformer = null
        handler.removeCallbacks(pollProgress)
        progressLabel.text = "正在保存到相册…"
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                MediaExport.publishVideo(this@VideoEditorActivity, item, file)
            }
            progressBox.visibility = View.GONE
            saveBtn.isEnabled = true
            saveBtn.alpha = 1f
            if (uri == null) {
                val reason = MediaExport.lastError ?: "系统拒绝了写入请求"
                Sheets.showConfirm(
                    this@VideoEditorActivity,
                    "导出成功，但没能写进相册",
                    "转码已经完成，写入媒体库这一步被系统挡下了：\n$reason\n\n可以重试一次，或先把视频存到应用目录。",
                    "重试写入"
                ) { retryPublish(file) }
                return@launch
            }
            exported = true
            /*
             * 刷新媒体库改成「发出去就不管」，不再在这里 await。
             *
             * 以前是 `withContext(IO) { repo.refresh() }` 之后才 finish()：全量扫描
             * 要几秒，这期间界面已经退回编辑页了；万一扫描中间抛一次异常，
             * finish() 根本执行不到，用户就卡在编辑页上，退出还要被问「还没导出」。
             */
            repo.refreshSoon()
            setResult(RESULT_OK)
            toast("已导出并保存到相册")
            finish()
        }
    }

    /** 写入媒体库失败时，用转码好的成品再试一次（成品还在缓存里，不用重新转码） */
    private fun retryPublish(file: File) {
        if (!file.exists()) {
            toast("临时文件已被清理，请重新导出")
            return
        }
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                MediaExport.publishVideo(this@VideoEditorActivity, item, file, forceFallbackDir = true)
            }
            if (uri == null) {
                toast("仍然失败：" + (MediaExport.lastError ?: "未知原因"))
                return@launch
            }
            exported = true
            repo.refreshSoon()
            toast("已保存到相册（DCIM/Luma）")
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun failExport(msg: String) {
        exporting = false
        handler.removeCallbacks(pollProgress)
        try {
            transformer?.cancel()
        } catch (_: Throwable) {
        }
        transformer = null
        progressBox.visibility = View.GONE
        saveBtn.isEnabled = true
        saveBtn.alpha = 1f
        Sheets.showMessage(
            this, R.drawable.ic_video, "导出失败",
            "系统编码器没能完成这次转换：\n$msg\n\n可以试试缩短时长，或换一个尺寸再导出。", "好的"
        )
    }

    private fun even(v: Int): Int = if (v % 2 == 0) v else (v - 1).coerceAtLeast(2)

    override fun onPause() {
        super.onPause()
        runCatching { if (::video.isInitialized) video.pause() }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        // 解码器必须显式释放，否则连续编辑几个视频会耗尽硬件解码实例
        runCatching { if (::video.isInitialized) video.release() }
        try {
            transformer?.cancel()
        } catch (_: Throwable) {
        }
    }

    override fun onBackPressed() {
        confirmExit()
    }
}

/**
 * 旋转画布：自己按「旋转后的宽高」测量，
 * 里面的播放器按「旋转前的宽高」测量再整体旋转，
 * 所以画面只会转，不会被压扁或拉长。
 */
class RotatedVideoBox(context: Context) : FrameLayout(context) {

    private var srcW = 0
    private var srcH = 0

    init {
        // 旋转以中心为轴，子 View 转完之后正好铺满容器；
        // 关掉裁剪是为了避免 1px 取整误差把边缘切掉
        clipChildren = false
    }

    var degrees = 0
        set(value) {
            if (field == value) return
            field = value
            applyRotation()
            requestLayout()
            invalidate()
        }

    fun setSource(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (w == srcW && h == srcH) return
        srcW = w
        srcH = h
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec)
        val availH = MeasureSpec.getSize(heightMeasureSpec)
        if (srcW <= 0 || srcH <= 0 || availW <= 0 || availH <= 0) {
            setMeasuredDimension(availW, availH)
            return
        }
        val dw = if (degrees % 180 == 0) srcW else srcH
        val dh = if (degrees % 180 == 0) srcH else srcW
        val scale = min(availW.toFloat() / dw, availH.toFloat() / dh)
        val w = (dw * scale).toInt().coerceAtLeast(1)
        val h = (dh * scale).toInt().coerceAtLeast(1)
        setMeasuredDimension(w, h)

        // 子 View（播放器）按旋转前的宽高测量，旋转后才刚好铺满
        val cw = if (degrees % 180 == 0) w else h
        val ch = if (degrees % 180 == 0) h else w
        for (i in 0 until childCount) {
            getChildAt(i).measure(
                MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY)
            )
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val vw = r - l
        val vh = b - t
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            val cw = c.measuredWidth
            val ch = c.measuredHeight
            val left = (vw - cw) / 2
            val top = (vh - ch) / 2
            c.layout(left, top, left + cw, top + ch)
            c.pivotX = cw / 2f
            c.pivotY = ch / 2f
            c.rotation = degrees.toFloat()
        }
    }

    /** 角度变化时立刻把已布局的子 View 转过去（不等下一次 layout 也能马上看到） */
    private fun applyRotation() {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.width > 0 && c.height > 0) {
                c.pivotX = c.width / 2f
                c.pivotY = c.height / 2f
            }
            c.rotation = degrees.toFloat()
        }
    }
}

/**
 * 预览上的裁切参考框。
 * 固定比例时只做视觉提示（居中那条框），自由模式可以直接拖四个角。
 */
class CropGuideView(context: Context) : View(context) {

    var videoW = 0
    var videoH = 0
    var freeMode = false
        set(value) {
            field = value
            invalidate()
        }

    /** 裁切框，全部是 0..1 的比例（相对旋转后的画面） */
    private val crop = RectF(0f, 0f, 1f, 1f)

    var onRectChanged: (() -> Unit)? = null

    private val dim = Paint().apply { color = 0x99000000.toInt() }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
        color = 0xCCFFFFFF.toInt()
    }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private var handle = 0          // 0=无 1=左上 2=右上 3=左下 4=右下 5=整体
    private var lastX = 0f
    private var lastY = 0f

    fun setCrop(l: Float, t: Float, r: Float, b: Float) {
        crop.set(l, t, r, b)
        invalidate()
    }

    fun cropFractions(): FloatArray = floatArrayOf(crop.left, crop.top, crop.right, crop.bottom)

    /** 视频在控件里实际占的矩形 */
    private fun displayRect(): RectF {
        if (videoW <= 0 || videoH <= 0 || width == 0 || height == 0) return RectF()
        val scale = min(width.toFloat() / videoW, height.toFloat() / videoH)
        val w = videoW * scale
        val h = videoH * scale
        val left = (width - w) / 2f
        val top = (height - h) / 2f
        return RectF(left, top, left + w, top + h)
    }

    private fun cropRectInView(): RectF {
        val d = displayRect()
        if (d.width() <= 0f) return RectF()
        return RectF(
            d.left + crop.left * d.width(),
            d.top + crop.top * d.height(),
            d.left + crop.right * d.width(),
            d.top + crop.bottom * d.height()
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = displayRect()
        if (d.width() <= 0f) return
        val rect = cropRectInView()

        val path = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            addRect(rect, Path.Direction.CW)
        }
        canvas.drawPath(path, dim)
        canvas.drawRect(rect, frame)

        // 三分线
        val gridPaint = Paint(frame).apply {
            color = 0x44FFFFFF
            strokeWidth = resources.displayMetrics.density
        }
        for (i in 1..2) {
            val x = rect.left + rect.width() / 3f * i
            val y = rect.top + rect.height() / 3f * i
            canvas.drawLine(x, rect.top, x, rect.bottom, gridPaint)
            canvas.drawLine(rect.left, y, rect.right, y, gridPaint)
        }

        if (freeMode) {
            val r = 7f * resources.displayMetrics.density
            for ((x, y) in listOf(
                rect.left to rect.top, rect.right to rect.top,
                rect.left to rect.bottom, rect.right to rect.bottom
            )) {
                canvas.drawCircle(x, y, r, knob)
            }
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!freeMode) return false
        val d = displayRect()
        if (d.width() <= 0f) return false
        val rect = cropRectInView()
        val tol = 30f * resources.displayMetrics.density
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = ev.x
                lastY = ev.y
                handle = when {
                    abs(ev.x - rect.left) < tol && abs(ev.y - rect.top) < tol -> 1
                    abs(ev.x - rect.right) < tol && abs(ev.y - rect.top) < tol -> 2
                    abs(ev.x - rect.left) < tol && abs(ev.y - rect.bottom) < tol -> 3
                    abs(ev.x - rect.right) < tol && abs(ev.y - rect.bottom) < tol -> 4
                    rect.contains(ev.x, ev.y) -> 5
                    else -> 0
                }
                return handle != 0
            }

            MotionEvent.ACTION_MOVE -> {
                if (handle == 0) return false
                if (handle == 5) {
                    val dx = (ev.x - lastX) / d.width()
                    val dy = (ev.y - lastY) / d.height()
                    val w = crop.width()
                    val h = crop.height()
                    val nl = (crop.left + dx).coerceIn(0f, 1f - w)
                    val nt = (crop.top + dy).coerceIn(0f, 1f - h)
                    crop.set(nl, nt, nl + w, nt + h)
                } else {
                    val nx = ((ev.x - d.left) / d.width()).coerceIn(0f, 1f)
                    val ny = ((ev.y - d.top) / d.height()).coerceIn(0f, 1f)
                    when (handle) {
                        1 -> {
                            crop.left = nx.coerceAtMost(crop.right - MIN)
                            crop.top = ny.coerceAtMost(crop.bottom - MIN)
                        }
                        2 -> {
                            crop.right = nx.coerceAtLeast(crop.left + MIN)
                            crop.top = ny.coerceAtMost(crop.bottom - MIN)
                        }
                        3 -> {
                            crop.left = nx.coerceAtMost(crop.right - MIN)
                            crop.bottom = ny.coerceAtLeast(crop.top + MIN)
                        }
                        4 -> {
                            crop.right = nx.coerceAtLeast(crop.left + MIN)
                            crop.bottom = ny.coerceAtLeast(crop.top + MIN)
                        }
                    }
                }
                lastX = ev.x
                lastY = ev.y
                invalidate()
                onRectChanged?.invoke()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handle = 0
                return true
            }
        }
        return false
    }

    private companion object {
        const val MIN = 0.12f
    }
}

/** 双滑块的时间裁剪条，带一条跟着播放位置走的播放头 */
class TrimBarView(context: Context) : View(context) {

    var durationMs = 0L
        set(value) {
            field = value
            invalidate()
        }

    var startMs = 0L
        private set
    var endMs = 0L
        private set

    /** 当前播放位置，画成一条竖线 */
    var progressMs = 0L
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** 拖动两个把手时回调：fromStart 表示拖的是起点 */
    var onRangeChanged: ((Long, Long, Boolean) -> Unit)? = null

    /** 拖动播放头 */
    var onSeek: ((Long) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
    private val rangePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF7C5CFF.toInt() }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val playPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }

    private var dragging = 0     // 1 = 起点，2 = 终点，3 = 播放头

    fun setRange(s: Long, e: Long) {
        startMs = s.coerceIn(0, max(0, durationMs))
        endMs = e.coerceIn(startMs, max(startMs, durationMs))
        invalidate()
    }

    private fun dp(v: Float): Float = v * density

    private fun usableWidth(): Float = width - dp(22f) * 2

    private fun xOf(ms: Long): Float {
        if (durationMs <= 0) return dp(22f)
        return dp(22f) + usableWidth() * (ms.toFloat() / durationMs.toFloat())
    }

    private fun msOf(x: Float): Long {
        if (usableWidth() <= 0) return 0L
        val f = ((x - dp(22f)) / usableWidth()).coerceIn(0f, 1f)
        return (f * durationMs).toLong()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cy = height / 2f
        val r = dp(9f)
        canvas.drawRoundRect(RectF(dp(22f), cy - r, width - dp(22f), cy + r), r, r, trackPaint)

        val sx = xOf(startMs)
        val ex = xOf(endMs)
        canvas.drawRoundRect(RectF(sx, cy - r, ex, cy + r), r, r, rangePaint)

        // 播放头：一条竖线 + 顶部小圆点
        val px = xOf(progressMs.coerceIn(startMs, endMs.coerceAtLeast(startMs)))
        if (ex > sx) {
            canvas.drawRoundRect(
                RectF(px - dp(1.2f), cy - dp(16f), px + dp(1.2f), cy + dp(16f)),
                dp(1.2f), dp(1.2f), playPaint
            )
            canvas.drawCircle(px, cy - dp(16f), dp(3f), playPaint)
        }

        // 两个把手
        val hw = dp(6f)
        val hh = dp(22f)
        canvas.drawRoundRect(RectF(sx - hw, cy - hh, sx + hw, cy + hh), hw, hw, handlePaint)
        canvas.drawRoundRect(RectF(ex - hw, cy - hh, ex + hw, cy + hh), hw, hw, handlePaint)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val sx = xOf(startMs)
                val ex = xOf(endMs)
                val px = xOf(progressMs)
                val dStart = abs(ev.x - sx)
                val dEnd = abs(ev.x - ex)
                val dPlay = abs(ev.x - px)
                dragging = when {
                    dStart <= dp(18f) && dStart <= dEnd -> 1
                    dEnd <= dp(18f) -> 2
                    dPlay <= dp(14f) -> 3
                    else -> if (dStart <= dEnd) 1 else 2
                }
                if (dragging == 3) {
                    progressMs = msOf(ev.x).coerceIn(startMs, endMs)
                    onSeek?.invoke(progressMs)
                } else {
                    moveTo(ev.x)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging == 3) {
                    progressMs = msOf(ev.x).coerceIn(startMs, endMs)
                    onSeek?.invoke(progressMs)
                } else {
                    moveTo(ev.x)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging == 1 || dragging == 2) {
                    onRangeChanged?.invoke(startMs, endMs, dragging == 1)
                }
                dragging = 0
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun moveTo(x: Float) {
        val ms = msOf(x)
        if (dragging == 1) {
            startMs = ms.coerceIn(0, endMs - 200).coerceAtLeast(0)
        } else if (dragging == 2) {
            endMs = ms.coerceIn(startMs + 200, durationMs)
        }
        invalidate()
        onRangeChanged?.invoke(startMs, endMs, dragging == 1)
    }
}
