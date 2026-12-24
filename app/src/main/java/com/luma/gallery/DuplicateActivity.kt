package com.luma.gallery

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.luma.gallery.data.DuplicateGroup
import com.luma.gallery.data.DuplicateSession
import com.luma.gallery.data.DuplicateStore
import com.luma.gallery.model.formatSize
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.pillButton
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView

class DuplicateActivity : GalleryActivity() {

    private lateinit var list: RecyclerView
    private lateinit var summary: TextView
    private lateinit var emptyView: LinearLayout
    private lateinit var adapter: GroupAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        DuplicateSession.refreshCover()
        // 顺手把落盘结果也更新一下：只剩一张的组不该再留在文件里
        DuplicateStore.save(this, DuplicateSession.groups)
        render()
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Palette.BG)
        setContentView(root)
        topSpacer = View(this)
        root.addView(topSpacer, LinearLayout.LayoutParams(-1, 0))
        installInsets(root) { top, _ ->
            topSpacer.layoutParams = LinearLayout.LayoutParams(-1, top)
        }

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(dpf(6f), dpf(6f), dpf(16f), dpf(8f))
        val back = iconView(R.drawable.ic_back, 20f, Palette.TEXT)
        back.background = rippleBg(Color.TRANSPARENT, dpf(20f), Palette.PRESS)
        head.addView(back, LinearLayout.LayoutParams(dpf(42f), dpf(42f)))
        back.setOnClickListener { finish() }

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dpf(6f), 0, 0, 0)
        col.addView(textView("相似项", 21f, Palette.TEXT, true))
        summary = textView("", 11.5f, Palette.TEXT_FAINT)
        summary.setPadding(0, dpf(2f), 0, 0)
        col.addView(summary)
        head.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

        val hint = textView("勾选后删除", 11f, Palette.TEXT_FAINT)
        head.addView(hint)
        root.addView(head, LinearLayout.LayoutParams(-1, -2))

        val content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        list = RecyclerView(this)
        list.layoutManager = LinearLayoutManager(this)
        list.setPadding(dpf(14f), dpf(2f), dpf(14f), dpf(24f))
        list.clipToPadding = false
        list.itemAnimator = null
        adapter = GroupAdapter { group ->
            val index = DuplicateSession.groups.indexOfFirst { it.key == group.key }
            CompareActivity.open(this, index.coerceAtLeast(0))
        }
        list.adapter = adapter
        list.overScrollMode = View.OVER_SCROLL_NEVER
        content.addView(list, FrameLayout.LayoutParams(-1, -1))

        emptyView = LinearLayout(this)
        emptyView.orientation = LinearLayout.VERTICAL
        emptyView.gravity = Gravity.CENTER
        emptyView.setPadding(dpf(36f), 0, dpf(36f), dpf(80f))
        val icon = ImageView(this)
        icon.setImageResource(R.drawable.ic_check)
        icon.setColorFilter(Palette.ACCENT2)
        emptyView.addView(icon, LinearLayout.LayoutParams(dpf(48f), dpf(48f)))
        val t = textView("全部整洁了", 17f, Palette.TEXT, true)
        t.gravity = Gravity.CENTER
        val tlp = LinearLayout.LayoutParams(-1, -2)
        tlp.topMargin = dpf(14f)
        emptyView.addView(t, tlp)
        val d = textView("没有发现相似的照片或视频", 13f, Palette.TEXT_FAINT)
        d.gravity = Gravity.CENTER
        val dlp = LinearLayout.LayoutParams(-1, -2)
        dlp.topMargin = dpf(6f)
        emptyView.addView(d, dlp)
        val done = pillButton("返回", Palette.SURFACE_HI, Palette.TEXT, 14f, 26f, 11f)
        val elp = LinearLayout.LayoutParams(-2, -2)
        elp.topMargin = dpf(24f)
        elp.gravity = Gravity.CENTER_HORIZONTAL
        emptyView.addView(done, elp)
        done.setOnClickListener { finish() }
        emptyView.visibility = View.GONE
        content.addView(emptyView, FrameLayout.LayoutParams(-1, -1))
    }

    private lateinit var topSpacer: View

    private fun render() {
        val groups = DuplicateSession.groups
        summary.text = if (groups.isEmpty()) "没有待处理的相似项"
        else "${groups.size} 组 · 共 ${DuplicateSession.totalCount()} 个文件 · 可释放 ${DuplicateSession.reclaimText()}"
        adapter.submit(groups)
        list.visibility = if (groups.isEmpty()) View.GONE else View.VISIBLE
        emptyView.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        render()
    }

    private class GroupAdapter(val onClick: (DuplicateGroup) -> Unit) :
        RecyclerView.Adapter<GroupAdapter.Holder>() {

        private val items = ArrayList<DuplicateGroup>()

        fun submit(groups: List<DuplicateGroup>) {
            items.clear()
            items.addAll(groups)
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val card = LinearLayout(ctx)
            card.orientation = LinearLayout.VERTICAL
            card.background = roundedDrawable(Palette.SURFACE, ctx.dpf(18f))
            card.setPadding(ctx.dpf(12f), ctx.dpf(12f), ctx.dpf(12f), ctx.dpf(12f))
            val lp = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = ctx.dpf(12f)
            card.layoutParams = lp
            return Holder(card)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(items[position], onClick)
        }

        class Holder(val card: LinearLayout) : RecyclerView.ViewHolder(card) {
            fun bind(group: DuplicateGroup, onClick: (DuplicateGroup) -> Unit) {
                val ctx = card.context
                card.removeAllViews()

                val top = LinearLayout(ctx)
                top.orientation = LinearLayout.HORIZONTAL
                card.addView(top, LinearLayout.LayoutParams(-1, -2))

                val thumbs = LinearLayout(ctx)
                thumbs.orientation = LinearLayout.HORIZONTAL
                val size = ctx.dpf(56f)
                group.items.take(3).forEachIndexed { index, media ->
                    val wrap = FrameLayout(ctx)
                    wrap.background = roundedDrawable(Palette.SURFACE_HI, ctx.dpf(9f))
                    wrap.clipToOutline = true
                    val iv = ImageView(ctx)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    wrap.addView(iv, FrameLayout.LayoutParams(-1, -1))
                    ThumbLoader.request(media, size, iv)
                    val lp = LinearLayout.LayoutParams(size, size)
                    lp.rightMargin = ctx.dpf(6f)
                    thumbs.addView(wrap, lp)
                }
                top.addView(thumbs, LinearLayout.LayoutParams(-2, -2))

                val texts = LinearLayout(ctx)
                texts.orientation = LinearLayout.VERTICAL
                texts.setPadding(ctx.dpf(10f), 0, 0, 0)
                val title = ctx.textView("${group.items.size} 个相似文件", 14.5f, Palette.TEXT, true)
                texts.addView(title)
                val sub = ctx.textView("可释放 ${formatSize(group.reclaimable)}", 12f, Palette.ACCENT2)
                val slp = LinearLayout.LayoutParams(-2, -2)
                slp.topMargin = ctx.dpf(4f)
                texts.addView(sub, slp)
                top.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))

                val chevron = ImageView(ctx)
                chevron.setImageResource(R.drawable.ic_chevron_right)
                chevron.setColorFilter(Palette.TEXT_FAINT)
                top.addView(chevron, LinearLayout.LayoutParams(ctx.dpf(20f), ctx.dpf(20f)))

                val action = ctx.textView("对比并清理  ›", 12.5f, Palette.ACCENT, true)
                action.setPadding(0, ctx.dpf(10f), 0, 0)
                card.addView(action)

                card.setOnClickListener { onClick(group) }
            }
        }
    }
}
