package com.luma.gallery

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.luma.gallery.data.DuplicateGroup
import com.luma.gallery.data.DuplicateSession
import com.luma.gallery.data.DuplicateStore
import com.luma.gallery.model.MediaItem
import com.luma.gallery.ui.Lightbox
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.Sheets
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.pillButton
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView
import kotlin.math.roundToInt

/**
 * 相似项排查：同一组里的所有相似文件一次性并排展示（3 个就三列，4 个以上两列换行），
 * 每张卡片都能点开看大图，勾选要删除的文件——允许整组勾满，不再强制留一张。
 */
class CompareActivity : GalleryActivity() {

    companion object {
        fun open(activity: android.app.Activity, index: Int) {
            activity.startActivity(
                android.content.Intent(activity, CompareActivity::class.java)
                    .putExtra("index", index)
            )
        }
    }

    private var groupIndex = 0
    private lateinit var titleView: TextView
    private lateinit var subView: TextView
    private lateinit var pageIndicator: TextView
    private lateinit var deleteBtn: TextView
    private lateinit var keepBtn: TextView
    private lateinit var container: LinearLayout
    private var group: DuplicateGroup? = null
    private val selection = LinkedHashSet<Long>()
    private val cardViews = ArrayList<CompareCard>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        groupIndex = intent.getIntExtra("index", 0)
        if (DuplicateSession.groups.isEmpty()) {
            finish()
            return
        }
        buildUi()
        renderGroup()
    }

    private lateinit var root: LinearLayout
    private lateinit var statusSpacer: View
    private lateinit var bottomBar: LinearLayout

    private fun buildUi() {
        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Palette.BG)
        setContentView(root)

        statusSpacer = View(this)
        root.addView(statusSpacer, LinearLayout.LayoutParams(-1, 0))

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
        titleView = textView("", 21f, Palette.TEXT, true)
        subView = textView("", 11.5f, Palette.TEXT_FAINT)
        subView.setPadding(0, dpf(3f), 0, 0)
        col.addView(titleView)
        col.addView(subView)
        head.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

        pageIndicator = textView("", 12f, Palette.ACCENT, true)
        pageIndicator.setPadding(dpf(6f), dpf(4f), dpf(2f), dpf(4f))
        head.addView(pageIndicator)

        val next = iconView(R.drawable.ic_chevron_right, 18f, Palette.TEXT_DIM)
        next.background = rippleBg(Color.TRANSPARENT, dpf(18f), Palette.PRESS)
        next.contentDescription = "下一组"
        head.addView(next, LinearLayout.LayoutParams(dpf(34f), dpf(34f)))
        next.setOnClickListener { goNextGroup() }
        root.addView(head, LinearLayout.LayoutParams(-1, -2))

        val content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        container.setPadding(dpf(12f), dpf(4f), dpf(12f), dpf(20f))
        scroll.addView(container, FrameLayout.LayoutParams(-1, -2))
        content.addView(scroll, FrameLayout.LayoutParams(-1, -1))

        bottomBar = LinearLayout(this)
        bottomBar.orientation = LinearLayout.HORIZONTAL
        bottomBar.gravity = Gravity.CENTER_VERTICAL
        bottomBar.setPadding(dpf(16f), dpf(10f), dpf(16f), dpf(16f))
        keepBtn = pillButton("全部保留", Palette.SURFACE_HI, Palette.TEXT, 14f, 18f, 12f)
        deleteBtn = pillButton("删除所选", 0x33FF5A5F, Palette.DANGER, 14f, 18f, 12f)
        val blp = LinearLayout.LayoutParams(0, -2, 1f)
        blp.rightMargin = dpf(10f)
        bottomBar.addView(keepBtn, blp)
        bottomBar.addView(deleteBtn, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(bottomBar, LinearLayout.LayoutParams(-1, -2))

        keepBtn.setOnClickListener { finish() }
        deleteBtn.setOnClickListener { confirmDelete() }

        installInsets(root) { top, bottom ->
            statusSpacer.layoutParams = LinearLayout.LayoutParams(-1, top)
            bottomBar.setPadding(dpf(16f), dpf(10f), dpf(16f), dpf(16f) + bottom)
        }
    }

    private fun renderGroup() {
        val groups = DuplicateSession.groups
        if (groups.isEmpty() || groupIndex > groups.lastIndex) {
            finish()
            return
        }
        val g = groups[groupIndex]
        group = g
        selection.clear()
        titleView.text = "第 ${groupIndex + 1} 组 · ${g.items.size} 个相似文件"
        subView.text = "点图片看大图 · 勾选要删除的，可全部选中"
        pageIndicator.text = "${groupIndex + 1} / ${groups.size}"
        buildCards(g)
        updateButtons()
    }

    /** 同一组的所有文件同屏排列：2 个两列、3 个三列、更多则两列换行 */
    private fun buildCards(g: DuplicateGroup) {
        container.removeAllViews()
        cardViews.clear()
        val n = g.items.size
        val cols = when {
            n <= 1 -> 1
            n == 2 -> 2
            n == 3 -> 3
            else -> 2
        }
        val gap = dpf(8f)
        val avail = resources.displayMetrics.widthPixels - dpf(12f) * 2
        val cardW = ((avail - gap * (cols - 1)) / cols.toFloat()).roundToInt()
        val imageH = if (cols >= 3) cardW else (cardW * 0.92f).roundToInt()

        var row: LinearLayout? = null
        g.items.forEachIndexed { index, item ->
            if (index % cols == 0) {
                row = LinearLayout(this)
                row!!.orientation = LinearLayout.HORIZONTAL
                val lp = LinearLayout.LayoutParams(-1, -2)
                if (index > 0) lp.topMargin = gap
                container.addView(row, lp)
            }
            val card = CompareCard(this)
            card.bind(
                item = item,
                index = index,
                width = cardW,
                imageHeight = imageH,
                compact = cols >= 3,
                selected = false,
                onToggle = { toggle(item.id) },
                onOpen = { Lightbox.show(this, g.items, index) },
                onDetails = { showItemDetails(item) }
            )
            val clp = LinearLayout.LayoutParams(cardW, -2)
            if (index % cols != 0) clp.leftMargin = gap
            row!!.addView(card, clp)
            cardViews.add(card)
        }
    }

    private fun goNextGroup() {
        val groups = DuplicateSession.groups
        if (groupIndex + 1 >= groups.size) {
            toast("已经是最后一组了")
            return
        }
        groupIndex++
        renderGroup()
    }

    private fun toggle(id: Long) {
        // 不再强制「至少保留一个」：有些照片是彻底想清掉的，留一张反而占地方。
        // 全选时确认框会额外提醒一次。
        if (selection.contains(id)) selection.remove(id) else selection.add(id)
        cardViews.forEach { it.setChecked(selection.contains(it.mediaId)) }
        updateButtons()
    }

    private fun updateButtons() {
        deleteBtn.text = if (selection.isEmpty()) "删除所选" else "删除所选 (${selection.size})"
        deleteBtn.alpha = if (selection.isEmpty()) 0.45f else 1f
    }

    /** 单个相似文件的完整信息（保存时间、分辨率、大小、路径、所属相册） */
    private fun showItemDetails(item: MediaItem) {
        val names = repo.albumIdsOf(item.id).mapNotNull { id ->
            repo.userAlbums.firstOrNull { it.id == id }?.name
        }
        Sheets.showDetails(this, item, names)
    }

    private fun confirmDelete() {
        if (selection.isEmpty()) {
            toast("先勾选要删除的文件")
            return
        }
        val ids = selection.toList()
        val items = repo.itemsByIds(ids)
        val all = group?.items?.size == items.size
        Sheets.showConfirm(
            this, "删除 ${items.size} 个文件？",
            if (all) "这一组会被整组删除，设备里不会留下副本，删除后无法恢复。"
            else "选中的文件会从设备中永久删除，剩下的文件保持原样。",
            "删除", danger = true
        ) {
            deleteMedia(items) { deleted ->
                if (deleted > 0) {
                    DuplicateSession.removeMedia(ids)
                    // 删完立刻更新落盘结果：下次打开不能再列出已经删掉的组
                    DuplicateStore.save(this, DuplicateSession.groups)
                    selection.clear()
                    val groups = DuplicateSession.groups
                    if (groups.isEmpty()) {
                        toast("相似项已全部清理完成")
                        finish()
                    } else {
                        groupIndex = groupIndex.coerceAtMost(groups.lastIndex)
                        renderGroup()
                        toast("已删除 $deleted 个，继续下一组")
                    }
                }
            }
        }
    }
}

