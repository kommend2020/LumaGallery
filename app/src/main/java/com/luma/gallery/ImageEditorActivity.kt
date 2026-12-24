package com.luma.gallery

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import com.luma.gallery.data.MediaExport
import com.luma.gallery.data.Settings
import com.luma.gallery.model.MediaItem
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.Sheets
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 图片编辑器：裁剪 / 旋转 / 滤镜 / 涂鸦 / 文字 / 马赛克。
 *
 * 实现方式是「操作栈 + 重放」：所有编辑都记录成一个小的 [EditOp]，
 * 当前画面由原图按顺序重放得到。撤销只丢掉最后一个操作再重放一次，
 * 不需要为每一步都存一张整图，几十 MB 的手机也不容易 OOM。
 */
class ImageEditorActivity : GalleryActivity() {

    companion object {
        private const val EXTRA_ID = "id"
        private const val MAX_EDIT_DIM = 1920

        fun intent(ctx: Context, item: MediaItem): Intent =
            Intent(ctx, ImageEditorActivity::class.java).putExtra(EXTRA_ID, item.id)
    }

    // ---------------------------------------------------------------- 操作栈

    private sealed class EditOp {
        class Rotate(val degrees: Int) : EditOp()
        class Flip(val horizontal: Boolean) : EditOp()
        class Crop(val l: Float, val t: Float, val r: Float, val b: Float) : EditOp()
        class Filter(val matrix: FloatArray) : EditOp()
        class Stroke(
            val points: MutableList<PointF>,
            val width: Float,
            val color: Int,
            val mosaic: Boolean
        ) : EditOp()

        class Text(
            val text: String,
            val x: Float,
            val y: Float,
            val color: Int,
            val size: Float
        ) : EditOp()
    }

    private enum class Tool { NONE, CROP, ROTATE, FILTER, DRAW, TEXT, MOSAIC }

    private lateinit var item: MediaItem
    private lateinit var canvasView: EditCanvasView
    private lateinit var toolRow: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var undoBtn: TextView
    private lateinit var redoBtn: TextView
    private lateinit var saveBtn: TextView

    private var source: Bitmap? = null
    private var flat: Bitmap? = null
    private val ops = ArrayList<EditOp>()
    private val redoOps = ArrayList<EditOp>()
    private var tool = Tool.NONE
    private var dirty = false

    // 滤镜预览（未提交前不写进 flat）
    private var presetIndex = 0
    private var bright = 50
    private var contrast = 50
    private var saturation = 50
    private var filterPreviewDirty = false

