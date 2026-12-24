package com.luma.gallery

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.luma.gallery.data.AlbumFolder
import com.luma.gallery.data.AlbumRef
import com.luma.gallery.data.MediaRepository
import com.luma.gallery.model.MediaItem
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.Sheets
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView

/**
 * 全局搜索。
 *
 * 两种输入，自动识别：
 * · **名字**（`beach`、`截图`）→ 同时搜文件名、相册名、应用内文件夹名；
 * · **路径**（`Download/Sync/1/`，带斜杠）→ 进入目录浏览：列出这个目录下的
 *   子文件夹和文件，还能长按把它「存到相册列表」的文件夹那一行。
 *
 * 为什么不塞进主界面：搜索是一次性的、临时的操作，做成独立页面不用把
 * 主界面那套「板块 / 相册 / 目录 / 多选」的状态机再翻一倍。
 */
class SearchActivity : GalleryActivity() {

    companion object {
        fun intent(ctx: Context): Intent = Intent(ctx, SearchActivity::class.java)

        /**
         * 直接打开某个目录（不进搜索、不弹键盘）。
         *
         * 详情页的「路径」在找不到文件管理器时会退到这里——自己家的浏览页
         * 一定能开，不至于让用户卡在「打不开」上。
         */
        fun pathIntent(ctx: Context, path: String): Intent =
            Intent(ctx, SearchActivity::class.java).putExtra(EXTRA_PATH, path)

        private const val EXTRA_PATH = "open_path"
    }

    private lateinit var recycler: RecyclerView
    private lateinit var pull: com.luma.gallery.ui.PullRefreshLayout
    private lateinit var adapter: ResultAdapter
    private lateinit var input: EditText
    private lateinit var hintView: TextView
    private lateinit var clearBtn: ImageView

    private val handler = Handler(Looper.getMainLooper())
    private val pending = Runnable { runSearch() }

    /** 路径模式下当前所处的目录；名字模式下为空 */
    private var currentPath = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (savedInstanceState == null) {
            // 从详情页的路径跳进来时，直接进目录，不弹键盘也不走搜索框
            val direct = intent?.getStringExtra(EXTRA_PATH)?.trim().orEmpty()
            if (direct.isNotEmpty()) {
                handler.post {
                    input.setText(direct)
                    currentPath = normalizePath(direct)
                    showPath(currentPath)
                }
                return
            }
            input.post { input.requestFocus() }
            input.postDelayed({
                runCatching {
                    (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                        .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }
            }, 160)
            maybeShowPathTip()
        }
    }

