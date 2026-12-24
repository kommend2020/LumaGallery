package com.luma.gallery.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 时间分组的吸顶标题。
 *
 * 网格里的月份标题本来就是真实的行（跟着内容滚），这里在顶部再画一条同样的，
 * 让用户滚到任何位置都知道「现在看的是哪个月」。下一个标题快贴近时把它顶上去，
 * 切换处不会出现两条标题叠在一起。
 *
 * 只在按时间排序时启用；相册页、目录浏览页由外面关掉。
 *
 * 这里在 `onDrawOver` 里跑，**每一帧都会执行**。所以对外只暴露两个返回基本类型的
 * 回调（行号、字符串），不再返回 `Pair` —— 以前每帧要新建十几个 Pair 对象，
 * 滚动时这些短命对象全落在 GC 上，长列表滑起来就一顿一顿的。
 */
class StickyDateDecoration(private val ctx: Context) : RecyclerView.ItemDecoration() {

    /** 给定行位置，返回该行所属分组的标题行；没有分组返回 -1 */
    var headerAt: ((Int) -> Int)? = null

    /** 给定标题行，返回标题文字 */
    var titleAt: ((Int) -> String)? = null

    var enabled = false

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.BG }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.DIVIDER }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.TEXT_DIM
        isFakeBoldText = true
        // 字号只需要设一次：以前放在 onDrawOver 里，每帧都要读一次 DisplayMetrics
        textSize = ctx.spf(12.5f)
    }

    private val height = ctx.dpf(32f)
    private val padLeft = ctx.dpf(14f)

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        if (!enabled) return
        val lm = parent.layoutManager as? LinearLayoutManager ?: return
        if (parent.childCount == 0) return
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        val headerPos = headerAt?.invoke(first) ?: return
        if (headerPos < 0) return
        val title = titleAt?.invoke(headerPos) ?: return

        // 当前分组的真实标题还露在屏幕里时，让它自己显示，别再叠一条——
        // 真实标题行比吸顶条高（上边距 16dp），硬叠会在下面露出半行重复文字。
        val curView: View? = lm.findViewByPosition(headerPos)
        if (curView != null && curView.top >= 0) return

        // 下一个分组标题一旦进入「标题高度」范围，就把当前这条往上顶
        var offset = 0f
        val nextPos = nextHeaderPosition(parent, first, headerPos)
        if (nextPos != RecyclerView.NO_POSITION) {
            val v: View? = lm.findViewByPosition(nextPos)
            if (v != null && v.top < height) {
                offset = (v.top - height).toFloat().coerceAtMost(0f)
            }
        }

        val top = offset
        c.drawRect(0f, top, parent.width.toFloat(), top + height, bg)
        c.drawRect(0f, top + height - 1f, parent.width.toFloat(), top + height, line)
        val baseline = top + height / 2f - (text.descent() + text.ascent()) / 2f
        c.drawText(title, padLeft.toFloat(), baseline, text)
    }

    /** 找到当前分组之后的第一个标题行：优先问 adapter，问不到就往后扫几行 */
    private fun nextHeaderPosition(parent: RecyclerView, first: Int, current: Int): Int {
        val adapter = parent.adapter ?: return RecyclerView.NO_POSITION
        val at = headerAt ?: return RecyclerView.NO_POSITION
        var p = first + 1
        val end = (first + 12).coerceAtMost(adapter.itemCount - 1)
        while (p <= end) {
            val h = at(p)
            if (h >= 0 && h != current) return h
            p++
        }
        return RecyclerView.NO_POSITION
    }
}
