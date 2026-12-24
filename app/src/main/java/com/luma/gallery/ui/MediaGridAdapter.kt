package com.luma.gallery.ui

import android.content.Context
import android.graphics.Color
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
import com.luma.gallery.data.RealVault
import com.luma.gallery.model.MediaItem
import com.luma.gallery.model.formatDayLabel

interface MediaActions {
    fun onOpen(item: MediaItem, position: Int)
    fun onLongPress(item: MediaItem)
    fun onToggleSelect(item: MediaItem)
}

/** 「按文件夹结构」排序时一个目录的摘要信息 */
class FolderInfo(
    val name: String,
    val path: String,
    val count: Int,
    val cover: MediaItem?,
    val bucketId: Long
)

class MediaCell(context: Context, private val gap: Int) : SquareFrame(context) {

    private val card: FrameLayout
    val image: AppCompatImageView
    private val durationText: TextView
    private val sizeText: TextView
    private val playIcon: ImageView
    private val checkWrap: FrameLayout
    private val checkIcon: ImageView
    private val selectionScrim: View

    /** 真隐藏角标（红色眼睛 + 斜线）：放在左下角，和体积/播放图标抢位时优先让给它 */
    private val hideBadge: ImageView

    /**
     * 上一次画的选择态（模式 / 是否选中 / 主题）。
     *
     * 勾选样式靠两个 `GradientDrawable`，每次 bind 都重建一个对象；
     * 滚动时同一个格子会被反复 bind，绝大多数时候状态根本没变。
     * 这里记住上次的状态，只有真的变了才重建。
     */
    private var selKey = -1

    init {
        setPadding(gap / 2, gap / 2, gap / 2, gap / 2)
        card = FrameLayout(context)
        card.background = context.cardDrawable(12f)
        card.clipToOutline = true
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        image = AppCompatImageView(context)
        image.scaleType = ImageView.ScaleType.CENTER_CROP
        image.setBackgroundColor(Palette.SURFACE_HI)
        card.addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        durationText = context.textView("", 10.5f, Color.WHITE, true)
        durationText.setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
        val dlp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        dlp.gravity = Gravity.BOTTOM or Gravity.END
        dlp.setMargins(0, 0, context.dpf(6f), context.dpf(6f))
        card.addView(durationText, dlp)

        // 「按大小」排序时，体积直接压在格子左下角，不用点进详情看
        sizeText = context.textView("", 10.5f, Color.WHITE, true)
        sizeText.setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
        sizeText.visibility = View.GONE
        val slp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        slp.gravity = Gravity.BOTTOM or Gravity.START
        slp.setMargins(context.dpf(6f), 0, 0, context.dpf(6f))
        card.addView(sizeText, slp)

        playIcon = ImageView(context)
        playIcon.setImageResource(R.drawable.ic_play)
        playIcon.setColorFilter(Color.WHITE)
        val plp = LayoutParams(context.dpf(18f), context.dpf(18f))
        plp.gravity = Gravity.BOTTOM or Gravity.START
        plp.setMargins(context.dpf(6f), 0, 0, context.dpf(6f))
        playIcon.alpha = 0.92f
        card.addView(playIcon, plp)

        selectionScrim = View(context)
        selectionScrim.setBackgroundColor(0x66000000)
        selectionScrim.visibility = View.GONE
        card.addView(selectionScrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        /*
         * 真隐藏角标。左下角已有「体积」和「播放」两个角标，三者不可能同时出现：
         * 真隐藏时由它独占这个位置——「这张图别人看不到」比「多大、是不是视频」重要。
         */
        hideBadge = ImageView(context)
        hideBadge.setImageResource(R.drawable.ic_hidden_badge)
        hideBadge.visibility = View.GONE
        hideBadge.contentDescription = "已真隐藏"
        val hlp = LayoutParams(context.dpf(19f), context.dpf(19f))
        hlp.gravity = Gravity.BOTTOM or Gravity.START
        hlp.setMargins(context.dpf(5f), 0, 0, context.dpf(6f))
        card.addView(hideBadge, hlp)

        checkWrap = FrameLayout(context)
        checkWrap.background = roundedDrawable(Color.TRANSPARENT, context.dpf(999f), context.dpf(1.6f), 0xCCFFFFFF.toInt())
        checkIcon = ImageView(context)
        checkIcon.setImageResource(R.drawable.ic_check)
        checkIcon.setColorFilter(Color.WHITE)
        checkWrap.addView(checkIcon, FrameLayout.LayoutParams(context.dpf(13f), context.dpf(13f), Gravity.CENTER))
        checkWrap.visibility = View.GONE
        val clp = LayoutParams(context.dpf(22f), context.dpf(22f))
        clp.gravity = Gravity.TOP or Gravity.END
        clp.setMargins(0, context.dpf(6f), context.dpf(6f), 0)
        card.addView(checkWrap, clp)

        // 按下缩一点点：网格里只在「按住不动」时才缩，滚动擦过不抖（见 tapFeedback）
        tapFeedback(0.965f, card)
    }

    fun bind(
        item: MediaItem,
        size: Int,
        selected: Boolean,
        selectionMode: Boolean,
        textSize: Float,
        showSize: Boolean = false
    ) {
        // 宽度交给 LayoutManager 按「跨度」分配（MATCH_PARENT = 占满自己那一格），
        // 高度再由 SquareFrame 补成正方形。
        //
        // 这里踩过两次坑，都是因为自己写死像素宽度：
        // · 曾经某一帧跨度被算成整行，格子按整行宽度量成正方形 →「一张图占三格」；
        // · 上一版改成钉死「一列宽」，结果列数刚变过（2 列 → 3 列）时，
        //   cellSize 还是上一轮的旧值，宽度比实际列宽大，格子被挤出屏幕。
        // 现在宽度只由 span 决定，两边都不会再出现。
        val lp = layoutParams as? RecyclerView.LayoutParams
        if (lp == null) {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        } else if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            lp.height != ViewGroup.LayoutParams.WRAP_CONTENT
        ) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            layoutParams = lp
        }
        val isVideo = item.isVideo
        val isGif = item.isGif
        // 读屏软件读得出「这是哪张、是照片还是视频」，不再只报「图片」
        image.contentDescription = item.name
        contentDescription = when {
            isVideo -> "视频 ${item.name}"
            isGif -> "动图 ${item.name}"
            else -> "照片 ${item.name}"
        }
        // 动图借这个角标位写「GIF」：列表里光看静止的首帧分不出它是不是会动
        durationText.visibility = if ((isVideo && item.duration > 0) || isGif) View.VISIBLE else View.GONE
        durationText.text = if (isGif) "GIF" else item.durationText
        // 真隐藏：左下角换成红眼角标，体积和播放图标都让位
        val realHidden = item.id in RealVault.sids(context)
        // 体积角标和播放图标都在左下角，同时出现会打架：显示体积时把播放图标让开
        sizeText.visibility = if (!realHidden && showSize && item.size > 0) View.VISIBLE else View.GONE
        if (showSize) sizeText.text = item.sizeText
        playIcon.visibility = if (!realHidden && isVideo && !showSize) View.VISIBLE else View.GONE
        hideBadge.visibility = if (realHidden) View.VISIBLE else View.GONE