    /**
     * 第一次进搜索页：讲一次「怎么按路径找目录」。
     *
     * 普通相册的搜索只认文件名，这里还能直接贴一个目录路径进去，
     * 并且能把找到的目录存到相册页——不讲一遍基本没人会自己发现。
     */
    private fun maybeShowPathTip() {
        if (!com.luma.gallery.data.Tips.shouldShow(this, com.luma.gallery.data.Tips.SEARCH_PATH)) return
        input.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            com.luma.gallery.data.Tips.mark(this, com.luma.gallery.data.Tips.SEARCH_PATH)
            Sheets.showMessage(
                this, R.drawable.ic_search, "搜索也认路径",
                "输入名字，会同时搜文件、相册和文件夹。\n\n" +
                    "输入带斜杠的路径，比如 DCIM/Camera/，会直接打开那个目录，" +
                    "点里面的文件夹还能继续往下走。\n\n" +
                    "长按一个目录，可以把它存到相册页的文件夹里。",
                "知道了"
            )
        }, 520)
    }

    // ---------------------------------------------------------------- 界面

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Palette.BG)
        setContentView(root)

        val top = FrameLayout(this)
        top.setBackgroundColor(Palette.BG)
        root.addView(top, LinearLayout.LayoutParams(-1, -2))

        val back = iconView(R.drawable.ic_back, 20f, Palette.TEXT)
        back.background = rippleBg(Color.TRANSPARENT, dpf(21f), Palette.PRESS)
        back.setPadding(dpf(11f), dpf(11f), dpf(11f), dpf(11f))
        top.addView(back, FrameLayout.LayoutParams(dpf(42f), dpf(42f), Gravity.START or Gravity.CENTER_VERTICAL).also {
            it.leftMargin = dpf(4f)
        })
        back.setOnClickListener { finish() }

        // 输入框
        val field = FrameLayout(this)
        field.background = roundedDrawable(Palette.SURFACE_HI, dpf(14f))
        val fieldLp = FrameLayout.LayoutParams(-1, dpf(44f), Gravity.CENTER_VERTICAL)
        fieldLp.setMargins(dpf(46f), dpf(6f), dpf(48f), dpf(6f))
        top.addView(field, fieldLp)

        val searchIcon = iconView(R.drawable.ic_search, 16f, Palette.TEXT_FAINT)
        field.addView(searchIcon, FrameLayout.LayoutParams(dpf(16f), dpf(16f), Gravity.START or Gravity.CENTER_VERTICAL).also {
            it.leftMargin = dpf(12f)
        })

        input = EditText(this)
        input.setBackgroundColor(Color.TRANSPARENT)
        input.hint = "文件名、相册名，或直接贴一个路径"
        input.setTextColor(Palette.TEXT)
        input.setHintTextColor(Palette.TEXT_FAINT)
        input.textSize = 14.5f
        input.isSingleLine = true
        input.imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        input.setPadding(0, 0, 0, 0)
        field.addView(input, FrameLayout.LayoutParams(-1, -1).also {
            it.leftMargin = dpf(36f)
            it.rightMargin = dpf(38f)
        })
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clearBtn.visibility = if (s.isNullOrBlank()) View.GONE else View.VISIBLE
                // 每敲一个字都全量扫一遍文件列表会明显卡，压一下节奏
                handler.removeCallbacks(pending)
                handler.postDelayed(pending, 220)
            }
        })
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                handler.removeCallbacks(pending)
                runSearch()
                true
            } else false
        }

        clearBtn = iconView(R.drawable.ic_close, 14f, Palette.TEXT_DIM)
        clearBtn.setPadding(dpf(8f), dpf(8f), dpf(8f), dpf(8f))
        clearBtn.visibility = View.GONE
        field.addView(clearBtn, FrameLayout.LayoutParams(dpf(30f), dpf(30f), Gravity.END or Gravity.CENTER_VERTICAL).also {
            it.rightMargin = dpf(6f)
        })
        clearBtn.setOnClickListener {
            input.setText("")
            currentPath = ""
            adapter.submit(emptyList(), 0)
            hintView.text = defaultHint()
        }

        hintView = textView("", 12.5f, Palette.TEXT_FAINT)
        hintView.setPadding(dpf(20f), dpf(2f), dpf(20f), dpf(10f))
        hintView.text = defaultHint()
        root.addView(hintView, LinearLayout.LayoutParams(-1, -2))

        // 搜索结果也能下拉刷新：重新跑一遍当前的查询
        pull = com.luma.gallery.ui.PullRefreshLayout(this)
        root.addView(pull, LinearLayout.LayoutParams(-1, 0, 1f))
        pull.onRefresh = {
            runSearch()
            pull.postDelayed({ pull.finishRefresh() }, 140)
        }

        recycler = RecyclerView(this)
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.setBackgroundColor(Palette.BG)
        recycler.setPadding(0, 0, 0, dpf(20f))
        recycler.clipToPadding = false
        pull.addView(recycler, android.widget.FrameLayout.LayoutParams(-1, -1))

        adapter = ResultAdapter(
            onClick = { row -> onRowClick(row) },
            onLongClick = { row -> onRowLongClick(row) }
        )
        recycler.adapter = adapter

        installInsets(root) { topInset, bottomInset ->
            top.setPadding(0, topInset, 0, 0)
            recycler.setPadding(0, 0, 0, bottomInset + dpf(20f))
        }
    }

    private fun defaultHint(): String =
        "输入名字搜文件 / 相册 / 文件夹；输入带斜杠的路径可查看那个目录"

    // ---------------------------------------------------------------- 搜索

    private fun normalizePath(raw: String): String {
        var p = raw.trim().replace('\\', '/')
        p = p.removePrefix("file://")
        @Suppress("DEPRECATION")
        val root = android.os.Environment.getExternalStorageDirectory().absolutePath
        p = when {
            p.startsWith("$root/") -> p.substring(root.length + 1)
            p == root -> ""
            p.startsWith("/sdcard/") -> p.removePrefix("/sdcard/")
            p.startsWith("/storage/") -> p.substringAfter("emulated/0/", p.trimStart('/'))
            p.startsWith("/") -> p.trimStart('/')
            else -> p
        }
        return p.trim('/')
    }

    private fun runSearch() {
        val q = input.text.toString().trim()
        if (q.isEmpty()) {
            currentPath = ""
            adapter.submit(emptyList(), 0)
            hintView.text = defaultHint()
            return
        }
        // 带斜杠就按路径处理；否则按名字搜
        if (q.contains('/')) {
            currentPath = normalizePath(q)
            showPath(currentPath)
        } else {
            currentPath = ""
            showMatches(q)
        }
    }

    private fun showPath(path: String) {
        val all = repo.mediaInPath(path, deep = true)
        val direct = if (path.isEmpty()) all else repo.mediaInPath(path, deep = false)
        // 子文件夹的项数和封面都在同一次遍历里算完。以前每个子目录单独调一次
        // mediaInPath(deep = true)，子目录一多，界面上要愣好几秒才出结果。
        val subs = repo.subDirStats(path)
        val rows = ArrayList<Row>()
        rows.add(Row.PathHeader(path, all.size))
        if (subs.isNotEmpty()) {
            rows.add(Row.Section("子文件夹", subs.size))
            for (d in subs.take(200)) {
                rows.add(Row.SubDir(d.path, d.count, d.cover))
            }
        }
        if (direct.isNotEmpty()) {
            rows.add(Row.Section("这个目录里的文件", direct.size))
            direct.sortedByDescending { it.sortTime }.take(400).forEach { rows.add(Row.File(it)) }
        }
        adapter.submit(rows, all.size)
        hintView.text = when {
            path.isEmpty() && rows.size <= 1 -> "路径是空的。直接输入 DCIM/Camera 这样的相对路径也可以"
            all.isEmpty() && subs.isEmpty() -> "这个目录下没有图片或视频"
            else -> "共 ${all.size} 项（含子文件夹）· 长按目录可存到相册列表"
        }
    }

    private fun showMatches(q: String) {
        val hits = repo.searchByName(q)
        val rows = ArrayList<Row>()
        if (hits.folders.isNotEmpty()) {
            rows.add(Row.Section("文件夹", hits.folders.size))
            hits.folders.forEach { rows.add(Row.Folder(it)) }
        }
        if (hits.albums.isNotEmpty()) {
            rows.add(Row.Section("相册", hits.albums.size))
            hits.albums.forEach { rows.add(Row.Album(it)) }
        }
        if (hits.files.isNotEmpty()) {
            rows.add(Row.Section("文件", hits.files.size))
            hits.files.forEach { rows.add(Row.File(it)) }
        }
        adapter.submit(rows, hits.files.size)
        hintView.text = when {
            hits.isEmpty -> "没有找到「$q」。\n可以只输入一部分名字；如果这是一个路径，记得带上斜杠，例如 DCIM/Camera/"
            else -> "${hits.folders.size} 个文件夹 · ${hits.albums.size} 个相册 · ${hits.files.size} 个文件"
        }
    }

    // ---------------------------------------------------------------- 交互

    private fun onRowClick(row: Row) {
        when (row) {
            is Row.SubDir -> {
                input.setText(row.path + "/")
                input.setSelection(input.text.length)
            }
            is Row.PathHeader -> Unit
            is Row.Folder -> openAppFolder(row.folder)
            is Row.Album -> openAlbum(row.ref)
            is Row.File -> openFiles(row.item)
            is Row.Section -> Unit
        }
    }

    private fun onRowLongClick(row: Row) {
        val path = when (row) {
            is Row.SubDir -> row.path
            is Row.PathHeader -> row.path
            else -> return
        }
        if (path.isBlank()) return
        val name = path.substringAfterLast('/')
        val targetFolder = if (path.isEmpty()) "" else path
        val exists = repo.folders.any { it.sourcePath.equals(targetFolder, ignoreCase = true) }
        if (exists) {
            toast("「$name」已经在相册列表的文件夹里了")
            return
        }
        Sheets.showConfirm(
            this,
            "把「$name」存到相册列表？",
            "会在「相册」页的文件夹那一行，按这个目录的名字建一个文件夹，点进去就能看到它下面的内容。\n\n" +
                "路径：$path\n\n" +
                "只是应用内的入口，手机里的目录不会被移动或改名。",
            "存到相册列表"
        ) {
            // createFolderForPath 会先找同路径的文件夹，有了就复用——
            // 以前这里直接 createFolder，同一个目录存两次就会冒出两个同名文件夹
            repo.createFolderForPath(path, 0L)
            toast("已加到相册页的文件夹里")
        }
    }

    private fun openAppFolder(folder: AlbumFolder) {
        // 整合/保存出来的文件夹有真实路径，直接在搜索页里当目录看；
        // 普通文件夹没有路径，回主界面按 folderId 打开
        if (folder.sourcePath.isNotBlank()) {
            input.setText(folder.sourcePath + "/")
            input.setSelection(input.text.length)
            return
        }
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                putExtra("openFolderId", folder.id)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        )
        finish()
    }

    private fun openAlbum(ref: AlbumRef) {
        val list = repo.albumItems(ref.key)
        if (list.isEmpty()) {
            toast("这个相册现在是空的")
            return
        }
        val ids = list.map { it.id }.toLongArray()
        startActivity(Intent(this, ViewerActivity::class.java).apply {
            putExtra("ids", ids)
            putExtra("pos", 0)
        })
    }

    private fun openFiles(first: MediaItem) {
        // 把当前结果里的文件都带上，这样打开后还能左右滑着看
        val files = adapter.currentFiles()
        val ids = if (files.isEmpty()) longArrayOf(first.id) else files.map { it.id }.toLongArray()
        val pos = files.indexOfFirst { it.id == first.id }.coerceAtLeast(0)
        startActivity(Intent(this, ViewerActivity::class.java).apply {
            putExtra("ids", ids)
            putExtra("pos", pos)
        })
    }

    // ---------------------------------------------------------------- 行模型

    sealed class Row {
        class Section(val title: String, val count: Int) : Row()
        class PathHeader(val path: String, val total: Int) : Row()
        class SubDir(val path: String, val count: Int, val cover: MediaItem?) : Row()
        class Folder(val folder: AlbumFolder) : Row()
        class Album(val ref: AlbumRef) : Row()
        class File(val item: MediaItem) : Row()
    }

    private class ResultAdapter(
        private val onClick: (Row) -> Unit,
        private val onLongClick: (Row) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val rows = ArrayList<Row>()

        fun submit(list: List<Row>, @Suppress("UNUSED_PARAMETER") total: Int) {
            rows.clear()
            rows.addAll(list)
            notifyDataSetChanged()
        }

        fun currentFiles(): List<MediaItem> = rows.filterIsInstance<Row.File>().map { it.item }

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int =
            if (rows.getOrNull(position) is Row.Section) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return if (viewType == 0) {
                val tv = ctx.textView("", 11.5f, Palette.TEXT_FAINT, true)
                tv.setPadding(ctx.dpf(20f), ctx.dpf(16f), ctx.dpf(20f), ctx.dpf(6f))
                SectionHolder(tv)
            } else {
                val row = LinearLayout(ctx)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                row.setPadding(ctx.dpf(20f), ctx.dpf(8f), ctx.dpf(16f), ctx.dpf(8f))
                row.background = ctx.rippleBg(Color.TRANSPARENT, 0, Palette.PRESS)

                val thumb = ImageView(ctx)
                thumb.scaleType = ImageView.ScaleType.CENTER_CROP
                thumb.background = roundedDrawable(Palette.SURFACE_HI, ctx.dpf(10f))
                thumb.clipToOutline = true
                row.addView(thumb, LinearLayout.LayoutParams(ctx.dpf(48f), ctx.dpf(48f)))

                val col = LinearLayout(ctx)
                col.orientation = LinearLayout.VERTICAL
                col.setPadding(ctx.dpf(12f), 0, 0, 0)
                val title = ctx.textView("", 14.5f, Palette.TEXT, true)
                title.maxLines = 1
                title.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                val sub = ctx.textView("", 11.5f, Palette.TEXT_FAINT)
                sub.maxLines = 1
                sub.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                sub.setPadding(0, ctx.dpf(3f), 0, 0)
                col.addView(title)
                col.addView(sub)
                row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

                val chevron = ctx.iconView(R.drawable.ic_chevron_right, 14f, Palette.TEXT_FAINT)
                row.addView(chevron)

                ItemHolder(row, thumb, title, sub)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows.getOrNull(position) ?: return
            if (holder is SectionHolder && row is Row.Section) {
                holder.text.text = "${row.title} · ${row.count}"
                return
            }
            if (holder !is ItemHolder) return
            holder.thumb.tag = null
            holder.thumb.setImageDrawable(null)
            when (row) {
                is Row.PathHeader -> {
                    holder.title.text = if (row.path.isEmpty()) "存储根目录" else row.path
                    holder.sub.text = "共 ${row.total} 项（含子文件夹）· 长按可存到相册列表"
                    holder.thumb.setImageResource(R.drawable.ic_folder)
                    holder.thumb.setColorFilter(Palette.ACCENT)
                }
                is Row.SubDir -> {
                    holder.title.text = row.path.substringAfterLast('/')
                    holder.sub.text = "${row.count} 项 · ${row.path}"
                    if (row.cover != null) {
                        holder.thumb.clearColorFilter()
                        ThumbLoader.request(row.cover, dpfOf(holder.thumb, 96), holder.thumb)
                    } else {
                        holder.thumb.setImageResource(R.drawable.ic_folder)
                        holder.thumb.setColorFilter(Palette.ACCENT)
                    }
                }
                is Row.Folder -> {
                    holder.title.text = row.folder.name
                    holder.sub.text = if (row.folder.sourcePath.isNotBlank())
                        "文件夹 · ${row.folder.sourcePath}"
                    else "应用内文件夹"
                    holder.thumb.setImageResource(R.drawable.ic_folder)
                    holder.thumb.setColorFilter(Palette.ACCENT)
                }
                is Row.Album -> {
                    holder.title.text = row.ref.name
                    holder.sub.text = "${row.ref.count} 项 · " +
                        (if (row.ref.isUser) "自建相册" else "系统相册")
                    if (row.ref.cover != null) {
                        holder.thumb.clearColorFilter()
                        ThumbLoader.request(row.ref.cover, dpfOf(holder.thumb, 96), holder.thumb)
                    } else {
                        holder.thumb.setImageResource(R.drawable.ic_image)
                        holder.thumb.setColorFilter(Palette.TEXT_FAINT)
                    }
                }
                is Row.File -> {
                    val item = row.item
                    holder.title.text = item.name
                    holder.sub.text = buildString {
                        append(if (item.isVideo) "视频" else "图片")
                        append(" · ").append(item.sizeText)
                        if (item.resolution.isNotBlank()) append(" · ").append(item.resolution)
                        if (item.path.isNotBlank()) append(" · ").append(item.path)
                    }
                    holder.thumb.clearColorFilter()
                    ThumbLoader.request(item, dpfOf(holder.thumb, 96), holder.thumb)
                }
                is Row.Section -> Unit
            }
            holder.row.setOnClickListener { onClick(row) }
            holder.row.setOnLongClickListener {
                onLongClick(row)
                true
            }
        }

        private fun dpfOf(v: View, dp: Int): Int = (v.resources.displayMetrics.density * dp).toInt()

        class SectionHolder(val text: TextView) : RecyclerView.ViewHolder(text)

        class ItemHolder(
            val row: LinearLayout,
            val thumb: ImageView,
            val title: TextView,
            val sub: TextView
        ) : RecyclerView.ViewHolder(row)
    }
}
