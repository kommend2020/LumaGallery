package com.luma.gallery.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * 右侧「时间轴」快速定位条。
 *
 * 只在按时间排序时出现：一条竖向轨道 + 月份刻度 + 可拖动的滑块，
 * 按住上下滑，左侧浮出当前月份，松手直接落到那个月的位置。
 *
 * 版面上它**独占屏幕右侧的一条竖带**（[railWidthDp]），网格会为它让出这段宽度，
 * 所以轨道永远不会压在缩略图上；浮出的月份气泡则画在这条竖带的左侧空白里，
 * 依赖父容器 `clipChildren = false` 才能越界绘制。
 *
 * 为什么不用 RecyclerView 自带的 FastScroller：
 * 它按「总行数」等比映射，照片多的时候手指动 1 像素跨好几屏，落点全凭运气；
 * 这里按**月份**映射，刻度数量和列表里的分组标题一一对应，拖到哪个月就是哪个月。
 */
class TimelineBar(context: Context) : View(context) {

    companion object {
        /** 这条竖带占的宽度（dp）。布局层用它给网格让位，改这里两边一起变 */
        const val railWidthDp = 26f

        /** 轨道与网格之间的呼吸距离 */
        const val railGapDp = 6f
    }

    class Mark(val label: String, val position: Int)

    private var marks: List<Mark> = emptyList()
    private var active = 0
    private var dragging = false

    /** 轨道中心相对本 View 左侧的位置：整条竖带水平居中，离屏幕边缘留一点气 */
    private val cx: Float get() = width / 2f

    private val padTop = context.dpf(30f).toFloat()
    private val padBottom = context.dpf(104f).toFloat()

