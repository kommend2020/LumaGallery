package com.luma.gallery.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageView
import androidx.recyclerview.widget.RecyclerView
import com.luma.gallery.R
import com.luma.gallery.data.DirRef
import com.luma.gallery.model.MediaItem

/**
 * 「按文件夹结构」浏览：一屏里先列子文件夹，再列当前文件夹自己的照片视频。
 * 点文件夹下钻一层，返回键上跳一层，和文件管理器一样。
 */
class DirBrowserAdapter(
    private val ctx: Context,
    private val actions: MediaActions,
    private val onOpenDir: (DirRef) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class Row {
        class Dir(val ref: DirRef) : Row()
        class Media(val item: MediaItem) : Row()
    }

    private var rows: List<Row> = emptyList()
    var dirCellWidth = 0
    var mediaCellSize = 0
    private val gap = ctx.dpf(3f)

    fun submit(dirs: List<DirRef>, medias: List<MediaItem>) {
        val out = ArrayList<Row>(dirs.size + medias.size)
        dirs.forEach { out.add(Row.Dir(it)) }
        medias.forEach { out.add(Row.Media(it)) }
        rows = out
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    // 越界时当普通媒体格：预取任务可能拿旧 position 来问
    override fun getItemViewType(position: Int): Int =
        if (rows.getOrNull(position) is Row.Dir) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        if (viewType == 0) DirHolder(DirCell(ctx)) else MediaHolder(MediaCell(ctx, gap))

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows.getOrNull(position)) {
            is Row.Dir -> {
                val cell = (holder as DirHolder).cell
                cell.bind(row.ref, dirCellWidth)
                cell.setOnClickListener { onOpenDir(row.ref) }
            }

            is Row.Media -> {
                val cell = (holder as MediaHolder).cell
                cell.bind(row.item, mediaCellSize, false, false, 12f)
                cell.setOnClickListener { actions.onOpen(row.item, position) }
                cell.setOnLongClickListener {
                    actions.onLongPress(row.item)
                    true
                }
            }

            null -> Unit
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is MediaHolder) holder.cell.reset()
    }

    class DirHolder(val cell: DirCell) : RecyclerView.ViewHolder(cell)
    class MediaHolder(val cell: MediaCell) : RecyclerView.ViewHolder(cell)
}

/** 文件夹格子：方形封面 + 底部渐变 + 名称与数量 */
class DirCell(context: Context) : SquareFrame(context) {

    private val img = AppCompatImageView(context)
    private val nameView: TextView
    private val countView: TextView

    init {
        background = roundedDrawable(Palette.SURFACE_HI, context.dpf(12f))
        clipToOutline = true
        img.scaleType = ImageView.ScaleType.CENTER_CROP
        img.setBackgroundColor(Palette.SURFACE_HI)
        addView(img, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val scrim = View(context)
        scrim.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x00000000, 0x9E000000.toInt())
        )
        addView(
            scrim,
            LayoutParams(LayoutParams.MATCH_PARENT, context.dpf(58f)).also {
                it.gravity = Gravity.BOTTOM
            }
        )

        val col = LinearLayout(context)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(context.dpf(9f), 0, context.dpf(9f), context.dpf(7f))
        nameView = context.textView("", 12.5f, Color.WHITE, true)
        nameView.maxLines = 1
        nameView.ellipsize = TextUtils.TruncateAt.END
        countView = context.textView("", 10f, 0xBFFFFFFF.toInt())
        countView.setPadding(0, context.dpf(1f), 0, 0)
        col.addView(nameView)
        col.addView(countView)
        addView(
            col,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).also {
                it.gravity = Gravity.BOTTOM
            }
        )
        // 整个方块就是内容，直接缩自己
        tapFeedback(0.96f)
    }

    /**
     * 正方形由 [SquareFrame] 的 onMeasure 保证（高度 = 实际宽度）；
     * 这里只保证宽度铺满一列。以前用「上一次算好的像素值」当高度，
     * 那份值还没刷新时格子就会被压扁，进出目录后才恢复。
     */
    fun bind(ref: DirRef, width: Int) {
        val w = if (width > 0) width else context.dpf(120f)
        val lp = layoutParams as? RecyclerView.LayoutParams
        if (lp != null && lp.height != RecyclerView.LayoutParams.WRAP_CONTENT) {
            lp.height = RecyclerView.LayoutParams.WRAP_CONTENT
            lp.width = RecyclerView.LayoutParams.MATCH_PARENT
            layoutParams = lp
        }
        nameView.text = ref.name
        countView.text = if (ref.countDirect > 0 && ref.countDirect != ref.countDeep) {
            "${ref.countDeep} 项 · ${ref.countDirect} 项在这里"
        } else {
            "${ref.countDeep} 项"
        }
        val cover = ref.cover
        if (cover != null) {
            ThumbLoader.request(cover, w, img)
        } else {
            img.setImageResource(R.drawable.ic_folder)
            img.setColorFilter(Palette.TEXT_FAINT)
        }
    }
}
