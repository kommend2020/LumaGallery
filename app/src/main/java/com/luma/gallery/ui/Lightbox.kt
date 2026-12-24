package com.luma.gallery.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.viewpager2.widget.ViewPager2
import com.luma.gallery.R
import com.luma.gallery.ViewerAdapter
import com.luma.gallery.model.MediaItem

/**
 * 全屏大图查看：可双指缩放 / 双击放大，左右滑动看同一组里的其它文件。
 * 用于重复项对比时「看不太清楚」的场景，也复用在其它需要看原图的地方。
 */
object Lightbox {

    fun show(activity: Activity, items: List<MediaItem>, index: Int) {
        if (items.isEmpty()) return
        val dialog = Dialog(activity, R.style.Theme_Luma_Sheet)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = FrameLayout(activity)
        root.setBackgroundColor(Color.BLACK)

        val pager = ViewPager2(activity)
        pager.orientation = ViewPager2.ORIENTATION_HORIZONTAL
        pager.offscreenPageLimit = 1
        val start = index.coerceIn(0, items.size - 1)

        val topBar = LinearLayout(activity)
        topBar.orientation = LinearLayout.HORIZONTAL
        topBar.gravity = Gravity.CENTER_VERTICAL
        topBar.setPadding(activity.dpf(8f), activity.dpf(12f), activity.dpf(8f), activity.dpf(12f))
        topBar.background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xD9000000.toInt(), 0x00000000)
        )
        val label = activity.textView("", 12.5f, Color.WHITE, true)
        label.maxLines = 1
        topBar.addView(label, LinearLayout.LayoutParams(0, -2, 1f))

        val close = ImageView(activity)
        close.setImageResource(R.drawable.ic_close)
        close.setColorFilter(Color.WHITE)
        close.background = activity.rippleBg(Color.TRANSPARENT, activity.dpf(99f), 0x33FFFFFF)
        topBar.addView(close, LinearLayout.LayoutParams(activity.dpf(38f), activity.dpf(38f)))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val hint = activity.textView("双指缩放 · 左右滑动查看同组其它文件", 11f, 0x99FFFFFF.toInt())
        hint.gravity = Gravity.CENTER
        hint.setPadding(0, activity.dpf(8f), 0, activity.dpf(18f))
        root.addView(hint, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        var chrome = true
        val adapter = ViewerAdapter(activity, items, onTap = {
            chrome = !chrome
            val target = if (chrome) 1f else 0f
            topBar.animate().alpha(target).setDuration(160).start()
            hint.animate().alpha(target).setDuration(160).start()
        }, hostWindow = { dialog.window })
        adapter.onZoom = { zoomed -> pager.isUserInputEnabled = !zoomed }
        pager.adapter = adapter
        root.addView(pager, FrameLayout.LayoutParams(-1, -1))

        fun syncLabel(position: Int) {
            val item = items.getOrNull(position) ?: return
            label.text = "${position + 1} / ${items.size}  ·  ${item.resolution}  ·  ${item.sizeText}"
        }
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) = syncLabel(position)
        })
        syncLabel(start)

        close.setOnClickListener { dialog.dismiss() }

        dialog.setContentView(root)
        val w = dialog.window
        w?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        w?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w?.setGravity(Gravity.FILL)
        w?.attributes?.dimAmount = 1f
        dialog.setOnShowListener {
            pager.setCurrentItem(start, false)
            pager.post { adapter.setActive(start) }
        }
        dialog.setOnDismissListener { adapter.pauseAll() }
        dialog.show()
        // Dialog 显示后再设一次，避免某些机型被 sheet 主题压成 wrap_content
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root.setOnClickListener { }
        pager.post { pager.setCurrentItem(start, false) }
    }
}