    /** 轨道本身：2.6dp 的圆头竖线，用竖向渐变让两端淡出，不会突然截断 */
    private val trackW = context.dpf(2.6f).toFloat()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** 刻度：轨道左侧的短横线，越靠近当前月份越实 */
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dpf(1.8f).toFloat()
        color = Palette.TEXT_FAINT
    }

    /** 滑块外圈的一点柔和光晕，让它在浅色内容上也能被看见 */
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.ACCENT
        alpha = 46
    }

    /** 滑块本体：一枚圆角药丸，骑在轨道正中（以前是一个偏了 1.2dp 的圆点） */
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.ACCENT
    }

    /** 药丸中间的一道细高光，让它不像一块纯色贴片 */
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x59FFFFFF
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dpf(1.2f).toFloat()
    }

    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF21A1A22.toInt()
    }
    private val bubbleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpf(1f).toFloat()
        color = 0x33FFFFFF
    }
    private val bubbleText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF5F4F8.toInt()
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val rect = RectF()
    private var trackShader: LinearGradient? = null
    private var shaderHeight = 0

    /** 跳转回调：参数是 adapter 里的行位置 */
    var onSeek: ((Int) -> Unit)? = null

    init {
        isClickable = true
        contentDescription = "时间轴，按月份快速定位"
        visibility = GONE
    }

    fun setMarks(list: List<Mark>) {
        marks = list
        if (marks.size < 2) {
            visibility = GONE
            return
        }
        visibility = VISIBLE
        if (active !in marks.indices) active = marks.size - 1
        invalidate()
    }

    /** 列表滚动时同步滑块位置（[position] 是当前第一行可见项） */
    fun setActivePosition(position: Int) {
        if (marks.isEmpty()) return
        var idx = 0
        for (i in marks.indices) if (marks[i].position <= position) idx = i else break
        if (idx != active) {
            active = idx
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(context.dpf(railWidthDp), MeasureSpec.EXACTLY),
            heightMeasureSpec
        )
    }

    private fun topY(): Float = padTop
    private fun bottomY(): Float = (height - padBottom).coerceAtLeast(topY() + 1f)

    private fun yOf(index: Int): Float {
        if (marks.size <= 1) return topY()
        val t = index.toFloat() / (marks.size - 1)
        return topY() + (bottomY() - topY()) * t
    }

    private fun indexAt(y: Float): Int {
        if (marks.size <= 1) return 0
        val t = ((y - topY()) / (bottomY() - topY())).coerceIn(0f, 1f)
        return (t * (marks.size - 1)).roundToInt()
    }

    private fun ensureShader(top: Float, bottom: Float) {
        val h = (bottom - top).toInt()
        if (trackShader != null && h == shaderHeight) return
        val solid = Palette.STROKE
        val a = android.graphics.Color.alpha(solid)
        val faded = (solid and 0x00FFFFFF) or (a / 4 shl 24)
        val full = (solid and 0x00FFFFFF) or (a shl 24)
        trackShader = LinearGradient(
            0f, top, 0f, bottom,
            intArrayOf(faded, full, full, faded),
            floatArrayOf(0f, 0.10f, 0.90f, 1f),
            Shader.TileMode.CLAMP
        )
        shaderHeight = h
    }

    override fun onDraw(canvas: Canvas) {
        if (marks.size < 2) return
        val center = cx
        val top = topY()
        val bottom = bottomY()
        ensureShader(top, bottom)

        // ---- 轨道 ----
        trackPaint.shader = trackShader
        rect.set(center - trackW / 2f, top, center + trackW / 2f, bottom)
        canvas.drawRoundRect(rect, trackW / 2f, trackW / 2f, trackPaint)
        trackPaint.shader = null

        // ---- 刻度 ----
        val step = if (marks.size > 30) marks.size / 30 + 1 else 1
        val tickLong = context.dpf(5.5f).toFloat()
        val tickShort = context.dpf(3.5f).toFloat()
        for (i in marks.indices step step) {
            if (i == active) continue
            val y = yOf(i)
            val dist = kotlin.math.abs(i - active)
            tickPaint.alpha = when {
                dragging -> 190
                dist <= 2 -> 130
                else -> 70
            }
            val len = if (i == 0 || i == marks.lastIndex) tickLong else tickShort
            canvas.drawLine(center - trackW / 2f - len, y, center - trackW / 2f - 1f, y, tickPaint)
        }

        // ---- 滑块 ----
        val ay = yOf(active)
        val thumbH = if (dragging) context.dpf(22f).toFloat() else context.dpf(17f).toFloat()
        val thumbW = if (dragging) context.dpf(9f).toFloat() else context.dpf(7.5f).toFloat()

        haloPaint.alpha = if (dragging) 62 else 40
        canvas.drawCircle(center, ay, context.dpf(10f).toFloat(), haloPaint)

        thumbPaint.alpha = if (dragging) 255 else 235
        rect.set(center - thumbW / 2f, ay - thumbH / 2f, center + thumbW / 2f, ay + thumbH / 2f)
        canvas.drawRoundRect(rect, thumbW / 2f, thumbW / 2f, thumbPaint)

        // 药丸中间一道细高光，让它不像一块纯色贴片
        canvas.drawLine(
            center, ay - thumbH / 2f + context.dpf(3.5f).toFloat(),
            center, ay + thumbH / 2f - context.dpf(3.5f).toFloat(),
            glintPaint
        )

        if (dragging) drawBubble(canvas, marks[active].label, ay)
    }

    /**
     * 月份气泡：画在竖带左侧的空档里，宽度按文字实际测量。
     *
     * 以前把气泡限制在 34dp 宽的 View 内部，`left` 被夹到 4dp，
     * “2026年12月”只剩下一两个数字能看见——这就是要修的根因。
     */
    private fun drawBubble(canvas: Canvas, label: String, y: Float) {
        bubbleText.textSize = context.spf(12.5f)
        val padH = context.dpf(13f).toFloat()
        val bw = bubbleText.measureText(label) + padH * 2
        val bh = context.dpf(32f).toFloat()
        val gap = context.dpf(8f).toFloat()

        val right = -gap
        // 竖带左侧到屏幕左边缘之间的全部空间：本 View 右对齐贴在父容器右边，
        // 所以父容器宽度减去自身宽度，就是本 View 左边在屏幕上的位置
        val parentWidth = (parent as? View)?.width ?: (width + context.dpf(360f))
        val screenLeft = -(parentWidth - width).toFloat()
        val left = (right - bw).coerceAtLeast(screenLeft + context.dpf(10f).toFloat())

        val cy = y.coerceIn(
            bh / 2f + context.dpf(4f).toFloat(),
            height - bh / 2f - context.dpf(4f).toFloat()
        )
        rect.set(left, cy - bh / 2f, right, cy + bh / 2f)
        canvas.drawRoundRect(rect, bh / 2f - context.dpf(2f).toFloat(), bh / 2f - context.dpf(2f).toFloat(), bubblePaint)
        canvas.drawRoundRect(rect, bh / 2f - context.dpf(2f).toFloat(), bh / 2f - context.dpf(2f).toFloat(), bubbleStroke)
        val baseline = cy - (bubbleText.descent() + bubbleText.ascent()) / 2
        canvas.drawText(label, (left + right) / 2, baseline, bubbleText)
    }


    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (marks.size < 2) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                seekTo(indexAt(ev.y))
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                seekTo(indexAt(ev.y))
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun seekTo(index: Int) {
        val i = index.coerceIn(0, marks.size - 1)
        if (i == active) return
        active = i
        onSeek?.invoke(marks[i].position)
    }

    /** 当前月份，供无障碍朗读与调试使用 */
    fun activeLabel(): String? = marks.getOrNull(active)?.label
}