    private var brushColor = 0xFFFF4D4F.toInt()
    private var brushWidth = 0.035f
    private var mosaicSize = 0.05f
    private var textSizeFraction = 0.09f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getLongExtra(EXTRA_ID, 0L)
        val media = repo.item(id)
        if (media == null) {
            toast("找不到这个文件")
            finish()
            return
        }
        item = media
        buildUi()
        lifecycleScope.launch {
            val bmp = loadBitmap()
            if (bmp == null) {
                toast("这张图片无法解码")
                finish()
                return@launch
            }
            source = bmp
            flat = bmp.copy(Bitmap.Config.ARGB_8888, true)
            canvasView.bitmap = flat
            canvasView.invalidate()
            updateHistoryButtons()
        }
    }

    // ---------------------------------------------------------------- 解码

    private suspend fun loadBitmap(): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(item.uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            val longest = max(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (longest / sample > MAX_EDIT_DIM) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            var bmp = contentResolver.openInputStream(item.uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return@withContext null
            val orientation = try {
                contentResolver.openInputStream(item.uri)?.use {
                    ExifInterface(it).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            } catch (t: Throwable) {
                ExifInterface.ORIENTATION_NORMAL
            }
            bmp = applyExif(bmp, orientation)
            if (!bmp.isMutable) bmp = bmp.copy(Bitmap.Config.ARGB_8888, true) ?: bmp
            bmp
        } catch (t: Throwable) {
            CrashLogger.record(this@ImageEditorActivity, "load", t)
            null
        }
    }

    private fun applyExif(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f); m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f); m.postScale(-1f, 1f)
            }
        }
        if (m.isIdentity) return src
        return try {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        } catch (t: Throwable) {
            src
        }
    }

    // ---------------------------------------------------------------- 界面

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Palette.BG)
        setContentView(root)

        // 顶栏
        val top = FrameLayout(this)
        root.addView(top, LinearLayout.LayoutParams(-1, -2))
        val close = iconView(R.drawable.ic_close, 20f, Palette.TEXT)
        close.background = rippleBg(Color.TRANSPARENT, dpf(20f), Palette.PRESS)
        close.setPadding(dpf(9f), dpf(9f), dpf(9f), dpf(9f))
        val closeLp = FrameLayout.LayoutParams(dpf(38f), dpf(38f), Gravity.START or Gravity.CENTER_VERTICAL)
        closeLp.setMargins(dpf(10f), dpf(6f), 0, dpf(6f))
        top.addView(close, closeLp)
        close.setOnClickListener { confirmExit() }

        val title = textView("编辑", 15.5f, Palette.TEXT, true)
        title.gravity = Gravity.CENTER
        top.addView(title, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).also {
            it.topMargin = dpf(14f)
            it.bottomMargin = dpf(14f)
        })

        saveBtn = pillButton("保存")
        val saveLp = FrameLayout.LayoutParams(-2, dpf(34f), Gravity.END or Gravity.CENTER_VERTICAL)
        saveLp.setMargins(0, dpf(6f), dpf(12f), dpf(6f))
        top.addView(saveBtn, saveLp)
        saveBtn.setOnClickListener { askSave() }

        // 画布
        canvasView = EditCanvasView(this)
        root.addView(canvasView, LinearLayout.LayoutParams(-1, 0, 1f))
        canvasView.pendingCommit = { text, pos, color, size ->
            pushOp(EditOp.Text(text, pos.x, pos.y, color, size))
        }
        canvasView.onStroke = { points, isMosaic ->
            if (points.size >= 1) {
                val w = if (isMosaic) mosaicSize else brushWidth
                pushOp(EditOp.Stroke(points, w, brushColor, isMosaic))
            }
        }

        // 工具条
        val toolsScroll = HorizontalScrollView(this)
        toolsScroll.isHorizontalScrollBarEnabled = false
        toolsScroll.setBackgroundColor(Palette.SURFACE)
        toolRow = LinearLayout(this)
        toolRow.orientation = LinearLayout.HORIZONTAL
        toolRow.setPadding(dpf(8f), dpf(8f), dpf(8f), dpf(8f))
        toolsScroll.addView(toolRow, LinearLayout.LayoutParams(-2, -2))
        root.addView(toolsScroll, LinearLayout.LayoutParams(-1, -2))

        addTool("裁剪", Tool.CROP, R.drawable.ic_fit)
        addTool("旋转", Tool.ROTATE, R.drawable.ic_refresh)
        addTool("滤镜", Tool.FILTER, R.drawable.ic_image)
        addTool("涂鸦", Tool.DRAW, R.drawable.ic_plus)
        addTool("文字", Tool.TEXT, R.drawable.ic_info)
        addTool("马赛克", Tool.MOSAIC, R.drawable.ic_zoom_out)

        // 撤销 / 重做
        val history = LinearLayout(this)
        history.orientation = LinearLayout.HORIZONTAL
        history.gravity = Gravity.CENTER
        history.setPadding(dpf(10f), dpf(4f), dpf(10f), 0)
        undoBtn = pillButton("撤销", quiet = true)
        redoBtn = pillButton("重做", quiet = true)
        history.addView(undoBtn, LinearLayout.LayoutParams(0, dpf(36f), 1f).also { it.rightMargin = dpf(8f) })
        history.addView(redoBtn, LinearLayout.LayoutParams(0, dpf(36f), 1f))
        undoBtn.setOnClickListener { undo() }
        redoBtn.setOnClickListener { redo() }
        root.addView(history, LinearLayout.LayoutParams(-1, -2))

        // 参数区
        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(dpf(12f), dpf(6f), dpf(12f), 0)
        root.addView(panel, LinearLayout.LayoutParams(-1, -2))

        installInsets(root) { topInset, bottomInset ->
            root.setPadding(0, topInset, 0, bottomInset + dpf(6f))
        }
        updateHistoryButtons()
    }

    private fun pillButton(label: String, quiet: Boolean = false): TextView {
        val tv = textView(
            label, 13.5f,
            if (quiet) Palette.TEXT else Color.WHITE, true
        )
        tv.gravity = Gravity.CENTER
        tv.background = if (quiet) rippleBg(Palette.PILL, dpf(999f))
        else rippleBg(Palette.ACCENT, dpf(999f))
        tv.setPadding(dpf(14f), 0, dpf(14f), 0)
        return tv
    }

    private fun addTool(label: String, t: Tool, icon: Int) {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER
        col.setPadding(dpf(12f), dpf(4f), dpf(12f), dpf(4f))
        col.background = rippleBg(Color.TRANSPARENT, dpf(12f), Palette.PRESS)
        val iv = iconView(icon, 21f, Palette.TEXT_DIM)
        col.addView(iv, LinearLayout.LayoutParams(dpf(21f), dpf(21f)))
        val tv = textView(label, 11f, Palette.TEXT_DIM)
        val lp = LinearLayout.LayoutParams(-2, -2)
        lp.topMargin = dpf(4f)
        col.addView(tv, lp)
        col.setOnClickListener { selectTool(t) }
        val wrap = LinearLayout.LayoutParams(-2, -2)
        wrap.rightMargin = dpf(4f)
        toolRow.addView(col, wrap)
        toolViews[t] = Triple(col, iv, tv)
    }

    private val toolViews = HashMap<Tool, Triple<LinearLayout, android.widget.ImageView, TextView>>()

    private fun selectTool(t: Tool) {
        commitPendingFilter()
        tool = if (tool == t) Tool.NONE else t
        for ((key, views) in toolViews) {
            val on = key == tool
            views.second.setColorFilter(if (on) Palette.ACCENT else Palette.TEXT_DIM)
            views.third.setTextColor(if (on) Palette.ACCENT else Palette.TEXT_DIM)
            views.first.background = if (on) roundedDrawable(Palette.ACCENT_SOFT, dpf(12f))
            else rippleBg(Color.TRANSPARENT, dpf(12f), Palette.PRESS)
        }
        canvasView.mosaic = tool == Tool.MOSAIC
        canvasView.mosaicBlock = mosaicSize
        if (tool != Tool.TEXT) canvasView.commitPendingText()
        // 先换面板再切模式：面板高度会改变画布尺寸，裁剪框必须按新的尺寸重算，
        // 否则会留下一个比图片还大的框，拖动时直接崩在 coerceIn 上。
        buildPanel()
        canvasView.mode = when (tool) {
            Tool.CROP -> EditCanvasView.MODE_CROP
            Tool.DRAW -> EditCanvasView.MODE_DRAW
            Tool.MOSAIC -> EditCanvasView.MODE_MOSAIC
            Tool.TEXT -> EditCanvasView.MODE_TEXT
            else -> EditCanvasView.MODE_NONE
        }
        canvasView.post { if (canvasView.mode == EditCanvasView.MODE_CROP) canvasView.resetCrop() }
    }

    // ---------------------------------------------------------------- 参数面板

    private fun buildPanel() {
        panel.removeAllViews()
        when (tool) {
            Tool.CROP -> buildCropPanel()
            Tool.ROTATE -> buildRotatePanel()
            Tool.FILTER -> buildFilterPanel()
            Tool.DRAW -> buildDrawPanel()
            Tool.MOSAIC -> buildMosaicPanel()
            Tool.TEXT -> buildTextPanel()
            else -> Unit
        }
    }

    private fun row(): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        return r
    }

    private fun actionChip(label: String, primary: Boolean = false, onTap: () -> Unit): TextView {
        val tv = textView(label, 13f, if (primary) Color.WHITE else Palette.TEXT, true)
        tv.gravity = Gravity.CENTER
        tv.setPadding(dpf(6f), 0, dpf(6f), 0)
        tv.background = if (primary) rippleBg(Palette.ACCENT, dpf(999f))
        else rippleBg(Palette.PILL, dpf(999f))
        tv.setOnClickListener { onTap() }
        return tv
    }

    private fun buildCropPanel() {
        val r = row()
        val aspects = listOf(0f to "自由", 1f to "1:1", 4f / 3f to "4:3", 16f / 9f to "16:9", 9f / 16f to "9:16", 3f / 4f to "3:4")
        for ((value, label) in aspects) {
            val chip = actionChip(label, canvasView.aspect == value) {
                canvasView.aspect = value
                canvasView.applyAspect()
                buildPanel()
            }
            r.addView(chip, LinearLayout.LayoutParams(0, dpf(34f), 1f).also { it.rightMargin = dpf(6f) })
        }
        panel.addView(r, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dpf(4f) })

        val r2 = row()
        val apply = actionChip("应用裁剪", primary = true) { applyCrop() }
        val reset = actionChip("重置") { canvasView.resetCrop() }
        r2.addView(reset, LinearLayout.LayoutParams(0, dpf(40f), 1f).also { it.rightMargin = dpf(8f) })
        r2.addView(apply, LinearLayout.LayoutParams(0, dpf(40f), 2f))
        panel.addView(r2, LinearLayout.LayoutParams(-1, -2).also {
            it.topMargin = dpf(8f)
            it.bottomMargin = dpf(6f)
        })
    }

    private fun buildRotatePanel() {
        val r = row()
        r.addView(actionChip("左转 90°") { rotateBy(-90) }, LinearLayout.LayoutParams(0, dpf(40f), 1f).also { it.rightMargin = dpf(8f) })
        r.addView(actionChip("右转 90°") { rotateBy(90) }, LinearLayout.LayoutParams(0, dpf(40f), 1f).also { it.rightMargin = dpf(8f) })
        r.addView(actionChip("水平翻转") { flip(true) }, LinearLayout.LayoutParams(0, dpf(40f), 1f).also { it.rightMargin = dpf(8f) })
        r.addView(actionChip("垂直翻转") { flip(false) }, LinearLayout.LayoutParams(0, dpf(40f), 1f))
        panel.addView(r, LinearLayout.LayoutParams(-1, -2).also {
            it.topMargin = dpf(8f)
            it.bottomMargin = dpf(6f)
        })
    }

    private fun buildDrawPanel() {
        val colors = intArrayOf(
            0xFFFF4D4F.toInt(), 0xFFFFB020.toInt(), 0xFF34C759.toInt(),
            0xFF32ADE6.toInt(), 0xFF7C5CFF.toInt(), 0xFFFFFFFF.toInt(), 0xFF000000.toInt()
        )
        val r = row()
        for (c in colors) {
            val dot = View(this)
            dot.background = roundedDrawable(c, dpf(99f), dpf(2.5f), if (c == brushColor) Palette.ACCENT else 0x00000000)
            val lp = LinearLayout.LayoutParams(dpf(30f), dpf(30f))
            lp.rightMargin = dpf(8f)
            r.addView(dot, lp)
            dot.setOnClickListener {
                brushColor = c
                canvasView.strokeColor = c
                buildPanel()
            }
        }
        panel.addView(r, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dpf(8f) })
        panel.addView(slider("粗细", (brushWidth / 0.15f * 100).toInt()) { v ->
            brushWidth = 0.004f + v / 100f * 0.146f
            canvasView.brushWidth = brushWidth
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun buildMosaicPanel() {
        panel.addView(slider("马赛克大小", (mosaicSize / 0.15f * 100).toInt()) { v ->
            mosaicSize = 0.01f + v / 100f * 0.14f
            canvasView.mosaicBlock = mosaicSize
            canvasView.invalidate()
        }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dpf(6f) })
    }

    private fun buildTextPanel() {
        val r = row()
        val add = actionChip("输入文字", primary = true) { promptText() }
        r.addView(add, LinearLayout.LayoutParams(0, dpf(40f), 2f).also { it.rightMargin = dpf(8f) })
        val done = actionChip("完成") {
            commitPendingText()
            buildPanel()
        }
        r.addView(done, LinearLayout.LayoutParams(0, dpf(40f), 1f))
        panel.addView(r, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dpf(6f) })
        panel.addView(slider("字号", (textSizeFraction / 0.3f * 100).toInt()) { v ->
            textSizeFraction = 0.03f + v / 100f * 0.27f
            canvasView.textSize = textSizeFraction
        }, LinearLayout.LayoutParams(-1, -2))
        val colors = intArrayOf(
            0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFFF4D4F.toInt(),
            0xFFFFB020.toInt(), 0xFF34C759.toInt(), 0xFF32ADE6.toInt()
        )
        val cr = row()
        for (c in colors) {
            val dot = View(this)
            dot.background = roundedDrawable(c, dpf(99f), dpf(2.5f), if (c == canvasView.textColor) Palette.ACCENT else 0x00000000)
            val lp = LinearLayout.LayoutParams(dpf(28f), dpf(28f))
            lp.rightMargin = dpf(8f)
            cr.addView(dot, lp)
            dot.setOnClickListener {
                canvasView.textColor = c
                buildPanel()
            }
        }
        cr.setPadding(0, dpf(6f), 0, dpf(6f))
        panel.addView(cr, LinearLayout.LayoutParams(-1, -2))
    }

    private fun buildFilterPanel() {
        val scroll = HorizontalScrollView(this)
        scroll.isHorizontalScrollBarEnabled = false
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        val names = arrayOf("原图", "鲜艳", "黑白", "复古", "冷调", "暖调", "高对比", "柔和")
        for (i in names.indices) {
            val tv = textView(names[i], 12.5f, if (i == presetIndex) Color.WHITE else Palette.TEXT, true)
            tv.gravity = Gravity.CENTER
            tv.setPadding(dpf(14f), 0, dpf(14f), 0)
            tv.background = if (i == presetIndex) rippleBg(Palette.ACCENT, dpf(999f))
            else rippleBg(Palette.PILL, dpf(999f))
            val lp = LinearLayout.LayoutParams(-2, dpf(32f))
            lp.rightMargin = dpf(6f)
            r.addView(tv, lp)
            tv.setOnClickListener {
                presetIndex = i
                filterPreviewDirty = true
                applyPreview()
                buildPanel()
            }
        }
        scroll.addView(r, LinearLayout.LayoutParams(-2, -2))
        panel.addView(scroll, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dpf(6f) })
        panel.addView(slider("亮度", bright) { v -> bright = v; filterPreviewDirty = true; applyPreview() }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(slider("对比度", contrast) { v -> contrast = v; filterPreviewDirty = true; applyPreview() }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(slider("饱和度", saturation) { v -> saturation = v; filterPreviewDirty = true; applyPreview() }, LinearLayout.LayoutParams(-1, -2))
        val r2 = row()
        val apply = actionChip("应用滤镜", primary = true) { commitPendingFilter() }
        r2.addView(apply, LinearLayout.LayoutParams(-1, dpf(38f)))
        panel.addView(r2, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dpf(6f) })
    }

    private fun slider(label: String, value: Int, onChange: (Int) -> Unit): LinearLayout {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.HORIZONTAL
        wrap.gravity = Gravity.CENTER_VERTICAL
        wrap.setPadding(0, dpf(2f), 0, dpf(2f))
        val name = textView(label, 12f, Palette.TEXT_DIM)
        wrap.addView(name, LinearLayout.LayoutParams(dpf(52f), -2))
        val bar = SeekBar(this)
        bar.max = 100
        bar.progress = value.coerceIn(0, 100)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        wrap.addView(bar, LinearLayout.LayoutParams(0, -2, 1f))
        return wrap
    }

    // ---------------------------------------------------------------- 滤镜

    private val presetMatrices: Array<FloatArray> = arrayOf(
        // 原图
        floatArrayOf(
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        ),
        // 鲜艳
        floatArrayOf(
            1.30f, 0f, 0f, 0f, -18f,
            0f, 1.30f, 0f, 0f, -18f,
            0f, 0f, 1.30f, 0f, -18f,
            0f, 0f, 0f, 1f, 0f
        ),
        // 黑白
        floatArrayOf(
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        ),
        // 复古
        floatArrayOf(
            0.393f, 0.769f, 0.189f, 0f, 0f,
            0.349f, 0.686f, 0.168f, 0f, 0f,
            0.272f, 0.534f, 0.131f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        ),
        // 冷调
        floatArrayOf(
            0.92f, 0f, 0f, 0f, 2f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1.14f, 0f, 4f,
            0f, 0f, 0f, 1f, 0f
        ),
        // 暖调
        floatArrayOf(
            1.12f, 0f, 0f, 0f, 6f,
            0f, 1.02f, 0f, 0f, 0f,
            0f, 0f, 0.9f, 0f, -4f,
            0f, 0f, 0f, 1f, 0f
        ),
        // 高对比
        floatArrayOf(
            1.35f, 0f, 0f, 0f, -44f,
            0f, 1.35f, 0f, 0f, -44f,
            0f, 0f, 1.35f, 0f, -44f,
            0f, 0f, 0f, 1f, 0f
        ),
        // 柔和
        floatArrayOf(
            0.92f, 0f, 0f, 0f, 16f,
            0f, 0.92f, 0f, 0f, 16f,
            0f, 0f, 0.92f, 0f, 16f,
            0f, 0f, 0f, 1f, 0f
        )
    )

    private fun currentMatrix(): ColorMatrix {
        val cm = ColorMatrix(presetMatrices[presetIndex.coerceIn(0, presetMatrices.size - 1)])

        val s = (saturation / 50f).coerceIn(0f, 2f)
        if (abs(s - 1f) > 0.01f) {
            val sat = ColorMatrix()
            sat.setSaturation(s)
            cm.postConcat(sat)
        }

        val c = 1f + (contrast - 50) / 50f * 0.6f
        if (abs(c - 1f) > 0.01f) {
            val t = 128f * (1f - c)
            cm.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        c, 0f, 0f, 0f, t,
                        0f, c, 0f, 0f, t,
                        0f, 0f, c, 0f, t,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }

        val b = (bright - 50) / 50f * 70f
        if (abs(b) > 0.5f) {
            cm.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        1f, 0f, 0f, 0f, b,
                        0f, 1f, 0f, 0f, b,
                        0f, 0f, 1f, 0f, b,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        return cm
    }

    private fun isFilterNeutral(): Boolean =
        presetIndex == 0 && bright == 50 && contrast == 50 && saturation == 50

    private fun applyPreview() {
        canvasView.previewFilter = if (tool == Tool.FILTER && !isFilterNeutral()) {
            ColorMatrixColorFilter(currentMatrix())
        } else {
            null
        }
        canvasView.invalidate()
    }

    private fun commitPendingFilter() {
        if (tool != Tool.FILTER && !filterPreviewDirty) return
        if (tool == Tool.FILTER && !isFilterNeutral()) {
            pushOp(EditOp.Filter(currentMatrix().array))
            presetIndex = 0
            bright = 50
            contrast = 50
            saturation = 50
        }
        filterPreviewDirty = false
        canvasView.previewFilter = null
        canvasView.invalidate()
    }

    // ---------------------------------------------------------------- 操作

    private fun applyCrop() {
        if (flat == null) return
        val img = canvasView.imageBounds()
        if (img.width() < 4f) return
        val l = ((canvasView.cropRect.left - img.left) / img.width()).coerceIn(0f, 1f)
        val t = ((canvasView.cropRect.top - img.top) / img.height()).coerceIn(0f, 1f)
        val r = ((canvasView.cropRect.right - img.left) / img.width()).coerceIn(0f, 1f)
        val b = ((canvasView.cropRect.bottom - img.top) / img.height()).coerceIn(0f, 1f)
        if (r - l < 0.02f || b - t < 0.02f) {
            toast("裁剪范围太小了")
            return
        }
        // 已经铺满整张图就不用裁了
        if (l < 0.005f && t < 0.005f && r > 0.995f && b > 0.995f) {
            toast("框选更小范围后再应用")
            return
        }
        pushOp(EditOp.Crop(l, t, r, b))
        canvasView.resetCrop()
        toast("已裁剪")
    }

    private fun rotateBy(deg: Int) {
        commitPendingFilter()
        pushOp(EditOp.Rotate(deg))
    }

    private fun flip(horizontal: Boolean) {
        commitPendingFilter()
        pushOp(EditOp.Flip(horizontal))
    }

    private fun promptText() {
        Sheets.showInput(this, "添加文字", "", "放到图上") { text ->
            if (text.isBlank()) return@showInput
            canvasView.setPendingText(
                text,
                if (canvasView.textColor == 0) Color.WHITE else canvasView.textColor,
                textSizeFraction
            )
        }
    }

    private fun commitPendingText() {
        canvasView.commitPendingText()
    }

    private fun pushOp(op: EditOp) {
        dirty = true
        ops.add(op)
        redoOps.clear()
        rebuildFrom(op)
        updateHistoryButtons()
    }

    /** 增量应用：只处理刚加进来的这一个操作，正常编辑几乎无感 */
    private fun rebuildFrom(op: EditOp) {
        val current = flat ?: return
        val next = applyOp(current, op)
        if (next !== current) {
            flat = next
            canvasView.bitmap = next
        }
        canvasView.invalidate()
    }

    /** 撤销后整条链重放：只在撤销/重做时发生 */
    private fun replayAll() {
        val base = source ?: return
        var b = base.copy(Bitmap.Config.ARGB_8888, true) ?: base
        for (op in ops) {
            val next = applyOp(b, op)
            if (next !== b) b = next
        }
        flat = b
        canvasView.bitmap = b
        canvasView.resetCrop()
        canvasView.previewFilter = null
        canvasView.invalidate()
    }

    private fun undo() {
        if (ops.isEmpty()) return
        commitPendingFilter()
        redoOps.add(ops.removeAt(ops.size - 1))
        replayAll()
        updateHistoryButtons()
        dirty = true
    }

    private fun redo() {
        if (redoOps.isEmpty()) return
        val op = redoOps.removeAt(redoOps.size - 1)
        ops.add(op)
        replayAll()
        updateHistoryButtons()
        dirty = true
    }

    private fun updateHistoryButtons() {
        if (!::undoBtn.isInitialized) return
        undoBtn.alpha = if (ops.isEmpty()) 0.35f else 1f
        redoBtn.alpha = if (redoOps.isEmpty()) 0.35f else 1f
    }

    // ---------------------------------------------------------------- 操作重放

    private fun applyOp(input: Bitmap, op: EditOp): Bitmap {
        return try {
            when (op) {
                is EditOp.Rotate -> {
                    val m = Matrix().apply { postRotate(op.degrees.toFloat()) }
                    val out = Bitmap.createBitmap(input, 0, 0, input.width, input.height, m, true)
                    out.copy(Bitmap.Config.ARGB_8888, true) ?: out
                }
                is EditOp.Flip -> {
                    val m = Matrix().apply {
                        if (op.horizontal) postScale(-1f, 1f) else postScale(1f, -1f)
                    }
                    val out = Bitmap.createBitmap(input, 0, 0, input.width, input.height, m, true)
                    out.copy(Bitmap.Config.ARGB_8888, true) ?: out
                }
                is EditOp.Crop -> {
                    val l = (op.l * input.width).toInt().coerceIn(0, input.width - 2)
                    val t = (op.t * input.height).toInt().coerceIn(0, input.height - 2)
                    val r = (op.r * input.width).toInt().coerceIn(l + 1, input.width)
                    val b = (op.b * input.height).toInt().coerceIn(t + 1, input.height)
                    val out = Bitmap.createBitmap(input, l, t, r - l, b - t)
                    out.copy(Bitmap.Config.ARGB_8888, true) ?: out
                }
                is EditOp.Filter -> {
                    val out = Bitmap.createBitmap(
                        input.width, input.height, Bitmap.Config.ARGB_8888
                    )
                    val c = Canvas(out)
                    val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
                    p.colorFilter = ColorMatrixColorFilter(op.matrix)
                    c.drawBitmap(input, 0f, 0f, p)
                    out
                }
                is EditOp.Stroke -> {
                    val out = input.copy(Bitmap.Config.ARGB_8888, true) ?: input
                    val path = smoothPath(op.points, out.width.toFloat(), out.height.toFloat())
                    val strokeW = max(2f, op.width * out.width)
                    if (op.mosaic) {
                        mosaicAlongPath(out, path, strokeW)
                    } else {
                        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.STROKE
                            strokeCap = Paint.Cap.ROUND
                            strokeJoin = Paint.Join.ROUND
                            color = op.color
                            strokeWidth = strokeW
                        }
                        Canvas(out).drawPath(path, p)
                    }
                    out
                }
                is EditOp.Text -> {
                    val out = input.copy(Bitmap.Config.ARGB_8888, true) ?: input
                    drawTextOp(Canvas(out), out, op.text, op.x, op.y, op.color, op.size)
                    out
                }
            }
        } catch (t: Throwable) {
            CrashLogger.record(this, "edit", t)
            input
        }
    }

    private fun drawTextOp(
        canvas: Canvas,
        target: Bitmap,
        text: String,
        nx: Float,
        ny: Float,
        color: Int,
        sizeFraction: Float
    ) {
        val size = max(10f, sizeFraction * target.height)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            setShadowLayer(max(2f, size * 0.06f), 0f, size * 0.03f, 0x66000000)
        }
        val fm = p.fontMetrics
        val baseline = ny * target.height - (fm.ascent + fm.descent) / 2f
        val lines = text.split("\n")
        val lineHeight = (fm.descent - fm.ascent) * 1.15f
        val startY = baseline - (lines.size - 1) * lineHeight / 2f
        for ((i, line) in lines.withIndex()) {
            canvas.drawText(line, nx * target.width, startY + i * lineHeight, p)
        }
    }

    /**
     * 手绘路径：用相邻点的中点做二次贝塞尔，手指快速划动时线条也不会出现折角。
     * 预览和最终写进图里用的是同一个函数，保证所见即所得。
     */
    private fun smoothPath(points: List<PointF>, w: Float, h: Float): Path {
        val path = Path()
        if (points.isEmpty()) return path
        var lastX = points[0].x * w
        var lastY = points[0].y * h
        path.moveTo(lastX, lastY)
        if (points.size == 1) {
            // 单点也要能落一个圆点
            path.lineTo(lastX + 0.1f, lastY + 0.1f)
            return path
        }
        for (i in 1 until points.size) {
            val cx = points[i].x * w
            val cy = points[i].y * h
            val mx = (lastX + cx) / 2f
            val my = (lastY + cy) / 2f
            path.quadTo(lastX, lastY, mx, my)
            lastX = cx
            lastY = cy
        }
        path.lineTo(lastX, lastY)
        return path
    }

    /** 沿着笔画把画面打成马赛克：整张图缩一次再放大，比逐点打格子快两个数量级 */
    private fun mosaicAlongPath(target: Bitmap, path: Path, strokeW: Float) {
        try {
            val block = max(4, (strokeW * 0.7f).toInt())
            val sw = max(1, target.width / block)
            val sh = max(1, target.height / block)
            val small = Bitmap.createScaledBitmap(target, sw, sh, false)
            val up = Bitmap.createScaledBitmap(small, target.width, target.height, false)
            small.recycle()

            val outline = Path()
            val strokePaint = Paint().apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                this.strokeWidth = strokeW
            }
            strokePaint.getFillPath(path, outline)

            val canvas = Canvas(target)
            canvas.save()
            canvas.clipPath(outline)
            canvas.drawBitmap(up, 0f, 0f, Paint().apply { isFilterBitmap = false })
            canvas.restore()
            up.recycle()
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 保存

    private fun confirmExit() {
        if (!dirty) {
            finish()
            return
        }
        Sheets.showConfirm(this, "放弃这次编辑？", "所有改动都会丢掉。", "放弃", danger = true) {
            finish()
        }
    }

    private fun askSave() {
        commitPendingText()
        commitPendingFilter()
        val bmp = flat ?: return
        /*
         * 动图不能「覆盖原图」。
         *
         * 编辑器拿到的是一帧静态位图，覆盖写回去等于把整个 GIF 换成一张 JPEG，
         * 文件扩展名却还是 .gif —— 结果就是动图彻底坏掉，且无法恢复。
         * 这里只允许另存副本（副本按 jpg 保存），原文件保持不动。
         */
        if (item.isGif) {
            saveCopy(bmp)
            return
        }
        when (Settings.savePolicy(this)) {
            Settings.SAVE_ASK -> Sheets.showOptions(
                this, "保存方式", listOf("另存新副本", "覆盖原图"), 0
            ) { index ->
                if (index == 0) saveCopy(bmp) else confirmOverwrite(bmp)
            }
            Settings.SAVE_OVERWRITE -> confirmOverwrite(bmp)
            else -> saveCopy(bmp)
        }
    }

    private fun confirmOverwrite(bmp: Bitmap) {
        Sheets.showConfirm(
            this, "覆盖原图？",
            "原图会被直接替换，无法恢复。想保留原图请选择「另存新副本」。", "覆盖", danger = true
        ) {
            doOverwrite(bmp)
        }
    }

    private fun saveCopy(bmp: Bitmap) {
        saveBtn.isEnabled = false
        saveBtn.text = "保存中…"
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                MediaExport.saveImageCopy(this@ImageEditorActivity, item, bmp)
            }
            saveBtn.isEnabled = true
            saveBtn.text = "保存"
            if (uri == null) {
                toast("保存失败，请检查存储空间")
                return@launch
            }
            toast("已保存一份副本")
            withContext(Dispatchers.IO) { repo.refresh() }
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun doOverwrite(bmp: Bitmap) {
        saveBtn.isEnabled = false
        saveBtn.text = "保存中…"
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                MediaExport.overwriteImage(this@ImageEditorActivity, item, bmp)
            }
            saveBtn.isEnabled = true
            saveBtn.text = "保存"
            if (!ok) {
                Sheets.showConfirm(
                    this@ImageEditorActivity, "系统不允许覆盖这张图",
                    "这张图是别的应用创建的，Android 不允许直接改写。可以另存一份副本。",
                    "另存副本"
                ) { saveCopy(bmp) }
                return@launch
            }
            toast("已覆盖原图")
            withContext(Dispatchers.IO) { repo.refresh() }
            setResult(RESULT_OK)
            finish()
        }
    }

    override fun onBackPressed() {
        confirmExit()
    }
}