/** 单个候选文件卡片：可点开的大图 + 关键信息 + 删除勾选 */
class CompareCard(context: Context) : LinearLayout(context) {

    private val imageWrap = FrameLayout(context)
    private val image = ImageView(context)
    private val badge: TextView
    private val nameText: TextView
    private val rows = LinearLayout(context)
    private val toggleRow: LinearLayout
    private val check: FrameLayout
    private val toggleText: TextView
    private val detailsText: TextView
    // 父容器是 LinearLayout，这里必须是 LinearLayout.LayoutParams；
    // 之前用 FrameLayout.LayoutParams 会在 onMeasure 阶段抛 ClassCastException
    private val imageHeightParams = LayoutParams(-1, 0)
    private val hint: TextView

    private var cardWidth = 0
    private var compact = false

    var mediaId: Long = 0
        private set

    init {
        orientation = VERTICAL
        setPadding(dp(8f), dp(8f), dp(8f), dp(10f))
        background = roundedDrawable(Palette.SURFACE, dp(16f), dp(1f), Palette.STROKE)

        imageWrap.background = roundedDrawable(0xFF0E0E12.toInt(), dp(12f))
        imageWrap.clipToOutline = true
        addView(imageWrap, imageHeightParams)
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        imageWrap.addView(image, FrameLayout.LayoutParams(-1, -1))

        badge = textView("", 10f, Color.WHITE, true)
        badge.setPadding(dp(7f), dp(3f), dp(7f), dp(3f))
        badge.background = roundedDrawable(0xCC101014.toInt(), dp(99f))
        val blp = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START)
        blp.setMargins(dp(6f), dp(6f), 0, 0)
        imageWrap.addView(badge, blp)