        // 尺寸还没算出来时不要留白：按当前实际宽度取图，实在没有就按 120dp 兜底。
        // 以前 size<=0 直接清空图片，那一格看起来就比旁边小一圈。
        val px = when {
            size > 0 -> size
            width > 0 -> width
            else -> getContext().dpf(112f)
        }
        ThumbLoader.request(item, px, image)

        val key = (if (selectionMode) 2 else 0) + (if (selected) 1 else 0) + (if (Palette.dark) 4 else 0)
        if (key != selKey) {
            selKey = key
            if (selectionMode) {
                selectionScrim.visibility = View.VISIBLE
                checkWrap.visibility = View.VISIBLE
                if (selected) {
                    checkWrap.background = roundedDrawable(Palette.ACCENT, context.dpf(999f))
                    checkIcon.visibility = View.VISIBLE
                } else {
                    checkWrap.background = roundedDrawable(0x33000000, context.dpf(999f), context.dpf(1.6f), 0xCCFFFFFF.toInt())
                    checkIcon.visibility = View.GONE
                }
            } else {
                selectionScrim.visibility = View.GONE
                checkWrap.visibility = View.GONE
            }
        }    }

    fun reset() {
        image.setImageDrawable(null)
        image.tag = null
        // 回收时如果正好停在「按下缩了一点」的状态，回来会是个小一号的格子
        card.animate().cancel()
        card.scaleX = 1f
        card.scaleY = 1f
    }
}