/** 尚未落定的文字（可以拖动，点「完成」才真正写进图里） */
class PendingText(val text: String, val pos: PointF, val color: Int, val size: Float)

/**
 * 编辑画布：显示当前图片，并处理裁剪框、画笔、马赛克、文字拖动。
 * 所有坐标都以「视图坐标」处理，写回图片时再换算成比例，避免不同分辨率下错位。
 */
class EditCanvasView(context: Context) : View(context) {

    companion object {
        const val MODE_NONE = 0
        const val MODE_CROP = 1
        const val MODE_DRAW = 2
        const val MODE_MOSAIC = 3
        const val MODE_TEXT = 4

        private const val HANDLE_NONE = 0
        private const val HANDLE_TL = 1
        private const val HANDLE_TR = 2
        private const val HANDLE_BL = 3
        private const val HANDLE_BR = 4
        private const val HANDLE_MOVE = 5
    }

    var bitmap: Bitmap? = null
        set(value) {
            field = value
            mosaicSmallDirty = true
            resetView()
            if (mode == MODE_CROP) resetCrop()
            invalidate()
        }

    var mode = MODE_NONE
        set(value) {
            field = value
            // 换工具时把缩放归位，免得裁一半发现画布还停在上一处的 4 倍
            resetView()
            if (value == MODE_CROP) resetCrop()
            invalidate()
        }