        // 图片上角提示可以点开大图
        hint = textView("查看大图", 9.5f, 0xE6FFFFFF.toInt(), true)
        hint.setPadding(dp(6f), dp(3f), dp(6f), dp(3f))
        hint.background = roundedDrawable(0x99000000.toInt(), dp(99f))
        val hlp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
        hlp.setMargins(0, 0, dp(6f), dp(6f))
        imageWrap.addView(hint, hlp)

        nameText = textView("", 11.5f, Palette.TEXT_DIM, true)
        nameText.maxLines = 1
        nameText.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        val nlp = LayoutParams(-1, -2)
        nlp.setMargins(dp(2f), dp(8f), dp(2f), dp(4f))
        addView(nameText, nlp)

        rows.orientation = VERTICAL
        addView(rows, LayoutParams(-1, -2))

        toggleRow = LinearLayout(context)
        toggleRow.orientation = HORIZONTAL
        toggleRow.gravity = Gravity.CENTER_VERTICAL
        toggleRow.setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        // 底色与方框描边都走 Palette：原来写死白色，浅色模式下这一行整块消失，
        // 只剩「删除这个」四个字浮在卡片上，看不出这里能点
        toggleRow.background = roundedDrawable(Palette.ROW_TINT, dp(10f))
        check = FrameLayout(context)
        check.background = roundedDrawable(Color.TRANSPARENT, dp(99f), dp(1.4f), Palette.CHECK_BORDER)
        toggleRow.addView(check, LayoutParams(dp(18f), dp(18f)))
        toggleText = textView("删除这个", 12.5f, Palette.TEXT_DIM, true)
        val tlp = LayoutParams(0, -2, 1f)
        tlp.leftMargin = dp(8f)
        toggleRow.addView(toggleText, tlp)

