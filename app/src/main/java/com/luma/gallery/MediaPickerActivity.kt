package com.luma.gallery

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.luma.gallery.model.MediaItem
import com.luma.gallery.ui.MediaActions
import com.luma.gallery.ui.MediaGridAdapter
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.pillButton
import com.luma.gallery.ui.textView

/** 多选照片/视频放进私密文件夹（只记引用，不复制文件） */
class MediaPickerActivity : GalleryActivity(), MediaActions {

    companion object {
        const val EXTRA_IDS = "ids"
    }

    private val selected = LinkedHashSet<Long>()
    private lateinit var adapter: MediaGridAdapter
    private lateinit var recycler: RecyclerView
    private lateinit var doneBtn: android.widget.TextView
    private var items: List<MediaItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        items = repo.visibleItems.sortedByDescending { it.sortTime }
        buildUi()
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Palette.BG)
        setContentView(root)

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(dpf(16f), dpf(10f), dpf(16f), dpf(10f))
        val cancel = textView("取消", 14f, Palette.TEXT_DIM, true)
        cancel.setPadding(dpf(4f), dpf(8f), dpf(12f), dpf(8f))
        cancel.setOnClickListener { finish() }
        head.addView(cancel)

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dpf(8f), 0, 0, 0)
        val title = textView("选择照片或视频", 16.5f, Palette.TEXT, true)
        col.addView(title)
        val sub = textView("选中后会移入私密文件夹，其他地方不再显示", 11f, Palette.TEXT_FAINT)
        sub.setPadding(0, dpf(2f), 0, 0)
        col.addView(sub)
        head.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(head, LinearLayout.LayoutParams(-1, -2))

        val content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        recycler = RecyclerView(this)
        recycler.setPadding(dpf(5f), dpf(2f), dpf(5f), dpf(90f))
        recycler.clipToPadding = false
        recycler.itemAnimator = null
        recycler.layoutManager = GridLayoutManager(this, 3)
        adapter = MediaGridAdapter(this, this)
        adapter.showHeaders = false
        adapter.spanCount = 3
        recycler.adapter = adapter
        content.addView(recycler, FrameLayout.LayoutParams(-1, -1))

        val done = pillButton("移入私密文件夹", Palette.ACCENT, Color.WHITE, 14.5f, 26f, 12f)
        val dlp = FrameLayout.LayoutParams(-1, -2)
        dlp.gravity = Gravity.BOTTOM
        dlp.setMargins(dpf(16f), 0, dpf(16f), dpf(16f))
        content.addView(done, dlp)
        doneBtn = done
        done.setOnClickListener { confirm() }

        recycler.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val w = r - l - recycler.paddingLeft - recycler.paddingRight
            if (w > 0) {
                val cell = w / 3
                if (adapter.cellSize != cell) {
                    adapter.cellSize = cell
                    adapter.notifyDataSetChanged()
                }
            }
        }

        installInsets(root) { top, bottom ->
            root.setPadding(dpf(0f), top, 0, 0)
            dlp.bottomMargin = bottom + dpf(12f)
        }

        submit()
    }

    private fun submit() {
        adapter.selectionMode = true
        adapter.selectedIds = selected.toSet()
        adapter.submit(items)
        updateBar()
    }

    private fun updateBar() {
        doneBtn.text = if (selected.isEmpty()) "移入私密文件夹" else "移入私密文件夹 (${selected.size})"
        doneBtn.alpha = if (selected.isEmpty()) 0.5f else 1f
    }

    private fun confirm() {
        if (selected.isEmpty()) {
            toast("先选择内容")
            return
        }
        setResult(RESULT_OK, Intent().putExtra(EXTRA_IDS, selected.toLongArray()))
        finish()
    }

    override fun onOpen(item: MediaItem, position: Int) {
        toggle(item)
    }

    override fun onLongPress(item: MediaItem) {
        toggle(item)
    }

    override fun onToggleSelect(item: MediaItem) {
        toggle(item)
    }

    private fun toggle(item: MediaItem) {
        if (selected.contains(item.id)) selected.remove(item.id) else selected.add(item.id)
        adapter.selectionMode = true
        adapter.selectedIds = selected.toSet()
        adapter.notifyDataSetChanged()
        updateBar()
    }

    override fun onBackPressed() {
        if (selected.isNotEmpty()) {
            selected.clear()
            submit()
            return
        }
        super.onBackPressed()
    }
}