    var previewFilter: ColorMatrixColorFilter? = null
        set(value) {
            field = value
            invalidate()
        }

    var strokeColor = 0xFFFF4D4F.toInt()
    var brushWidth = 0.035f
    var mosaic = false
    /** 马赛克块大小（占图片宽度的比例），由参数面板同步进来 */
    var mosaicBlock = 0.05f
        set(value) {
            field = value
            mosaicSmallDirty = true
            invalidate()
        }
    var textColor = Color.WHITE
    var textSize = 0.09f
    var aspect = 0f

    val cropRect = RectF()

    var onStroke: ((MutableList<PointF>, Boolean) -> Unit)? = null

    private var pendingText: String? = null
    private var pendingTextPos = PointF(0.5f, 0.5f)

    private var handle = HANDLE_NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var cropStart = RectF()
    private var drawing = false
    private var strokePoints = ArrayList<PointF>()
    private val drawPath = Path()
    private val strokeOutline = Path()
    private val strokeOutlinePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var textDragging = false

    /** 马赛克的实时预览：把整块画面缩成很小的位图，再放大回来就是格子效果 */
    private var mosaicSmall: Bitmap? = null
    private var mosaicSmallDirty = true

    private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpfLocal(1.5f)
        color = Color.WHITE
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpfLocal(1f)
        color = 0x55FFFFFF
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpfLocal(3.5f)
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val brushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setShadowLayer(dpfLocal(3f), 0f, dpfLocal(1f), 0x66000000)
    }

    private fun dpfLocal(v: Float): Float = v * resources.displayMetrics.density

    // ---------------------------------------------------------------- 画布缩放（双指）
    // 裁剪时经常要看细节，所以整块画布支持 1x~6x 双指放大。
    // 所有既有坐标（cropRect、cropRect 的手柄、笔画、文字位置）都仍然用「未缩放的画布坐标」，
    // 只在 onDraw 时套一层变换，在 onTouchEvent 时套一层逆变换——
    // 这样裁剪、涂鸦、文字拖动的算法一行都不用改，也就不会因为缩放而算错位置。

    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var zoomAtStart = 1f
    private var focusBaseX = 0f
    private var focusBaseY = 0f
    private val forwardMatrix = Matrix()
    private val inverseMatrix = Matrix()

    private val scaleDetector: ScaleGestureDetector by lazy {
        ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                zoomAtStart = zoomScale
                val cx = width / 2f
                val cy = height / 2f
                focusBaseX = (detector.focusX - panX - cx) / zoomScale + cx
                focusBaseY = (detector.focusY - panY - cy) / zoomScale + cy
                // 双指按下来的瞬间把单指动作收掉，否则会顺手画出一道线
                abortStroke()
                textDragging = false
                handle = HANDLE_NONE
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val s = (zoomAtStart * detector.scaleFactor).coerceIn(1f, 6f)
                val cx = width / 2f
                val cy = height / 2f
                // 让两指中心指着的那个点在缩放前后停在原地
                panX = detector.focusX - ((focusBaseX - cx) * s + cx)
                panY = detector.focusY - ((focusBaseY - cy) * s + cy)
                zoomScale = s
                clampPan()
                invalidate()
                return true
            }
        })
    }

    private fun resetView() {
        zoomScale = 1f
        panX = 0f
        panY = 0f
    }

    /** 平移量夹住，别把画面推出屏幕外找不到 */
    private fun clampPan() {
        val maxX = width * (zoomScale - 1f) / 2f
        val maxY = height * (zoomScale - 1f) / 2f
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
        if (zoomScale <= 1.001f) {
            panX = 0f
            panY = 0f
        }
    }

    /** 画布坐标 → 屏幕坐标（先绕中心缩放，再平移） */
    private fun buildTransform(): Matrix {
        forwardMatrix.reset()
        val cx = width / 2f
        val cy = height / 2f
        forwardMatrix.postScale(zoomScale, zoomScale, cx, cy)
        forwardMatrix.postTranslate(panX, panY)
        return forwardMatrix
    }

    private fun isTransformed(): Boolean =
        zoomScale > 1.001f || panX != 0f || panY != 0f

    fun imageBounds(): RectF {
        val b = bitmap ?: return RectF()
        if (b.width <= 0 || b.height <= 0 || width == 0 || height == 0) return RectF()
        val scale = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * scale
        val h = b.height * scale
        val left = (width - w) / 2f
        val top = (height - h) / 2f
        return RectF(left, top, left + w, top + h)
    }

    fun resetCrop() {
        val img = imageBounds()
        if (img.width() <= 0f) return
        val dx = img.width() * 0.03f
        val dy = img.height() * 0.03f
        cropRect.set(img.left + dx, img.top + dy, img.right - dx, img.bottom - dy)
        if (aspect > 0f) applyAspect()
        invalidate()
    }

    fun applyAspect() {
        val img = imageBounds()
        if (img.width() <= 0f || aspect <= 0f) return
        val cx = cropRect.centerX()
        val cy = cropRect.centerY()
        var w = cropRect.width()
        var h = w / aspect
        if (h > img.height()) {
            h = img.height()
            w = h * aspect
        }
        if (w > img.width()) {
            w = img.width()
            h = w / aspect
        }
        val halfW = w / 2f
        val halfH = h / 2f
        val left = (cx - halfW).coerceIn(img.left, img.right - w)
        val top = (cy - halfH).coerceIn(img.top, img.bottom - h)
        cropRect.set(left, top, left + w, top + h)
        invalidate()
    }

    fun setPendingText(text: String, color: Int, sizeFraction: Float) {
        pendingText = text
        textColor = color
        textSize = sizeFraction
        pendingTextPos = PointF(0.5f, 0.5f)
        invalidate()
    }

    fun takePendingText(): PendingText? {
        val t = pendingText ?: return null
        pendingText = null
        invalidate()
        return PendingText(t, PointF(pendingTextPos), textColor, textSize)
    }

    /** 把待放置的文字提交成一次正式操作 */
    fun commitPendingText() {
        val p = takePendingText() ?: return
        pendingCommit?.invoke(p.text, p.pos, p.color, p.size)
    }

    var pendingCommit: ((String, PointF, Int, Float) -> Unit)? = null

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        val img = imageBounds()
        // 整块画布套一层缩放变换；下面所有绘制仍然用未缩放的坐标
        canvas.save()
        if (isTransformed()) canvas.concat(buildTransform())
        val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        p.colorFilter = previewFilter
        canvas.drawBitmap(bmp, null, img, p)

        if (mode == MODE_CROP) {
            // 线宽按缩放反比收一下，放大后框线才不会粗得像马克笔
            val inv = 1f / zoomScale
            framePaint.strokeWidth = dpfLocal(1.5f) * inv
            gridPaint.strokeWidth = dpfLocal(1f) * inv
            cornerPaint.strokeWidth = dpfLocal(3.5f) * inv
            val path = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
                addRect(cropRect, Path.Direction.CW)
            }
            canvas.drawPath(path, dimPaint)
            canvas.drawRect(cropRect, framePaint)

            // 三分线
            val w3 = cropRect.width() / 3f
            val h3 = cropRect.height() / 3f
            for (i in 1..2) {
                canvas.drawLine(cropRect.left + w3 * i, cropRect.top, cropRect.left + w3 * i, cropRect.bottom, gridPaint)
                canvas.drawLine(cropRect.left, cropRect.top + h3 * i, cropRect.right, cropRect.top + h3 * i, gridPaint)
            }

            // 四角
            val len = min(cropRect.width(), cropRect.height()) * 0.12f
            drawCorner(canvas, cropRect.left, cropRect.top, len, 1f, 1f)
            drawCorner(canvas, cropRect.right, cropRect.top, len, -1f, 1f)
            drawCorner(canvas, cropRect.left, cropRect.bottom, len, 1f, -1f)
            drawCorner(canvas, cropRect.right, cropRect.bottom, len, -1f, -1f)
        }

        // 正在画的那一笔：实时预览，和最终写进图里的效果一致
        if (drawing && strokePoints.isNotEmpty()) {
            buildLivePath(imageBounds())
            val w = brushWidthInView()
            if (mosaic) {
                val small = ensureMosaicSmall(bmp, img)
                if (small != null) {
                    strokeOutlinePaint.strokeWidth = w
                    strokeOutline.reset()
                    strokeOutlinePaint.getFillPath(drawPath, strokeOutline)
                    canvas.save()
                    canvas.clipPath(strokeOutline)
                    canvas.drawBitmap(
                        small, null, RectF(0f, 0f, width.toFloat(), height.toFloat()),
                        Paint().apply { isFilterBitmap = false }
                    )
                    canvas.restore()
                } else {
                    brushPaint.color = 0x66000000
                    brushPaint.strokeWidth = w
                    canvas.drawPath(drawPath, brushPaint)
                }
            } else {
                brushPaint.color = strokeColor
                brushPaint.strokeWidth = w
                canvas.drawPath(drawPath, brushPaint)
            }
        }

        // 待放置的文字
        val t = pendingText
        if (t != null) {
            textPaint.color = textColor
            textPaint.textSize = textSizeInView()
            val x = img.left + pendingTextPos.x * img.width()
            val y = img.top + pendingTextPos.y * img.height()
            val lines = t.split("\n")
            val fm = textPaint.fontMetrics
            val lineHeight = (fm.descent - fm.ascent) * 1.15f
            val startY = y - (lines.size - 1) * lineHeight / 2f
            for ((i, line) in lines.withIndex()) {
                canvas.drawText(line, x, startY + i * lineHeight, textPaint)
            }
            // 虚线提示可以拖动
            val box = Rect(
                (x - 200f).toInt(), (startY - lineHeight).toInt(),
                (x + 200f).toInt(), (startY + lines.size * lineHeight).toInt()
            )
            gridPaint.color = 0x99FFFFFF.toInt()
            canvas.drawRect(RectF(box), gridPaint)
            gridPaint.color = 0x55FFFFFF
        }
        canvas.restore()
    }

    private fun drawCorner(canvas: Canvas, x: Float, y: Float, len: Float, dx: Float, dy: Float) {
        canvas.drawLine(x, y, x + len * dx, y, cornerPaint)
        canvas.drawLine(x, y, x, y + len * dy, cornerPaint)
    }

    private fun brushWidthInView(): Float {
        val img = imageBounds()
        return max(dpfLocal(2f), brushWidth * img.width())
    }

    /** 把正在画的点连成和最终一致的平滑曲线（视图坐标） */
    private fun buildLivePath(img: RectF) {
        drawPath.reset()
        if (strokePoints.isEmpty() || img.width() <= 0f) return
        var lx = img.left + strokePoints[0].x * img.width()
        var ly = img.top + strokePoints[0].y * img.height()
        drawPath.moveTo(lx, ly)
        if (strokePoints.size == 1) {
            drawPath.lineTo(lx + 0.1f, ly + 0.1f)
            return
        }
        for (i in 1 until strokePoints.size) {
            val cx = img.left + strokePoints[i].x * img.width()
            val cy = img.top + strokePoints[i].y * img.height()
            val mx = (lx + cx) / 2f
            val my = (ly + cy) / 2f
            drawPath.quadTo(lx, ly, mx, my)
            lx = cx
            ly = cy
        }
        drawPath.lineTo(lx, ly)
    }

    /** 马赛克实时预览用的缩略位图（整屏大小 / 格子大小） */
    private fun ensureMosaicSmall(bmp: Bitmap, img: RectF): Bitmap? {
        if (!mosaicSmallDirty) mosaicSmall?.let { return it }
        if (width <= 0 || height <= 0 || img.width() <= 0f) return null
        return try {
            val blockPx = max(dpfLocal(3f), mosaicBlock * img.width())
            val sw = max(1, (width / blockPx).toInt())
            val sh = max(1, (height / blockPx).toInt())
            val small = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            Canvas(small).drawBitmap(
                bmp, null, RectF(0f, 0f, sw.toFloat(), sh.toFloat()),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
            mosaicSmall?.recycle()
            mosaicSmall = small
            mosaicSmallDirty = false
            small
        } catch (_: Throwable) {
            null
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        mosaicSmallDirty = true
        // 面板高度变化会改变画布尺寸，裁剪框必须跟着重新落到图片内，
        // 否则会残留一个跑出图片的框，下一拖动就崩。
        if (mode == MODE_CROP) resetCrop()
    }

    private fun textSizeInView(): Float {
        val img = imageBounds()
        return max(dpfLocal(10f), textSize * img.height())
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (bitmap == null) return false
        // 双指手势优先交给缩放检测器；单指行为完全照旧
        scaleDetector.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            // 第二根手指落下 = 要缩放，不是要画画
            abortStroke()
            textDragging = false
            handle = HANDLE_NONE
        }
        if (scaleDetector.isInProgress && ev.actionMasked == MotionEvent.ACTION_MOVE) return true

        if (!isTransformed()) return handleTouch(ev)
        // 有缩放时先把触摸点换算回未缩放的画布坐标，下游的裁剪/涂鸦算法一行都不用改
        buildTransform().invert(inverseMatrix)
        val mapped = MotionEvent.obtain(ev)
        mapped.transform(inverseMatrix)
        val r = handleTouch(mapped)
        mapped.recycle()
        return r
    }

    private fun handleTouch(ev: MotionEvent): Boolean {
        val x = ev.x
        val y = ev.y
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                lastX = x
                lastY = y
                when (mode) {
                    MODE_CROP -> {
                        handle = hitHandle(x, y)
                        cropStart.set(cropRect)
                    }
                    MODE_DRAW, MODE_MOSAIC -> startStroke(x, y)
                    MODE_TEXT -> {
                        if (pendingText != null) {
                            val img = imageBounds()
                            val px = img.left + pendingTextPos.x * img.width()
                            val py = img.top + pendingTextPos.y * img.height()
                            if (abs(x - px) < img.width() * 0.5f && abs(y - py) < img.height() * 0.3f) {
                                textDragging = true
                            }
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    MODE_CROP -> dragCrop(x, y)
                    MODE_DRAW, MODE_MOSAIC -> {
                        // 把系统攒着的中间点也补上，快速划动时线条才跟得住手指
                        for (i in 0 until ev.historySize) {
                            addStrokePoint(ev.getHistoricalX(i), ev.getHistoricalY(i), false)
                        }
                        addStrokePoint(x, y, true)
                    }
                    MODE_TEXT -> if (textDragging) {
                        val img = imageBounds()
                        if (img.width() > 0) {
                            pendingTextPos = PointF(
                                ((x - img.left) / img.width()).coerceIn(0.02f, 0.98f),
                                ((y - img.top) / img.height()).coerceIn(0.02f, 0.98f)
                            )
                            invalidate()
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (mode) {
                    MODE_CROP -> handle = HANDLE_NONE
                    MODE_DRAW, MODE_MOSAIC -> endStroke()
                    MODE_TEXT -> textDragging = false
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun hitHandle(x: Float, y: Float): Int {
        // 放大之后手柄在屏幕上被放大了，命中范围要按反比缩回去，手感才一致
        val tol = dpfLocal(26f) / zoomScale
        if (abs(x - cropRect.left) < tol && abs(y - cropRect.top) < tol) return HANDLE_TL
        if (abs(x - cropRect.right) < tol && abs(y - cropRect.top) < tol) return HANDLE_TR
        if (abs(x - cropRect.left) < tol && abs(y - cropRect.bottom) < tol) return HANDLE_BL
        if (abs(x - cropRect.right) < tol && abs(y - cropRect.bottom) < tol) return HANDLE_BR
        if (cropRect.contains(x, y)) return HANDLE_MOVE
        return HANDLE_NONE
    }

    /** 上下界写反时取中间值，避免 coerceIn 抛「空区间」异常 */
    private fun clampVal(v: Float, a: Float, b: Float): Float =
        if (a <= b) v.coerceIn(a, b) else (a + b) / 2f

    /** 保证裁剪框完整落在图片里，且不小于最小尺寸 */
    private fun clampCropRect(img: RectF) {
        if (img.width() <= 4f || img.height() <= 4f) return
        val minSize = min(img.width(), img.height()) * 0.12f
        val bad = cropRect.width() < minSize || cropRect.height() < minSize ||
            cropRect.left < img.left - 0.5f || cropRect.top < img.top - 0.5f ||
            cropRect.right > img.right + 0.5f || cropRect.bottom > img.bottom + 0.5f
        if (bad) resetCrop()
    }

    private fun dragCrop(x: Float, y: Float) {
        if (handle == HANDLE_NONE) return
        val img = imageBounds()
        if (img.width() <= 0f || img.height() <= 0f) return
        clampCropRect(img)
        val minSize = max(dpfLocal(24f), min(img.width(), img.height()) * 0.12f)
        when (handle) {
            HANDLE_MOVE -> {
                val dx = clampVal(x - lastX, img.left - cropRect.left, img.right - cropRect.right)
                val dy = clampVal(y - lastY, img.top - cropRect.top, img.bottom - cropRect.bottom)
                cropRect.offset(dx, dy)
            }
            HANDLE_TL -> {
                cropRect.left = clampVal(x, img.left, cropRect.right - minSize)
                cropRect.top = clampVal(y, img.top, cropRect.bottom - minSize)
            }
            HANDLE_TR -> {
                cropRect.right = clampVal(x, cropRect.left + minSize, img.right)
                cropRect.top = clampVal(y, img.top, cropRect.bottom - minSize)
            }
            HANDLE_BL -> {
                cropRect.left = clampVal(x, img.left, cropRect.right - minSize)
                cropRect.bottom = clampVal(y, cropRect.top + minSize, img.bottom)
            }
            HANDLE_BR -> {
                cropRect.right = clampVal(x, cropRect.left + minSize, img.right)
                cropRect.bottom = clampVal(y, cropRect.top + minSize, img.bottom)
            }
        }
        if (aspect > 0f) {
            // 锁定比例：以当前宽为准重算高，再整体收进图片范围
            var w = cropRect.width().coerceAtLeast(minSize)
            var h = w / aspect
            if (h > img.height()) {
                h = img.height()
                w = h * aspect
            }
            if (w > img.width()) {
                w = img.width()
                h = w / aspect
            }
            val anchorRight = handle == HANDLE_TL || handle == HANDLE_BL
            val anchorBottom = handle == HANDLE_TL || handle == HANDLE_TR
            val left = clampVal(if (anchorRight) cropRect.right - w else cropRect.left, img.left, img.right - w)
            val top = clampVal(if (anchorBottom) cropRect.bottom - h else cropRect.top, img.top, img.bottom - h)
            cropRect.set(left, top, left + w, top + h)
        }
        lastX = x
        lastY = y
        invalidate()
    }

    private fun startStroke(x: Float, y: Float) {
        val img = imageBounds()
        if (img.width() <= 0f) return
        drawing = true
        strokePoints = ArrayList()
        addStrokePoint(x, y, true)
    }

    /** 丢弃当前这一笔：双指缩放打断时用，不提交、不留痕 */
    private fun abortStroke() {
        if (!drawing) return
        drawing = false
        strokePoints = ArrayList()
        drawPath.reset()
        invalidate()
    }

    private fun addStrokePoint(x: Float, y: Float, redraw: Boolean) {
        val img = imageBounds()
        if (img.width() <= 0f) return
        val nx = ((x - img.left) / img.width()).coerceIn(0f, 1f)
        val ny = ((y - img.top) / img.height()).coerceIn(0f, 1f)
        strokePoints.add(PointF(nx, ny))
        if (redraw) invalidate()
    }

    private fun endStroke() {
        if (!drawing) return
        drawing = false
        if (strokePoints.isNotEmpty()) {
            onStroke?.invoke(ArrayList(strokePoints), mosaic)
        }
        strokePoints = ArrayList()
        drawPath.reset()
        invalidate()
    }
}
