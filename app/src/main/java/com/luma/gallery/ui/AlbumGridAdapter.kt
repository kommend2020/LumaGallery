package com.luma.gallery.ui

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageView
import androidx.recyclerview.widget.RecyclerView
import com.luma.gallery.R
import com.luma.gallery.data.AlbumRef
import com.luma.gallery.data.FolderRef
import com.luma.gallery.data.RealVault
import com.luma.gallery.model.MediaItem

/** 相册页顶部那个内置的私密文件夹格子 */
class VaultInfo(
    val albumCount: Int,
    val mediaCount: Int,
    val configured: Boolean,
    /** true = 已经进入私密文件夹内部 */
    val inside: Boolean
)

class AlbumGridAdapter(
    private val ctx: Context,
    private val onOpen: (AlbumRef) -> Unit,
    private val onCreate: () -> Unit,
    private val onCreateFolder: () -> Unit,
    private val onOpenFolder: (FolderRef) -> Unit,
    private val onFolderLongPress: (FolderRef) -> Unit,
    private val onAlbumLongPress: (AlbumRef, View) -> Unit,
    private val onAlbumTouch: (AlbumRef, View, MotionEvent) -> Boolean,
    private val onOpenVault: () -> Unit,
    private val onAddVaultContent: () -> Unit,
    private val onToggleAlbumSelect: (AlbumRef) -> Unit,
    /** 私密文件夹里直接放进去的照片/视频被点开 */
    private val onOpenMedia: (MediaItem) -> Unit = {},
    /** 私密里直接放进去的照片/视频被长按：单独移出 / 删除 */
    private val onMediaLongPress: (MediaItem) -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    sealed class Entry {
        class Section(val title: String) : Entry()
        class Album(val ref: AlbumRef) : Entry()
        class Folder(val ref: FolderRef) : Entry()
        class Vault(val info: VaultInfo) : Entry()
        class Media(val item: MediaItem) : Entry()
        object NewAlbum : Entry()
        object NewFolder : Entry()
        object AddContent : Entry()
    }

    private var entries: List<Entry> = emptyList()
    var cellWidth = 0
    private val gap = ctx.dpf(3f)

    private var highlightedFolder = 0L

    /** 相册多选模式 */
    var selectionMode = false
        private set
    var selectedKeys: Set<String> = emptySet()
        private set

    fun submit(
        userAlbums: List<AlbumRef>,
        folders: List<FolderRef>,
        buckets: List<AlbumRef>,
        vault: VaultInfo? = null,
        /** 私密文件夹里直接放进去的照片视频：不再伪装成一个「相册」，直接平铺 */
        medias: List<MediaItem> = emptyList()
    ) {
        val list = ArrayList<Entry>()
        val insideVault = vault?.inside == true
        if (vault != null && !vault.inside) list.add(Entry.Vault(vault))
        // 文件夹分组：新建文件夹按钮放在已建文件夹的最后面
        if (folders.isNotEmpty() || !insideVault) {
            list.add(Entry.Section("文件夹"))
            folders.forEach { list.add(Entry.Folder(it)) }
            if (!insideVault) list.add(Entry.NewFolder)
        }
        // 自建相册和系统相册放在同一栏，不再单独分一个「系统相册」分组
        val albums = ArrayList<AlbumRef>(userAlbums.size + buckets.size)
        albums.addAll(userAlbums)
        albums.addAll(buckets)
        if (albums.isNotEmpty() || !insideVault) {
            list.add(Entry.Section("相册"))
            albums.forEach { list.add(Entry.Album(it)) }
            // 新建相册同样排在所有相册之后
            list.add(Entry.NewAlbum)
        }
        if (insideVault) list.add(Entry.AddContent)
        if (medias.isNotEmpty()) {
            list.add(Entry.Section("照片与视频"))
            medias.forEach { list.add(Entry.Media(it)) }
        }
        /*
         * 内容没变就不重绑。
         *
         * 相册页的 render() 在刷新、切板块、从相册返回时都会走到这里，
         * 而 `notifyDataSetChanged()` 会把所有格子拆掉重建、重新请求封面。
         * 用「名字 + 数量 + 封面 id」算个指纹，一样就什么都不做。
         */
        val sig = signatureOf(list)
        if (sig == lastSignature) return
        lastSignature = sig
        entries = list
        notifyDataSetChanged()
    }

    private var lastSignature = 0L

    private fun signatureOf(list: List<Entry>): Long {
        var h = 1125899906842597L
        for (e in list) {
            when (e) {
                is Entry.Section -> h = h * 31 + e.title.hashCode()
                is Entry.Folder -> {
                    val f = e.ref
                    h = h * 31 + f.id
                    h = h * 31 + f.name.hashCode()
                    h = h * 31 + f.mediaCount
                    h = h * 31 + f.albumCount
                    h = h * 31 + (f.cover?.id ?: 0L)
                }
                is Entry.Album -> {
                    val a = e.ref
                    h = h * 31 + a.key.hashCode()
                    h = h * 31 + a.name.hashCode()
                    h = h * 31 + a.count
                    h = h * 31 + (a.cover?.id ?: 0L)
                    h = h * 31 + (if (a.isUser) 1 else 0)
                }
                is Entry.Media -> h = h * 31 + e.item.id
                is Entry.Vault -> {
                    h = h * 31 + e.info.albumCount
                    h = h * 31 + e.info.mediaCount
                    h = h * 31 + (if (e.info.configured) 1 else 0)
                    h = h * 31 + (if (e.info.inside) 1 else 0)
                }
                Entry.NewAlbum -> h = h * 31 + 1
                Entry.NewFolder -> h = h * 31 + 2
                Entry.AddContent -> h = h * 31 + 3
            }
        }
        return h
    }

    fun setSelectionMode(on: Boolean, keys: Set<String> = emptySet()) {
        selectionMode = on
        selectedKeys = keys
        notifyDataSetChanged()
    }

    /** 当前列表里所有可以多选的相册（用于「全选」） */
    fun albumRefs(): List<AlbumRef> = entries.mapNotNull { (it as? Entry.Album)?.ref }
        .filter { !it.isVirtual }

    /** 当前列表里指定位置的文件夹（拖拽时用来判断落点） */
    fun folderAt(position: Int): FolderRef? =
        entries.getOrNull(position)?.let { (it as? Entry.Folder)?.ref }

    fun highlightFolder(id: Long) {
        if (highlightedFolder == id) return
        val previous = highlightedFolder
        highlightedFolder = id
        indexOfFolder(previous)?.let { notifyItemChanged(it, "hl") }
        indexOfFolder(id)?.let { notifyItemChanged(it, "hl") }
    }

    private fun indexOfFolder(id: Long): Int? {
        if (id == 0L) return null
        val i = entries.indexOfFirst { it is Entry.Folder && it.ref.id == id }
        return if (i >= 0) i else null
    }

    /**
     * 必须容忍越界：RecyclerView 的预取任务（GapWorker）在 notifyDataSetChanged 之后
     * 仍可能用上一份列表的 position 来问类型，直接用 entries[position] 会 IndexOutOfBounds
     * 闪退。越界时返回相册格子类型（占 1 格），不会被真正用于布局。
     */
    /**
     * 这一行是不是「整行」的分组标题。
     * 与 [MediaGridAdapter.isFullRow] 同理：判断留在 adapter 自己身上，
     * SpanSizeLookup 不再跨 adapter 猜。
     */
    fun isFullRow(position: Int): Boolean = entries.getOrNull(position) is Entry.Section

    override fun getItemViewType(position: Int): Int = when (entries.getOrNull(position)) {
        is Entry.Section -> 0
        is Entry.Album -> 1
        is Entry.Folder -> 3
        is Entry.Vault -> 4
        Entry.NewAlbum, Entry.NewFolder, Entry.AddContent -> 2
        is Entry.Media -> 5
        null -> 1
    }

    override fun getItemCount(): Int = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            0 -> {
                val tv = ctx.textView("", 13f, Palette.TEXT_DIM, true)
                tv.setPadding(ctx.dpf(14f), ctx.dpf(18f), ctx.dpf(14f), ctx.dpf(8f))
                SectionHolder(tv)
            }
            3 -> FolderHolder(FolderCell(ctx, gap))
            4 -> VaultHolder(VaultCell(ctx, gap))
            2 -> NewHolder(NewTile(ctx, gap))
            5 -> MediaCellHolder(MediaCell(ctx, gap))
            else -> AlbumHolder(AlbumCell(ctx, gap))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val e = entries[position]) {
            is Entry.Section -> (holder as SectionHolder).text.text = e.title
            is Entry.Album -> (holder as AlbumHolder).cell.bind(e.ref, cellWidth) {
                if (selectionMode) onToggleAlbumSelect(e.ref) else onOpen(e.ref)
            }.also { cell ->
                val selected = selectedKeys.contains(e.ref.key)
                cell.setSelected(selectionMode, selected)
                // 相册里含真隐藏内容就标一个红眼角标：系统相册按 bucket 判断，
                // 自建相册只能看封面（封面本身就是真隐藏的那张时也算）
                val bid = if (e.ref.isBucket) e.ref.key.removePrefix("bucket:").toLongOrNull() ?: 0L else 0L
                cell.setRealHidden(
                    if (bid != 0L) RealVault.hasInBucket(ctx, bid)
                    else e.ref.cover?.let { RealVault.sids(ctx).contains(it.id) } == true
                )
                cell.setOnLongClickListener {
                    if (selectionMode) {
                        onToggleAlbumSelect(e.ref)
                        true
                    } else if (e.ref.isVirtual) {
                        false
                    } else {
                        onAlbumLongPress(e.ref, cell)
                        true
                    }
                }
                cell.setOnTouchListener { _, ev ->
                    if (selectionMode || e.ref.isVirtual) false else onAlbumTouch(e.ref, cell, ev)
                }
            }
            is Entry.Folder -> (holder as FolderHolder).cell.bind(e.ref, cellWidth) {
                onOpenFolder(e.ref)
            }.also { cell ->
                // highlightedFolder 的 0 表示「没有任何格子被高亮」。而搜索页存下来的
                // 真实目录在登记成应用内文件夹之前，FolderRef.id 恰好也是 0——
                // 两者一比就全等，于是每个还没点开过的子目录都被画上「拖拽落点」的
                // 紫色边框，看起来像整页都被选中了。点开过的目录有了真 id，边框才消失，
                // 正好对上「一串文件夹全是选中态，点一个少一个」这个现象。
                cell.setDropHighlight(highlightedFolder != 0L && e.ref.id == highlightedFolder)
                // 这个目录（含子目录）里有真隐藏的文件就标角标
                cell.setRealHidden(RealVault.hasUnderPath(ctx, e.ref.path))
                cell.setOnLongClickListener {
                    if (selectionMode) true else {
                        onFolderLongPress(e.ref)
                        true
                    }
                }
            }
            is Entry.Vault -> (holder as VaultHolder).cell.bind(e.info, cellWidth) { onOpenVault() }
            Entry.NewAlbum -> (holder as NewHolder).cell.bind("新建相册", R.drawable.ic_plus, cellWidth) { onCreate() }
            Entry.NewFolder -> (holder as NewHolder).cell.bind("新建文件夹", R.drawable.ic_folder_plus, cellWidth) { onCreateFolder() }
            Entry.AddContent -> (holder as NewHolder).cell.bind(
                "添加内容", R.drawable.ic_album_add, cellWidth
            ) { onAddVaultContent() }
            is Entry.Media -> (holder as MediaCellHolder).cell.also { cell ->
                cell.bind(e.item, cellWidth, false, false, 11f)
                cell.setOnClickListener { onOpenMedia(e.item) }
                cell.setOnLongClickListener {
                    onMediaLongPress(e.item)
                    true
                }
            }
        }
    }

    class SectionHolder(val text: TextView) : RecyclerView.ViewHolder(text)

    class MediaCellHolder(val cell: MediaCell) : RecyclerView.ViewHolder(cell)

    /** 相册格子 */
    class AlbumCell(context: Context, gap: Int) : FrameLayout(context) {
        // 封面用 SquareFrame：高度恒等于实际宽度，不依赖外面算好的像素值
        private val coverCard = SquareFrame(context)
        private val cover = AppCompatImageView(context)
        private val name: TextView
        private val count: TextView
        private val scrim: View
        private val checkWrap: FrameLayout
        private val checkIcon: ImageView
        private val hideBadge: ImageView

        init {
            setPadding(gap / 2, gap / 2, gap / 2, gap / 2)
            val col = LinearLayout(context)
            col.orientation = LinearLayout.VERTICAL
            addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            coverCard.background = context.cardDrawable(14f)
            coverCard.clipToOutline = true
            col.addView(
                coverCard,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            cover.scaleType = ImageView.ScaleType.CENTER_CROP
            cover.setBackgroundColor(Palette.SURFACE_HI)
            coverCard.addView(cover, FrameLayout.LayoutParams(-1, -1))

            // 多选时盖一层暗色 + 右上角勾选圈
            scrim = View(context)
            scrim.setBackgroundColor(0x59000000)
            scrim.visibility = View.GONE
            coverCard.addView(scrim, FrameLayout.LayoutParams(-1, -1))

            checkWrap = FrameLayout(context)
            checkWrap.background = roundedDrawable(0x33000000, context.dpf(999f), context.dpf(1.6f), 0xCCFFFFFF.toInt())
            checkIcon = ImageView(context)
            checkIcon.setImageResource(R.drawable.ic_check)
            checkIcon.setColorFilter(Color.WHITE)
            checkWrap.addView(checkIcon, FrameLayout.LayoutParams(context.dpf(13f), context.dpf(13f), Gravity.CENTER))
            checkWrap.visibility = View.GONE
            val clp = FrameLayout.LayoutParams(context.dpf(22f), context.dpf(22f), Gravity.TOP or Gravity.END)
            clp.setMargins(0, context.dpf(7f), context.dpf(7f), 0)
            coverCard.addView(checkWrap, clp)

            name = context.textView("", 13.5f, Palette.TEXT, true)
            name.maxLines = 1
            name.ellipsize = TextUtils.TruncateAt.END
            val nlp = LinearLayout.LayoutParams(-1, -2)
            nlp.setMargins(context.dpf(2f), context.dpf(8f), 0, 0)
            col.addView(name, nlp)

            count = context.textView("", 11f, Palette.TEXT_FAINT)
            val clp2 = LinearLayout.LayoutParams(-1, -2)
            clp2.topMargin = context.dpf(2f)
            col.addView(count, clp2)

            // 相册里含真隐藏内容的标记，压在封面左下角
            hideBadge = ImageView(context)
            hideBadge.setImageResource(R.drawable.ic_hidden_badge)
            hideBadge.contentDescription = "含真隐藏内容"
            hideBadge.visibility = View.GONE
            val hlp = FrameLayout.LayoutParams(context.dpf(19f), context.dpf(19f), Gravity.BOTTOM or Gravity.START)
            hlp.setMargins(context.dpf(6f), 0, 0, context.dpf(6f))
            coverCard.addView(hideBadge, hlp)

            // 按下缩一点点：缩的是内容块，格子间距不动
            tapFeedback(0.96f, col)
        }

        fun setRealHidden(on: Boolean) {
            hideBadge.visibility = if (on) View.VISIBLE else View.GONE
        }

        fun bind(ref: AlbumRef, width: Int, onClick: () -> Unit): AlbumCell {
            // 封面高度由 SquareFrame 按实际宽度决定，这里只算请求缩略图的边长
            val coverH = if (width > 0) width else context.dpf(120f)
            name.text = ref.name
            count.text = "${ref.count} 项"
            if (ref.cover != null) {
                cover.clearColorFilter()
                ThumbLoader.request(ref.cover, coverH, cover)
            } else {
                cover.setImageResource(R.drawable.ic_folder)
                cover.setColorFilter(Palette.TEXT_FAINT)
            }
            setOnClickListener { onClick() }
            setSelected(false, false)
            setRealHidden(false)
            return this
        }

        fun setSelected(selectable: Boolean, selected: Boolean) {
            scrim.visibility = if (selectable) View.VISIBLE else View.GONE
            checkWrap.visibility = if (selectable) View.VISIBLE else View.GONE
            if (!selectable) return
            if (selected) {
                checkWrap.background = roundedDrawable(Palette.ACCENT, context.dpf(999f))
                checkIcon.visibility = View.VISIBLE
            } else {
                checkWrap.background =
                    roundedDrawable(0x33000000, context.dpf(999f), context.dpf(1.6f), 0xCCFFFFFF.toInt())
                checkIcon.visibility = View.GONE
            }
        }
    }

    class AlbumHolder(val cell: AlbumCell) : RecyclerView.ViewHolder(cell)

    /** 私密文件夹格子：锁图标 + 计数 */
    class VaultCell(context: Context, gap: Int) : FrameLayout(context) {
        private val card = SquareFrame(context)
        private val name: TextView
        private val count: TextView
        private val hint: TextView

        init {
            setPadding(gap / 2, gap / 2, gap / 2, gap / 2)
            val col = LinearLayout(context)
            col.orientation = LinearLayout.VERTICAL
            addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            card.background = context.cardDrawable(14f)
            card.clipToOutline = true
            col.addView(
                card,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val bg = View(context)
            bg.setBackgroundColor(Palette.SURFACE_HI)
            card.addView(bg, FrameLayout.LayoutParams(-1, -1))

            val icon = ImageView(context)
            icon.setImageResource(R.drawable.ic_lock)
            icon.setColorFilter(0xFFB9A9FF.toInt())
            card.addView(icon, FrameLayout.LayoutParams(context.dpf(30f), context.dpf(30f), Gravity.CENTER))

            hint = context.textView("", 10.5f, 0x99FFFFFF.toInt(), true)
            val hlp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            hlp.bottomMargin = context.dpf(9f)
            card.addView(hint, hlp)

            name = context.textView("私密文件夹", 13.5f, Palette.TEXT, true)
            name.maxLines = 1
            val nlp = LinearLayout.LayoutParams(-1, -2)
            nlp.setMargins(context.dpf(2f), context.dpf(8f), 0, 0)
            col.addView(name, nlp)

            count = context.textView("", 11f, Palette.TEXT_FAINT)
            val clp = LinearLayout.LayoutParams(-1, -2)
            clp.topMargin = context.dpf(2f)
            col.addView(count, clp)
            tapFeedback(0.96f, col)
        }

        fun bind(info: VaultInfo, width: Int, onClick: () -> Unit): VaultCell {
            // 卡片高度同样交给 SquareFrame
            // 解锁前不暴露里面有多少内容，避免被旁人一眼看出「有东西」
            // 不能写「已加密」——应用并没有加密文件内容，只是加了应用内的入口锁
            hint.text = if (info.configured) "已上锁" else "未设置密码"
            count.text = if (info.configured) "点击解锁" else "点击设置密码"
            scaleX = 1f
            scaleY = 1f
            setOnClickListener { onClick() }
            return this
        }
    }

    class VaultHolder(val cell: VaultCell) : RecyclerView.ViewHolder(cell)

    /** 文件夹格子：封面 + 文件夹角标 */
    class FolderCell(context: Context, gap: Int) : FrameLayout(context) {
        private val coverCard = SquareFrame(context)
        private val cover = AppCompatImageView(context)
        private val badge: FrameLayout
        private val hideBadge: ImageView
        private val name: TextView
        private val count: TextView

        init {
            setPadding(gap / 2, gap / 2, gap / 2, gap / 2)
            val col = LinearLayout(context)
            col.orientation = LinearLayout.VERTICAL
            addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            coverCard.background = context.cardDrawable(14f)
            coverCard.clipToOutline = true
            col.addView(
                coverCard,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            cover.scaleType = ImageView.ScaleType.CENTER_CROP
            cover.setBackgroundColor(Palette.SURFACE_HI)
            coverCard.addView(cover, FrameLayout.LayoutParams(-1, -1))

            badge = FrameLayout(context)
            badge.background = roundedDrawable(0xCC101014.toInt(), context.dpf(99f))
            val icon = ImageView(context)
            icon.setImageResource(R.drawable.ic_folder)
            icon.setColorFilter(Palette.ACCENT)
            badge.addView(icon, FrameLayout.LayoutParams(context.dpf(14f), context.dpf(14f), Gravity.CENTER))
            val blp = FrameLayout.LayoutParams(context.dpf(26f), context.dpf(26f), Gravity.TOP or Gravity.START)
            blp.setMargins(context.dpf(7f), context.dpf(7f), 0, 0)
            coverCard.addView(badge, blp)

            // 文件夹里有真隐藏的文件：左下角红眼角标（左上角那个是「这是文件夹」）
            hideBadge = ImageView(context)
            hideBadge.setImageResource(R.drawable.ic_hidden_badge)
            hideBadge.contentDescription = "含真隐藏内容"
            hideBadge.visibility = View.GONE
            val hlp = FrameLayout.LayoutParams(context.dpf(19f), context.dpf(19f), Gravity.BOTTOM or Gravity.START)
            hlp.setMargins(context.dpf(6f), 0, 0, context.dpf(6f))
            coverCard.addView(hideBadge, hlp)

            name = context.textView("", 13.5f, Palette.TEXT, true)
            name.maxLines = 1
            name.ellipsize = TextUtils.TruncateAt.END
            val nlp = LinearLayout.LayoutParams(-1, -2)
            nlp.setMargins(context.dpf(2f), context.dpf(8f), 0, 0)
            col.addView(name, nlp)

            count = context.textView("", 11f, Palette.TEXT_FAINT)
            val clp = LinearLayout.LayoutParams(-1, -2)
            clp.topMargin = context.dpf(2f)
            col.addView(count, clp)
            // 拖动排序时 setDropHighlight 会把整格放大到 1.04，所以缩放挂在内容块上，互不干扰
            tapFeedback(0.96f, col)
        }

        fun bind(ref: FolderRef, width: Int, onClick: () -> Unit): FolderCell {
            // 封面高度由 SquareFrame 按实际宽度决定，这里只算请求缩略图的边长
            val coverH = if (width > 0) width else context.dpf(120f)
            name.text = ref.name
            count.text = buildString {
                if (ref.mediaCount > 0) {
                    // 按真实目录存进来的文件夹：内容直接铺在里面，说「几张」比「几个相册」准
                    append("${ref.mediaCount} 项")
                    if (ref.albumCount > 0) append(" · ${ref.albumCount} 个相册")
                } else {
                    append("${ref.albumCount} 个相册")
                }
                if (ref.folderCount > 0) append(" · ${ref.folderCount} 个子文件夹")
            }
            val c = ref.cover
            if (c != null) {
                cover.clearColorFilter()
                ThumbLoader.request(c, coverH, cover)
                // 以前这里压到 0.72，一屏子文件夹全是发暗的封面，看着就像每个都被
                // 「选中 / 置灰」了。目录角标已经能说明它是文件夹，不需要再压暗。
                cover.alpha = 1f
            } else {
                cover.setImageResource(R.drawable.ic_folder)
                cover.setColorFilter(Palette.TEXT_FAINT)
                cover.alpha = 1f
            }
            setOnClickListener { onClick() }
            setDropHighlight(false)
            setRealHidden(false)
            return this
        }

        fun setRealHidden(on: Boolean) {
            hideBadge.visibility = if (on) View.VISIBLE else View.GONE
        }

        fun setDropHighlight(on: Boolean) {
            background = if (on)
                roundedDrawable(0x337C5CFF, context.dpf(14f), context.dpf(2f), Palette.ACCENT)
            else null
            scaleX = if (on) 1.04f else 1f
            scaleY = if (on) 1.04f else 1f
        }
    }

    class FolderHolder(val cell: FolderCell) : RecyclerView.ViewHolder(cell)

    /** 新建相册 / 新建文件夹 / 添加内容 */
    class NewTile(context: Context, gap: Int) : FrameLayout(context) {
        private val inner = SquareFrame(context)
        private val icon: ImageView
        private val label: TextView

        init {
            setPadding(gap / 2, gap / 2, gap / 2, gap / 2)
            // 底色与描边都走 Palette：以前写死 0x0DFFFFFF + 0x26FFFFFF，
            // 浅色模式下就是「白底 + 白边」，整块瓦片像没画出来
            inner.background = roundedDrawable(Palette.ROW_TINT, context.dpf(12f), context.dpf(1f), Palette.STROKE)
            addView(
                inner,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
            val fill = LinearLayout(context)
            fill.orientation = LinearLayout.VERTICAL
            fill.gravity = Gravity.CENTER
            inner.addView(fill, FrameLayout.LayoutParams(-1, -1))
            icon = ImageView(context)
            icon.setImageResource(R.drawable.ic_plus)
            icon.setColorFilter(Palette.ACCENT)
            fill.addView(icon, LinearLayout.LayoutParams(context.dpf(26f), context.dpf(26f)))
            label = context.textView("新建相册", 12f, Palette.TEXT_DIM, true)
            val tlp = LinearLayout.LayoutParams(-2, -2)
            tlp.topMargin = context.dpf(6f)
            fill.addView(label, tlp)
            setOnClickListener { }
            tapFeedback(0.96f, inner)
        }

        fun bind(text: String, iconRes: Int, width: Int, onClick: () -> Unit) {
            label.text = text
            icon.setImageResource(iconRes)
            setOnClickListener { onClick() }
        }
    }

    class NewHolder(val cell: NewTile) : RecyclerView.ViewHolder(cell)
}