        detailsText = textView("详情", 11.5f, Palette.ACCENT, true)
        detailsText.setPadding(dp(6f), dp(3f), dp(2f), dp(3f))
        toggleRow.addView(detailsText)

        val lp = LayoutParams(-1, -2)
        lp.topMargin = dp(8f)
        addView(toggleRow, lp)
    }

    fun bind(
        item: MediaItem,
        index: Int,
        width: Int,
        imageHeight: Int,
        compact: Boolean,
        selected: Boolean,
        onToggle: () -> Unit,
        onOpen: () -> Unit,
        onDetails: () -> Unit
    ) {
        mediaId = item.id
        cardWidth = width
        this.compact = compact
        layoutParams = LayoutParams(width, LayoutParams.WRAP_CONTENT)
        imageHeightParams.height = imageHeight
        imageWrap.layoutParams = imageHeightParams

        nameText.text = "${index + 1}. ${item.name}"
        nameText.textSize = if (compact) 10.5f else 11.5f
        badge.text = if (item.isVideo) "视频 ${item.durationText}" else item.resolution
        badge.visibility = if (compact) View.GONE else View.VISIBLE
        hint.visibility = if (compact) View.GONE else View.VISIBLE

        rows.removeAllViews()
        infoRow("保存时间", item.savedTimeText)
        infoRow("分辨率", item.resolution)
        infoRow("文件大小", item.sizeText)
        if (item.isVideo) infoRow("时长", item.durationText)

        ThumbLoader.request(item, dp(520f), image)

        setChecked(selected)
        // 点图片 → 看大图；勾选走下面的按钮；其它区域不响应，避免误勾选
        imageWrap.setOnClickListener { onOpen() }
        toggleRow.setOnClickListener { onToggle() }
        detailsText.setOnClickListener { onDetails() }
        setOnClickListener { onOpen() }
    }

    fun setChecked(selected: Boolean) {
        if (selected) {
            background = roundedDrawable(Palette.SURFACE, dp(16f), dp(2f), Palette.ACCENT)
            check.background = roundedDrawable(Palette.ACCENT, dp(99f))
            if (check.childCount == 0) {
                val iv = ImageView(context)
                iv.setImageResource(R.drawable.ic_check)
                iv.setColorFilter(Color.WHITE)
                check.addView(iv, FrameLayout.LayoutParams(dp(11f), dp(11f), Gravity.CENTER))
            }
            toggleText.text = "将删除此项"
            toggleText.setTextColor(Palette.ACCENT)
        } else {
            background = roundedDrawable(Palette.SURFACE, dp(16f), dp(1f), Palette.STROKE)
            check.removeAllViews()
            check.background = roundedDrawable(Color.TRANSPARENT, dp(99f), dp(1.4f), Palette.CHECK_BORDER)
            toggleText.text = "删除这个"
            toggleText.setTextColor(Palette.TEXT_DIM)
        }
    }

    private fun infoRow(label: String, value: String) {
        val row = LinearLayout(context)
        row.orientation = HORIZONTAL
        row.setPadding(dp(2f), dp(3f), dp(2f), dp(3f))
        val l = textView(label, if (compact) 9.5f else 10.5f, Palette.TEXT_FAINT)
        row.addView(l, LayoutParams(0, -2, 1f))
        val v = textView(value, if (compact) 9.5f else 10.5f, Palette.TEXT, false)
        v.gravity = Gravity.END
        row.addView(v)
        rows.addView(row)
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun textView(text: CharSequence, size: Float, color: Int, medium: Boolean = false) =
        context.textView(text, size, color, medium)
}
