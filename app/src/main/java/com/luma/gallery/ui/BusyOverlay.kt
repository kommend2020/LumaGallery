package com.luma.gallery.ui

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * 阻塞式进度浮层。
 *
 * 用于那些「后台要跑十几秒、用户看不见就会以为没反应」的操作——
 * 最典型的是 `.nomedia` 开关：写完文件还得等系统重新索引媒体库，
 * 这期间如果用户又点一次开关、或者翻到别的栏目，就会看到前后矛盾的中间状态。
 *
 * 所以这里既显示进度，也**吃掉所有触摸**，操作没结束前什么都点不动。
 * 调用方还要在 onBackPressed 里判断 [BusyOverlay.isShowing]。
 */
class BusyOverlay private constructor(
    private val host: ViewGroup,
    private val scrim: FrameLayout,
    private val titleView: TextView,
    private val labelView: TextView,
    private val bar: ProgressBar,
    private val percentView: TextView
) {

    private var dismissed = false

    companion object {
        @Volatile
        var isShowing: Boolean = false
            private set

        /** 挂到 Activity 的 content 根节点上，盖住整屏 */
        fun show(host: ViewGroup, title: String, initial: String = "准备中…"): BusyOverlay {
            val ctx = host.context

            val scrim = FrameLayout(ctx)
            scrim.setBackgroundColor(0xCC000000.toInt())
            // 吃掉所有触摸：底下的列表、按钮、手势全部失效
            scrim.isClickable = true
            scrim.isFocusable = true
            scrim.setOnTouchListener { _, _ -> true }

            val card = LinearLayout(ctx)
            card.orientation = LinearLayout.VERTICAL
            card.background = roundedDrawable(Palette.SURFACE, ctx.dpf(18f))
            card.setPadding(ctx.dpf(22f), ctx.dpf(20f), ctx.dpf(22f), ctx.dpf(18f))
            scrim.addView(
                card,
                FrameLayout.LayoutParams(ctx.dpf(288f), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            )

            val titleView = ctx.textView(title, 15.5f, Palette.TEXT, true)
            card.addView(titleView)

            val labelView = ctx.textView(initial, 12.5f, Palette.TEXT_DIM)
            labelView.setPadding(0, ctx.dpf(8f), 0, ctx.dpf(14f))
            card.addView(labelView)

            val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal)
            bar.isIndeterminate = true
            bar.max = 100
            bar.progressTintList = android.content.res.ColorStateList.valueOf(Palette.ACCENT)
            bar.indeterminateTintList = android.content.res.ColorStateList.valueOf(Palette.ACCENT)
            card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dpf(4f)))

            val percentView = ctx.textView("", 12f, Palette.TEXT_FAINT)
            percentView.gravity = Gravity.END
            percentView.setPadding(0, ctx.dpf(8f), 0, 0)
            card.addView(percentView)

            val hint = ctx.textView("完成前请不要退出或进行其它操作", 11f, Palette.TEXT_FAINT)
            hint.setPadding(0, ctx.dpf(10f), 0, 0)
            card.addView(hint)

            host.addView(
                scrim,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            scrim.bringToFront()
            isShowing = true
            return BusyOverlay(host, scrim, titleView, labelView, bar, percentView)
        }
    }

    /**
     * 更新进度。[total] <= 0 表示「不知道还要多久」，走不确定进度条。
     * 任何线程都能调。
     */
    fun update(label: String, done: Int = 0, total: Int = 0) {
        host.post {
            if (dismissed) return@post
            labelView.text = label
            if (total > 0) {
                val d = done.coerceIn(0, total)
                if (bar.isIndeterminate) bar.isIndeterminate = false
                bar.max = total
                bar.progress = d
                percentView.text = "${(d * 100) / total}%   $d / $total"
            } else {
                if (!bar.isIndeterminate) bar.isIndeterminate = true
                percentView.text = ""
            }
        }
    }

    fun dismiss() {
        host.post {
            if (dismissed) return@post
            dismissed = true
            runCatching { host.removeView(scrim) }
            isShowing = false
        }
    }
}