class MediaGridAdapter(
    private val ctx: Context,
    private val actions: MediaActions
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class Row {
        class Header(val title: String, val count: Int) : Row()

        /** 「按文件夹结构」排序时的目录分组标题：用里面第一张图当封面 */
        class FolderRow(val info: FolderInfo) : Row()

        class Cell(val item: MediaItem) : Row()
    }

    var spanCount = 3
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    var cellSize = 0
    var showHeaders = true
    var folderSections = false
    var selectionMode = false
    var selectedIds: Set<Long> = emptySet()

    /** 分组标签的含义：按时间分（月/日）还是按名称分（A~Z / # / 汉字首字） */
    var headerMode = HEADER_TIME
    /** 「按大小」排序时在格子左下角标出体积 */
    var showSizeBadge = false

    companion object {
        const val HEADER_TIME = 0
        const val HEADER_NAME = 1
    }

    /** 点目录标题 → 打开这个目录对应的相册 */
    var onOpenFolder: ((bucketId: Long) -> Unit)? = null

    private var rows: List<Row> = emptyList()
    private var items: List<MediaItem> = emptyList()
    private val posOf = HashMap<Long, Int>()

    /** 时间分组的标题行位置与标题（只在按时间 / 按名称分组时非空） */
    private val headerPositions = ArrayList<Int>(32)
    private val headerTitles = ArrayList<String>(32)
    private val gap = ctx.dpf(3f)

    val displayItems: List<MediaItem> get() = items

    fun submit(newItems: List<MediaItem>) {
        /*
         * 内容没变就不重绑。
         *
         * 改个相册名、切一次选择模式、刷新后列表其实一模一样，也会白白来一轮。
         * 这里先用「id + 体积 + 时间 + 分组方式」算个指纹，没变直接返回。
         */
        val sig = signatureOf(newItems)
        if (sig == lastSignature) {
            items = newItems
            return
        }
        lastSignature = sig
        val oldRows = rows
        val newRows = buildRows(newItems)
        items = newItems
        rows = newRows
        posOf.clear()
        newRows.forEachIndexed { index, row -> if (row is Row.Cell) posOf[row.item.id] = index }

        /*
         * 增量通知。
         *
         * `notifyDataSetChanged()` 会把屏幕上所有格子拆了重建一遍：重新设置文字、
         * 重新请求缩略图、重新量一次布局。而「刷新补进来几十条」「真隐藏搬走一批」
         * 这类变化，形态永远是「头尾不变、中间增删」——整屏重建就是一次明显的掉帧。
         * 找一下公共前缀和公共后缀，只通知中间那一段。
         */
        val oldSize = oldRows.size
        val newSize = newRows.size
        var prefix = 0
        val maxPrefix = minOf(oldSize, newSize)
        while (prefix < maxPrefix && rowKey(oldRows[prefix]) == rowKey(newRows[prefix])) prefix++
        var suffix = 0
        val maxSuffix = maxPrefix - prefix
        while (suffix < maxSuffix &&
            rowKey(oldRows[oldSize - 1 - suffix]) == rowKey(newRows[newSize - 1 - suffix])
        ) suffix++
        val oldMid = oldSize - prefix - suffix
        val newMid = newSize - prefix - suffix
        when {
            // 行数结构没变但内容变了（改名、勾选、分组标题数字）：只能整段重画
            oldMid == 0 && newMid == 0 -> notifyDataSetChanged()
            oldMid == 0 -> notifyItemRangeInserted(prefix, newMid)
            newMid == 0 -> notifyItemRangeRemoved(prefix, oldMid)
            oldMid == newMid -> notifyItemRangeChanged(prefix, newMid)
            else -> notifyDataSetChanged()
        }
    }

    /** 一行在两次提交之间「还是同一行」的判据，用来定位增删区间 */
    private fun rowKey(row: Row): Long = when (row) {
        is Row.Cell -> row.item.id * 4
        is Row.Header -> -(row.title.hashCode().toLong() * 31 + row.count)
        is Row.FolderRow -> -(row.info.bucketId * 41 + 1)
    }

    private var lastSignature = 0L

    private fun signatureOf(list: List<MediaItem>): Long {
        var h = 1125899906842597L
        h = h * 31 + headerMode
        h = h * 31 + (if (showHeaders) 1 else 0)
        h = h * 31 + (if (folderSections) 1 else 0)
        h = h * 31 + (if (selectionMode) 1 else 0)
        for (id in selectedIds) h += id
        for (m in list) {
            h = h * 31 + m.id
            h = h * 31 + m.size
            h = h * 31 + m.sortTime
        }
        return h
    }

    private fun buildRows(list: List<MediaItem>): List<Row> {
        headerPositions.clear()
        headerTitles.clear()
        if (folderSections) return buildFolderRows(list)
        if (!showHeaders) return list.map { Row.Cell(it) }
        val out = ArrayList<Row>(list.size + 16)
        var lastLabel: String? = null
        for (item in list) {
            val label =
                if (headerMode == HEADER_NAME) nameLabel(item.name) else formatDayLabel(item.sortTime)
            if (label != lastLabel) {
                headerPositions.add(out.size)
                headerTitles.add(label)
                out.add(Row.Header(label, 0))
                lastLabel = label
            }
            out.add(Row.Cell(item))
        }
        return out
    }

    /**
     * 某一行属于哪个分组：返回分组标题所在行，没有分组返回 -1。
     *
     * 吸顶标题每帧都会问一次，所以这里只返回 Int —— 不再为了一个行号
     * 顺手造一个 `Pair` 对象出来。
     */
    fun headerIndexAt(position: Int): Int {
        if (headerPositions.isEmpty()) return -1
        // 二分找最后一个 <= position 的标题行
        var lo = 0
        var hi = headerPositions.size - 1
        var hit = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (headerPositions[mid] <= position) {
                hit = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return if (hit < 0) -1 else headerPositions[hit]
    }

    /** 给定标题行取标题文字（吸顶标题用） */
    fun headerTitleAt(headerPos: Int): String {
        val i = headerPositions.binarySearch(headerPos)
        return if (i >= 0) headerTitles[i] else ""
    }

    /**
     * 某一行属于哪个分组：返回（分组标题所在行, 标题）。
     * 吸顶标题与右侧时间轴都用它，保证两边认定的分组完全一致。
     */
    fun headerForPosition(position: Int): Pair<Int, String>? {
        val pos = headerIndexAt(position)
        if (pos < 0) return null
        return pos to headerTitleAt(pos)
    }

    /** 时间轴的月份刻度：仅「按时间分组」时有意义，其它分组返回空 */
    fun timelineMarks(): List<TimelineBar.Mark> {
        if (headerMode != HEADER_TIME || headerPositions.isEmpty()) return emptyList()
        val out = ArrayList<TimelineBar.Mark>(headerPositions.size)
        for (i in headerPositions.indices) {
            out.add(TimelineBar.Mark(headerTitles[i], headerPositions[i]))
        }
        return out
    }

    /**
     * 按名称排序时的分组标签：文件管理器那种 A~Z / # 的分节。
     * 数字和符号统一进「#」，字母取首字母大写，汉字（以及其它文字）取首字本身。
     */
    private fun nameLabel(name: String): String {
        val c = name.firstOrNull() ?: return "#"
        return when {
            c in '0'..'9' -> "#"
            c.isLetter() -> c.uppercaseChar().toString()
            c.isWhitespace() -> "#"
            else -> c.toString()
        }
    }

    /**
     * 按手机里的真实目录结构分组：每个目录先出一张带头像的标题行，
     * 下面跟着这个目录里的照片和视频，顺序与文件管理器里看到的一致。
     */
    private fun buildFolderRows(list: List<MediaItem>): List<Row> {
        val out = ArrayList<Row>(list.size + 16)
        var i = 0
        while (i < list.size) {
            val key = folderKeyOf(list[i])
            var j = i
            while (j < list.size && folderKeyOf(list[j]) == key) j++
            val first = list[i]
            out.add(
                Row.FolderRow(
                    FolderInfo(
                        name = folderNameOf(first),
                        path = key,
                        count = j - i,
                        cover = first,
                        bucketId = first.bucketId
                    )
                )
            )
            for (k in i until j) out.add(Row.Cell(list[k]))
            i = j
        }
        return out
    }

    private fun folderKeyOf(item: MediaItem): String =
        item.path.ifBlank { item.bucketName }.trimEnd('/')

    private fun folderNameOf(item: MediaItem): String {
        val p = folderKeyOf(item)
        val last = p.substringAfterLast('/')
        return last.ifBlank { item.bucketName.ifBlank { "未命名" } }
    }

    fun folderOf(position: Int): FolderInfo? = (rows.getOrNull(position) as? Row.FolderRow)?.info

    fun updateSelection(prev: Set<Long>, next: Set<Long>) {
        selectionMode = next.isNotEmpty()
        selectedIds = next
        for (id in prev + next) {
            val p = posOf[id] ?: continue
            notifyItemChanged(p, "sel")
        }
    }

    fun setSelectionMode(on: Boolean, ids: Set<Long>) {
        selectionMode = on
        selectedIds = ids
        notifyDataSetChanged()
    }

    fun positionOf(id: Long): Int = posOf[id] ?: 0

    /**
     * 这一行是不是「整行」条目（分组标题 / 目录标题）。
     *
     * 判断放在 adapter 自己身上，而不是让 SpanSizeLookup 去问
     * `recycler.adapter === mediaAdapter` 或者读外部 spanCount。
     * 之前那套写法有个致命场景：从相册页切到「全部」，两边都是 3 列，
     * LayoutManager 被原样复用，可它身上挂的还是**相册页的** lookup——
     * 那个 lookup 拿相册列表的 position 去判断照片列表，前几格被当成
     * 分组标题占满整行，界面上就是「前几行只有左边一格有图，右边空着」。
     */
    fun isFullRow(position: Int): Boolean {
        val row = rows.getOrNull(position) ?: return false
        return row is Row.Header || row is Row.FolderRow
    }

    override fun getItemViewType(position: Int): Int = when (rows.getOrNull(position)) {
        is Row.Header -> 0
        is Row.FolderRow -> 3
        is Row.Cell -> 1
        // 预取任务会用上一份列表的 position 来问类型，越界不能崩
        null -> 1
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            0 -> {
                val tv = ctx.textView("", 13f, Palette.TEXT_DIM, true)
                tv.setPadding(ctx.dpf(14f), ctx.dpf(16f), ctx.dpf(14f), ctx.dpf(8f))
                tv.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                HeaderHolder(tv)
            }
            3 -> FolderHeaderHolder(FolderHeaderCell(ctx))
            else -> {
                val cell = MediaCell(ctx, gap)
                CellHolder(cell)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = rows.getOrNull(position) ?: return
        if (row is Row.Header) {
            (holder as HeaderHolder).text.text = row.title
            return
        }
        if (row is Row.FolderRow) {
            val cell = (holder as FolderHeaderHolder).cell
            cell.bind(row.info)
            cell.setOnClickListener { onOpenFolder?.invoke(row.info.bucketId) }
            return
        }
        val item = (row as Row.Cell).item
        val cell = (holder as CellHolder).cell
        cell.bind(item, cellSize, selectedIds.contains(item.id), selectionMode, 12f, showSizeBadge)
        cell.setOnLongClickListener {
            actions.onLongPress(item)
            true
        }
        cell.setOnClickListener {
            if (selectionMode) actions.onToggleSelect(item) else actions.onOpen(item, position)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is CellHolder) holder.cell.reset()
    }

    class HeaderHolder(val text: TextView) : RecyclerView.ViewHolder(text)
    class CellHolder(val cell: MediaCell) : RecyclerView.ViewHolder(cell)
    class FolderHeaderHolder(val cell: FolderHeaderCell) : RecyclerView.ViewHolder(cell)
}

/** 目录分组的标题行：缩略图当「文件夹封面」+ 目录名 + 完整相对路径 */
class FolderHeaderCell(context: Context) : FrameLayout(context) {

    private val thumb: AppCompatImageView
    private val name: TextView
    private val path: TextView
    private val content: LinearLayout

    init {
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(context.dpf(14f), context.dpf(12f), context.dpf(14f), context.dpf(8f))
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content = row

        val card = FrameLayout(context)
        card.background = context.cardDrawable(12f)
        card.clipToOutline = true
        row.addView(card, LinearLayout.LayoutParams(context.dpf(46f), context.dpf(46f)))
        thumb = AppCompatImageView(context)
        thumb.scaleType = ImageView.ScaleType.CENTER_CROP
        thumb.setBackgroundColor(Palette.SURFACE_HI)
        card.addView(thumb, FrameLayout.LayoutParams(-1, -1))

        val texts = LinearLayout(context)
        texts.orientation = LinearLayout.VERTICAL
        texts.setPadding(context.dpf(12f), 0, 0, 0)
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))

        name = context.textView("", 14.5f, Palette.TEXT, true)
        name.maxLines = 1
        name.ellipsize = android.text.TextUtils.TruncateAt.END
        texts.addView(name)

        path = context.textView("", 11f, Palette.TEXT_FAINT)
        path.maxLines = 1
        path.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        path.setPadding(0, context.dpf(3f), 0, 0)
        texts.addView(path)

        val chevron = context.iconView(R.drawable.ic_chevron_right, 16f, Palette.TEXT_FAINT)
        row.addView(chevron)

        // 这块整行就是一个「文件夹」，点它会进目录，所以也要有点按反馈
        tapFeedback(0.975f, content)
    }

    fun bind(row: FolderInfo) {
        name.text = row.name
        path.text = "${row.path}/ · ${row.count} 项"
        row.cover?.let { ThumbLoader.request(it, context.dpf(46f), thumb) }
    }
}
