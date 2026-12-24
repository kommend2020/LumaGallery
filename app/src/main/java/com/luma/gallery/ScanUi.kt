package com.luma.gallery

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.luma.gallery.data.ScanManager
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.pillButton
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView
import kotlin.math.min

/** 标题栏右上角的小圆环进度，点开就是扫描进度详情 */
class ScanRingView(context: Context) : View(context) {

    private val strokeWidth = context.dpf(2.6f).toFloat()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        this.strokeWidth = this@ScanRingView.strokeWidth
        // 底环走 Palette：浅色模式下写死的白环等于没画
        color = Palette.STROKE
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        this.strokeWidth = this@ScanRingView.strokeWidth
        color = Palette.ACCENT
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = RectF()
    private var progress = 0
    private var angle = 0f
    private var indeterminate = false
    private val animator = android.animation.ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 1100
        repeatCount = android.animation.ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener {
            angle = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        isClickable = true
    }

    fun setProgress(p: Int) {
        progress = p.coerceIn(0, 100)
        invalidate()
    }

    fun setIndeterminate(value: Boolean) {
        if (indeterminate == value) return
        indeterminate = value
        if (value) animator.start() else {
            animator.cancel()
            angle = 0f
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = min(width, height).toFloat() - strokeWidth
        if (d <= 0) return
        val cx = width / 2f
        val cy = height / 2f
        val r = d / 2f
        canvas.drawCircle(cx, cy, r, trackPaint)
        rect.set(cx - r, cy - r, cx + r, cy + r)
        if (indeterminate) {
            canvas.drawArc(rect, angle, 80f, false, arcPaint)
        } else {
            canvas.drawArc(rect, -90f, 360f * progress / 100f, false, arcPaint)
        }
    }
}

/**
 * 扫描进度详情弹窗：取消 / 后台继续。
 * 状态全部读自 ScanManager，关掉弹窗扫描不受影响。
 */
class ScanDialog(private val activity: Activity) {

    private var dialog: Dialog? = null
    private lateinit var percentText: TextView
    private lateinit var countText: TextView
    private lateinit var fill: View
    private lateinit var track: FrameLayout
    private lateinit var titleText: TextView

    private val listener: () -> Unit = { activity.runOnUiThread { if (isShowing) { refresh() } } }

    val isShowing: Boolean get() = dialog?.isShowing == true

    fun show() {
        if (isShowing) {
            refresh()
            return
        }
        val ctx = activity
        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.background = roundedDrawable(Palette.SURFACE, ctx.dpf(24f))
        card.setPadding(ctx.dpf(24f), ctx.dpf(22f), ctx.dpf(24f), ctx.dpf(16f))

        titleText = ctx.textView("正在查找相似项", 17.5f, Palette.TEXT, true)
        card.addView(titleText)

        percentText = ctx.textView("0%", 38f, Palette.TEXT, true)
        val ptLp = LinearLayout.LayoutParams(-2, -2)
        ptLp.topMargin = ctx.dpf(14f)
        card.addView(percentText, ptLp)

        val sub = ctx.textView(
            "已经转到后台，可以退出应用，扫描会继续", 12f, Palette.TEXT_FAINT
        )
        val sLp = LinearLayout.LayoutParams(-1, -2)
        sLp.topMargin = ctx.dpf(3f)
        card.addView(sub, sLp)

        track = FrameLayout(ctx)
        track.background = roundedDrawable(Palette.STROKE, ctx.dpf(99f))
        val tLp = LinearLayout.LayoutParams(-1, ctx.dpf(6f))
        tLp.topMargin = ctx.dpf(18f)
        card.addView(track, tLp)
        fill = View(ctx)
        fill.background = roundedDrawable(Palette.ACCENT, ctx.dpf(99f))
        track.addView(fill, FrameLayout.LayoutParams(0, -1))

        countText = ctx.textView("准备中…", 12.5f, Palette.TEXT_DIM)
        val cLp = LinearLayout.LayoutParams(-1, -2)
        cLp.topMargin = ctx.dpf(12f)
        card.addView(countText, cLp)

        val actions = LinearLayout(ctx)
        actions.orientation = LinearLayout.HORIZONTAL
        actions.gravity = Gravity.CENTER_VERTICAL
        val aLp = LinearLayout.LayoutParams(-1, -2)
        aLp.topMargin = ctx.dpf(16f)
        card.addView(actions, aLp)

        val cancel = ctx.pillButton("取消扫描", Color.TRANSPARENT, Palette.TEXT_DIM, 14f, 14f, 10f)
        actions.addView(cancel, LinearLayout.LayoutParams(0, -2, 1f))
        val background = ctx.pillButton("后台继续", Palette.ACCENT, Color.WHITE, 14f, 16f, 10f)
        actions.addView(background, LinearLayout.LayoutParams(0, -2, 1f))

        val d = Dialog(ctx, R.style.Theme_Luma_Dialog)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(card)
        d.setCancelable(true)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val width = (ctx.resources.displayMetrics.widthPixels * 0.86f).toInt()
            .coerceAtMost(ctx.dpf(380f))
        d.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        d.window?.setGravity(Gravity.CENTER)
        d.window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        d.window?.attributes?.dimAmount = 0.66f

        d.setOnDismissListener {
            ScanManager.removeListener(listener)
            dialog = null
        }
        dialog = d
        d.show()

        cancel.setOnClickListener {
            ScanManager.cancel()
            ScanService.stop(ctx)
            d.dismiss()
        }
        // 后台继续：只是关掉弹窗，扫描继续在后台跑
        background.setOnClickListener { d.dismiss() }

        ScanManager.addListener(listener)
        refresh()
    }

    fun dismiss() {
        ScanManager.removeListener(listener)
        dialog?.dismiss()
        dialog = null
    }

    private fun refresh() {
        val p = ScanManager.percent
        percentText.text = "$p%"
        titleText.text = if (ScanManager.isRunning) "正在查找相似项" else "扫描已结束"
        countText.text =
            "已检查 ${"%,d".format(ScanManager.done)} / ${"%,d".format(ScanManager.total)}"
        track.post {
            val w = (track.width * p / 100f).toInt()
            val lp = fill.layoutParams
            lp.width = w
            fill.layoutParams = lp
        }
    }
}
