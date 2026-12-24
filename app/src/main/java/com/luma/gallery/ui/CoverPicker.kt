package com.luma.gallery.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.luma.gallery.R
import com.luma.gallery.model.MediaItem

/**
 * 相册封面选择器：从相册里挑一张图当封面。
 * 只记录 mediaId，不复制文件；照片被删掉时相册会自动退回「第一张」。
 */
object CoverPicker {

    fun show(
        activity: Activity,
        title: String,
        items: List<MediaItem>,
        currentId: Long,
        onPick: (MediaItem) -> Unit
    ) {
        if (items.isEmpty()) return
        val dialog = Dialog(activity, R.style.Theme_Luma_Sheet)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val col = LinearLayout(activity)
        col.orientation = LinearLayout.VERTICAL
        col.background = roundedDrawable(Palette.SURFACE, activity.dpf(20f))

        val handle = View(activity)
        handle.background = roundedDrawable(Palette.PILL, activity.dpf(99f))
        val hlp = LinearLayout.LayoutParams(activity.dpf(36f), activity.dpf(4f))
        hlp.gravity = Gravity.CENTER_HORIZONTAL
        hlp.topMargin = activity.dpf(8f)
        col.addView(handle, hlp)

        val head = LinearLayout(activity)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(activity.dpf(20f), activity.dpf(12f), activity.dpf(10f), activity.dpf(2f))
        head.addView(
            activity.textView(title, 16.5f, Palette.TEXT, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        val close = activity.iconView(R.drawable.ic_close, 15f, Palette.TEXT_DIM)
        close.background = activity.rippleBg(Color.TRANSPARENT, activity.dpf(16f), Palette.PRESS)
        close.setPadding(activity.dpf(8f), activity.dpf(8f), activity.dpf(8f), activity.dpf(8f))
        head.addView(close, LinearLayout.LayoutParams(activity.dpf(32f), activity.dpf(32f)))
        col.addView(head)

        val hint = activity.textView(
            "点一张图片作为封面 · 共 ${items.size} 项", 11.5f, Palette.TEXT_FAINT
        )
        hint.setPadding(activity.dpf(20f), activity.dpf(4f), activity.dpf(20f), activity.dpf(10f))
        col.addView(hint)

        val recycler = RecyclerView(activity)
        recycler.setPadding(0, 0, 0, 0)
        recycler.clipToPadding = false
        val gridHeight = (activity.resources.displayMetrics.heightPixels * 0.52f).toInt()
        col.addView(recycler, LinearLayout.LayoutParams(-1, gridHeight))

        val span = 4
        val adapter = MediaGridAdapter(activity, object : MediaActions {
            override fun onOpen(item: MediaItem, position: Int) {
                dialog.dismiss()
                onPick(item)
            }

            override fun onLongPress(item: MediaItem) = Unit
            override fun onToggleSelect(item: MediaItem) = Unit
        })
        adapter.showHeaders = false
        adapter.spanCount = span
        recycler.layoutManager = GridLayoutManager(activity, span)
        recycler.adapter = adapter
        adapter.submit(items)

        recycler.post {
            val w = recycler.width
            if (w > 0 && adapter.cellSize != w / span) {
                adapter.cellSize = w / span
                adapter.notifyDataSetChanged()
            }
            if (currentId != 0L) {
                val index = items.indexOfFirst { it.id == currentId }
                if (index >= 0) {
                    (recycler.layoutManager as? GridLayoutManager)
                        ?.scrollToPositionWithOffset(index, 0)
                }
            }
        }

        close.setOnClickListener { dialog.dismiss() }

        dialog.setContentView(col)
        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
            w.attributes?.dimAmount = 0.5f
        }
        dialog.show()
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }
}
