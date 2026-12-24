package com.luma.gallery.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.luma.gallery.R
import com.luma.gallery.data.MediaRepository
import com.luma.gallery.model.MediaItem
import com.luma.gallery.model.formatSize
import java.io.File

object Sheets {

    private fun topRounded(color: Int, ctx: Context, radiusDp: Float = 24f): GradientDrawable {
        val r = ctx.dpf(radiusDp).toFloat()
        val g = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Palette.SURFACE_TOP, Palette.SURFACE_BOTTOM)
        )
        g.cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        g.setStroke(1, Palette.STROKE_SOFT)
        return g
    }

    private fun bottomDialog(activity: Activity, content: View): Dialog {
        val dialog = Dialog(activity, R.style.Theme_Luma_Sheet)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(content)
        val window = dialog.window
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        window?.setGravity(Gravity.BOTTOM)
        window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window?.attributes?.dimAmount = 0.62f
        dialog.setCanceledOnTouchOutside(true)
        return dialog
    }

    private fun centerDialog(activity: Activity, content: View): Dialog {
        val dialog = Dialog(activity, R.style.Theme_Luma_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(content)
        val window = dialog.window
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val width = (activity.resources.displayMetrics.widthPixels * 0.86f).toInt()
            .coerceAtMost(activity.dpf(380f))
        window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        window?.setGravity(Gravity.CENTER)
        dialog.setCanceledOnTouchOutside(true)
        return dialog
    }

    private fun handleBar(ctx: Context): View {
        val v = View(ctx)
        v.background = roundedDrawable(Palette.PILL, ctx.dpf(99f))
        val lp = LinearLayout.LayoutParams(ctx.dpf(38f), ctx.dpf(4f))
        lp.gravity = Gravity.CENTER_HORIZONTAL
        lp.topMargin = ctx.dpf(10f)
        lp.bottomMargin = ctx.dpf(6f)
        v.layoutParams = lp
        return v
    }

    // ---------------- 详情 ----------------

    fun showDetails(activity: Activity, item: MediaItem, albumNames: List<String>) {
        val ctx = activity
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.background = topRounded(Palette.SURFACE, ctx)
        col.addView(handleBar(ctx))

        val header = LinearLayout(ctx)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(ctx.dpf(20f), ctx.dpf(8f), ctx.dpf(12f), ctx.dpf(12f))
        val title = ctx.textView("详细信息", 17f, Palette.TEXT, true)
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val close = ctx.iconView(R.drawable.ic_close, 20f, Palette.TEXT_DIM)
        close.setOnClickListener { /* replaced below */ }
        header.addView(close)
        col.addView(header)

        val scroll = ScrollView(ctx)
        scroll.isFillViewport = true
        val body = LinearLayout(ctx)
        body.orientation = LinearLayout.VERTICAL
        body.setPadding(ctx.dpf(20f), 0, ctx.dpf(20f), ctx.dpf(20f))
        scroll.addView(body, FrameLayout.LayoutParams(-1, -2))

        fun row(
            label: String,
            value: String,
            link: (() -> Unit)? = null,
            linkHint: String = "点击在文件管理器中打开 ›",
            copyValue: String? = null
        ) {
            val r = LinearLayout(ctx)
            r.orientation = LinearLayout.VERTICAL
            r.setPadding(0, ctx.dpf(11f), 0, ctx.dpf(11f))
            r.addView(ctx.textView(label, 11.5f, Palette.TEXT_FAINT, false))
            val v = ctx.textView(value, 14.5f, if (link == null) Palette.TEXT else Palette.ACCENT, false)
            v.setPadding(0, ctx.dpf(4f), 0, 0)
            if (link == null) {
                v.setTextIsSelectable(true)
            } else {
                // 链接样式：强调色 + 下划线，一眼能看出可以点
                v.paintFlags = v.paintFlags or Paint.UNDERLINE_TEXT_FLAG
                val go = link
                v.setOnClickListener { go() }
                r.setOnClickListener { go() }
            }
            if (copyValue != null) {
                // 长按复制：路径这种东西经常要拿去别处粘贴
                val toCopy = copyValue
                v.setOnLongClickListener {
                    copyPath(activity, toCopy)
                    Toast.makeText(activity, "路径已复制", Toast.LENGTH_SHORT).show()
                    true
                }
            }
            r.addView(v)
            if (link != null) {
                val hint = ctx.textView(linkHint, 11.5f, Palette.TEXT_FAINT, false)
                hint.setPadding(0, ctx.dpf(5f), 0, 0)
                r.addView(hint)
            }
            body.addView(r)
            val div = View(ctx)
            div.setBackgroundColor(Palette.DIVIDER)
            body.addView(div, LinearLayout.LayoutParams(-1, 1))
        }

        // 详情里点路径要跳去文件管理器：跳之前先把这张 sheet 收掉，
        // 否则返回时它还压在画面上。dialog 在后面才创建，所以用个可空变量接一下。
        var dismissSheet: () -> Unit = {}

        row("名称", item.name)
        row("类型", if (item.isVideo) "视频" else "图片")
        row("保存时间", item.savedTimeText)
        row("拍摄时间", item.takenTimeText)
        if (item.isVideo) row("时长", item.durationText.ifBlank { "未知" })
        row("分辨率", item.resolution)
        row("文件大小", item.sizeText)
        row("所属相册", if (albumNames.isEmpty()) "不在任何相册中" else albumNames.joinToString("、"))
        row("格式", item.mime)
        if (item.path.isNotBlank()) {
            // 显示完整路径（含文件名）：以前只写到目录，用户没法一眼看出到底是哪个文件，
            // 也没法把路径复制出去在别处定位。跳转仍然定位到所在的目录。
            val dir = item.path.trim('/')
            val full = when {
                item.name.isBlank() -> dir
                dir.isBlank() -> item.name
                else -> "$dir/${item.name}"
            }
            row(
                "路径", full,
                link = {
                    dismissSheet()
                    openInFileManager(activity, dir, item.name)
                },
                linkHint = "点击打开所在目录（长按复制完整路径）›",
                copyValue = "/$full"
            )
        }

        val maxH = (ctx.resources.displayMetrics.heightPixels * 0.52f).toInt()
        col.addView(scroll, LinearLayout.LayoutParams(-1, minOf(ctx.dpf(430f), maxH)))

        val done = ctx.pillButton("完成", Palette.SURFACE_HI, Palette.TEXT, 14.5f, 26f, 12f)
        val dlp = LinearLayout.LayoutParams(-1, -2)
        dlp.setMargins(ctx.dpf(20f), ctx.dpf(4f), ctx.dpf(20f), ctx.dpf(20f))
        col.addView(done, dlp)

        val dialog = bottomDialog(activity, col)
        dismissSheet = { runCatching { dialog.dismiss() } }
        close.setOnClickListener { dialog.dismiss() }
        done.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    // ---------------- 打开所在目录 ----------------

    /**
     * 一个「能用指定目录启动」的文件管理器。
     *
     * [style] 决定怎么把路径交给它，各家吃的东西完全不一样：
     * · [STYLE_DOC]   DocumentProvider 体系，认 `content://…documents/document/…` + 目录 MIME；
     * · [STYLE_PATH] 路径体系，认 `source_dir` 这类 extra（MIUI / 华为那一路）。
     */
    private class FmTarget(val pkg: String, val cls: String, val style: Int)

    private const val STYLE_DOC = 0
    private const val STYLE_PATH = 1

    /**
     * 候选文件管理器，按命中率排序。
     *
     * 为什么非要指名道姓地写死组件名，而不是发一个隐式 Intent 让系统挑？
     * 因为**上一版就是这么挂的**：
     *
     * 发 `ACTION_VIEW` + `resource/folder` 的隐式 Intent，系统会把所有声明了
     * 通配 MIME 的应用都列出来——百度网盘、夸克网盘、WPS、QQ 浏览器，甚至网易云音乐，
     * 全冒出来了；而小米的「文件管理」根本没注册这个 MIME，所以列表里反而没有它。
     * 更坑的是用户看见的那一屏「打开方式」并不是错误——`startActivity` 没抛异常，
     * 代码以为成功就返回了，于是永远停在那屏。
     *
     * 显式组件（setClassName）不会弹「打开方式」：找到了就直接进去，找不到就抛
     * ActivityNotFoundException，我们接着试下一个。这才叫兜底。
     */
    private fun fileManagers(): List<FmTarget> = listOf(
        // 小米文件管理（MIUI / HyperOS）——用户点名要的那个，试在最前面
        FmTarget("com.android.fileexplorer", "com.android.fileexplorer.FileExplorerTabActivity", STYLE_PATH),
        FmTarget("com.android.fileexplorer", "com.android.fileexplorer.activity.FileActivity", STYLE_PATH),
        FmTarget("com.mi.android.globalFileexplorer", "com.mi.android.globalFileexplorer.FileExplorerTabActivity", STYLE_PATH),
        // 系统 DocumentsUI：AOSP 的「文件」应用，小米/华为/OPPO 大多保留，能直接定位目录
        FmTarget("com.android.documentsui", "com.android.documentsui.files.FilesActivity", STYLE_DOC),
        FmTarget("com.google.android.documentsui", "com.google.android.documentsui.files.FilesActivity", STYLE_DOC),
        // 华为 / 荣耀
        FmTarget("com.huawei.hidisk", "com.huawei.hidisk.ui.activity.FileManagerActivity", STYLE_PATH),
        FmTarget("com.hihonor.filemanager", "com.hihonor.filemanager.ui.activity.FileManagerActivity", STYLE_PATH),
        // OPPO / vivo / 三星 / Google「文件」
        FmTarget("com.coloros.filemanager", "com.coloros.filemanager.fragment.filemanager.FileManagerActivity", STYLE_PATH),
        FmTarget("com.android.bbk.filemanager", "com.android.bbk.filemanager.FileManagerTabActivity", STYLE_PATH),
        FmTarget("com.sec.android.app.myfiles", "com.sec.android.app.myfiles.ui.MainActivity", STYLE_PATH),
        FmTarget("com.google.android.apps.nbu.files", "com.google.android.apps.nbu.files.home.HomeActivity", STYLE_PATH)
    )

    /**
     * 在文件管理器里打开某个目录。
     *
     * Android 压根没有「打开指定目录」的标准 Intent，各家 ROM 认的协议完全不同，
     * 而且 `file://` 从 Android 7 起就被 FileUriExposed 拦住了。所以只能一层层试，
     * 每一层都是**显式组件**，全程不会弹出「打开方式」选择器：
     *
     * 1. 已知文件管理器的精确组件（见 [fileManagers]，按命中率排序）；
     * 2. 系统目录选择器并定位到该目录（`ACTION_OPEN_DOCUMENT_TREE` + 初始 URI），
     *    钉死 documentsui 包名，同样不会弹选择器；
     * 3. 前面全都不行，就用 Luma 自己的浏览页打开这个目录——这一步 100% 能成，
     *    保证用户不会卡在「打不开」上。
     *
     * 不用 `resolveActivity` 预判：Android 11 的包可见性会让它对别的应用误报
     * 「没有应用能处理」，只有真的 `startActivity` 抛异常才算不存在。
     */
    fun openInFileManager(activity: Activity, relativeDir: String, fileName: String = "") {
        val rel = relativeDir.trim().trim('/')
        if (rel.isEmpty()) return
        @Suppress("DEPRECATION")
        val root = Environment.getExternalStorageDirectory()
        /*
         * path 有两种形态：RELATIVE_PATH（`DCIM/Camera/`）和从索引里重建出来的
         * 绝对路径（`/storage/emulated/0/DCIM/Camera`）。以前一律按相对目录拼，
         * 绝对路径就会被拼成 `/storage/emulated/0/storage/emulated/0/...`，
         * 于是每次点都提示「这个目录已经不在了」。
         */
        val raw = if (relativeDir.startsWith("/")) File(relativeDir.trimEnd('/'))
        else File(root, rel)
        // 再给两种兜底：目录本身是否存在，决定走哪条分支
        val dir = when {
            raw.isDirectory -> raw
            File(root, rel).isDirectory -> File(root, rel)
            else -> raw
        }
        val abs = dir.absolutePath
        val relForDocs = runCatching { dir.relativeTo(root).path }.getOrNull()?.trim('/') ?: rel
        // 复制进剪贴板时给完整路径（含文件名），粘到别处就能直接定位到这一个文件
        val fullPath = if (fileName.isBlank()) abs else "$abs/$fileName"
        if (!dir.isDirectory) {
            copyPath(activity, fullPath)
            Toast.makeText(activity, "这个目录已经不在了，路径已复制", Toast.LENGTH_SHORT).show()
            return
        }

        val authority = "com.android.externalstorage.documents"
        val docUri = runCatching { DocumentsContract.buildDocumentUri(authority, "primary:$relForDocs") }
            .getOrNull()
        val treeUri = runCatching { DocumentsContract.buildTreeDocumentUri(authority, "primary:$relForDocs") }
            .getOrNull()
        val dirMime = DocumentsContract.Document.MIME_TYPE_DIR

        // ① 指名道姓地启动已知文件管理器
        for (t in fileManagers()) {
            val i = Intent(Intent.ACTION_VIEW).apply { setClassName(t.pkg, t.cls) }
            when (t.style) {
                STYLE_DOC -> {
                    if (docUri == null) continue
                    i.setDataAndType(docUri, dirMime)
                }
                else -> {
                    // 各家读的 key 不一样，一起塞进去，多出来的没人看也无害。
                    // 这里**故意不设 data/type**：路径型的文件管理器只认 extra，
                    // 给它一个它看不懂的 content:// 反而会弹「无法打开此文件」。
                    i.putExtra("source_dir", abs)
                    i.putExtra("path", abs)
                    i.putExtra("current_dir", abs)
                    i.putExtra("folder_path", abs)
                }
            }
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (tryStart(activity, i)) return
        }

        // ② 系统目录选择器，直接定位到该目录。
        //    它只由 documentsui 实现，钉死包名就不会被网盘类应用插一脚。
        val initial = treeUri ?: docUri
        if (initial != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            for (pkg in arrayOf("com.android.documentsui", "com.google.android.documentsui")) {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    setPackage(pkg)
                    putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                if (tryStart(activity, i)) return
            }
        }

        // ③ 最后的兜底：用 Luma 自己的浏览页看这个目录
        val opened = runCatching {
            activity.startActivity(com.luma.gallery.SearchActivity.pathIntent(activity, rel))
            true
        }.getOrDefault(false)
        if (opened) {
            Toast.makeText(activity, "没有找到可用的文件管理器，已在 Luma 里打开", Toast.LENGTH_SHORT).show()
            return
        }

        copyPath(activity, fullPath)
        Toast.makeText(
            activity, "没有找到可用的文件管理器，路径已复制：\n$fullPath", Toast.LENGTH_LONG
        ).show()
    }

    private fun tryStart(activity: Activity, intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (_: Throwable) {
        false
    }

    private fun copyPath(activity: Activity, path: String) {
        runCatching {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("路径", path))
        }
    }

    // ---------------- 加入相册 ----------------

    fun showAlbumPicker(
        activity: Activity,
        repo: MediaRepository,
        mediaIds: List<Long>,
        onChanged: () -> Unit,
        allowCreate: Boolean = true
    ) {
        val ctx = activity
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.background = topRounded(Palette.SURFACE, ctx)
        col.addView(handleBar(ctx))

        val header = LinearLayout(ctx)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(ctx.dpf(20f), ctx.dpf(6f), ctx.dpf(14f), ctx.dpf(10f))
        val titleCol = LinearLayout(ctx)
        titleCol.orientation = LinearLayout.VERTICAL
        titleCol.addView(ctx.textView("添加到相册", 17f, Palette.TEXT, true))
        val sub = ctx.textView(
            if (mediaIds.size > 1) "已选 ${mediaIds.size} 项 · 添加到多个相册也只保存一份" else "添加到多个相册，只保存一份原图",
            11.5f, Palette.TEXT_FAINT
        )
        sub.setPadding(0, ctx.dpf(3f), 0, 0)
        titleCol.addView(sub)
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(header)

        val listCol = LinearLayout(ctx)
        listCol.orientation = LinearLayout.VERTICAL
        listCol.setPadding(ctx.dpf(12f), 0, ctx.dpf(12f), 0)
        val scroll = ScrollView(ctx)
        scroll.addView(listCol, FrameLayout.LayoutParams(-1, -2))
        col.addView(scroll, LinearLayout.LayoutParams(-1, ctx.dpf(360f)))

        val dialogHolder = arrayOfNulls<Dialog>(1)

        fun section(text: String) {
            val label = ctx.textView(text, 11.5f, Palette.TEXT_FAINT, true)
            label.setPadding(ctx.dpf(14f), ctx.dpf(14f), 0, ctx.dpf(6f))
            listCol.addView(label)
        }

        fun rebuild() {
            listCol.removeAllViews()
            if (allowCreate) {
                val newRow = albumRow(ctx, ctx.dpf(12f), R.drawable.ic_plus, "新建相册", "", Palette.ACCENT, false)
                newRow.setOnClickListener {
                    showInput(activity, "新建相册", "", "创建") { name ->
                        if (name.isNotBlank()) {
                            val id = repo.createAlbum(name, mediaIds)
                            onChanged()
                            rebuild()
                        }
                    }
                }
                listCol.addView(newRow)
            }

            // 应用内相册：引用式，加进去不复制文件。
            // 私密里的相册不列：既会泄露相册名，选中后公共照片还会被静默收进私密
            val albums = repo.userAlbums.filter { !repo.inVaultTree(it.folderId) }
            if (albums.isNotEmpty()) {
                section("应用内相册")
                for (album in albums) {
                    val inCount = mediaIds.count { repo.albumIdsOf(it).contains(album.id) }
                    val all = inCount == mediaIds.size && mediaIds.isNotEmpty()
                    val partial = inCount in 1 until mediaIds.size
                    val row = albumRow(
                        ctx, ctx.dpf(12f), R.drawable.ic_folder, album.name,
                        "${album.mediaIds.size} 项", Palette.TEXT, all
                    )
                    if (partial) {
                        val badge = ctx.textView("部分", 10.5f, Palette.ACCENT, true)
                        (row as LinearLayout).addView(badge)
                    }
                    row.setOnClickListener {
                        if (all) {
                            // 移除操作一律二次确认
                            showConfirm(
                                activity,
                                "从「${album.name}」移除？",
                                "只是把 ${if (mediaIds.size > 1) "${mediaIds.size} 项" else "这一项"}从这个相册移除，" +
                                    "设备里的原文件不会删除。",
                                "移除"
                            ) {
                                mediaIds.forEach { repo.toggleAlbum(album.id, it, false) }
                                onChanged()
                                rebuild()
                            }
                        } else {
                            mediaIds.forEach { repo.toggleAlbum(album.id, it, true) }
                            onChanged()
                            rebuild()
                        }
                    }
                    listCol.addView(row)
                }
            }

            /*
             * 系统相册也一起列出来。
             *
             * 以前这里只有「自建相册」，一台从没在 Luma 里建过相册的手机上，
             * 点「加入相册」只会得到一句「还没有自建相册」——但这台手机明明有一堆相册。
             * 对用户来说相册就是相册，没必要先分清它是谁建的。
             *
             * 加进去只写一条引用（BucketTag.extraIds），**不会移动手机里的文件**；
             * 那些本来就在这个文件夹里的，删不掉——只能去文件管理器里搬，界面上会说明。
             */
            val buckets = repo.bucketAlbums()
            if (buckets.isNotEmpty()) {
                section("系统相册")
                for (ref in buckets) {
                    val total = mediaIds.size
                    val inCount = mediaIds.count { repo.inBucket(ref.key, it) }
                    val all = inCount == total && total > 0
                    val partial = inCount in 1 until total
                    val row = albumRow(
                        ctx, ctx.dpf(12f), R.drawable.ic_image, ref.name,
                        "${ref.count} 项", Palette.TEXT, all
                    )
                    if (partial) {
                        val badge = ctx.textView("部分", 10.5f, Palette.ACCENT, true)
                        (row as LinearLayout).addView(badge)
                    }
                    row.setOnClickListener {
                        val living = mediaIds.filter { repo.livesInBucket(ref.key, it) }
                        if (all && living.isEmpty()) {
                            showConfirm(
                                activity,
                                "从「${ref.name}」移除？",
                                "只是把 ${if (total > 1) "$total 项" else "这一项"}从 Luma 里的这个相册移除，" +
                                    "设备里的原文件不会删除。",
                                "移除"
                            ) {
                                mediaIds.forEach { repo.toggleBucketMedia(ref.key, it, false) }
                                onChanged()
                                rebuild()
                            }
                        } else {
                            val addable = mediaIds.filterNot { repo.livesInBucket(ref.key, it) }
                            addable.forEach { repo.toggleBucketMedia(ref.key, it, true) }
                            if (living.isNotEmpty()) {
                                Toast.makeText(
                                    activity,
                                    "有 ${living.size} 项本来就在「${ref.name}」这个文件夹里",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            onChanged()
                            rebuild()
                        }
                    }
                    listCol.addView(row)
                }
            }

            if (albums.isEmpty() && buckets.isEmpty()) {
                val empty = ctx.textView("这台手机里还没有相册，先建一个吧", 13f, Palette.TEXT_FAINT)
                empty.setPadding(ctx.dpf(14f), ctx.dpf(18f), 0, ctx.dpf(18f))
                listCol.addView(empty)
            }
        }
        rebuild()

        val done = ctx.pillButton("完成", Palette.SURFACE_HI, Palette.TEXT, 14.5f, 26f, 12f)
        val dlp = LinearLayout.LayoutParams(-1, -2)
        dlp.setMargins(ctx.dpf(20f), ctx.dpf(6f), ctx.dpf(20f), ctx.dpf(20f))
        col.addView(done, dlp)
        done.setOnClickListener { dialogHolder[0]?.dismiss() }

        val dialog = bottomDialog(activity, col)
        dialogHolder[0] = dialog
        dialog.show()
    }

    private fun albumRow(
        ctx: Context,
        padH: Int,
        iconRes: Int,
        title: String,
        subtitle: String,
        tint: Int,
        checked: Boolean
    ): View {
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(padH, ctx.dpf(12f), padH, ctx.dpf(12f))
        row.background = ctx.rippleBg(Color.TRANSPARENT, ctx.dpf(12f))

        val iconWrap = FrameLayout(ctx)
        iconWrap.background = roundedDrawable(Palette.SURFACE_HI, ctx.dpf(11f))
        val icon = ctx.iconView(iconRes, 18f, tint)
        iconWrap.addView(icon, FrameLayout.LayoutParams(ctx.dpf(18f), ctx.dpf(18f), Gravity.CENTER))
        row.addView(iconWrap, LinearLayout.LayoutParams(ctx.dpf(38f), ctx.dpf(38f)))

        val texts = LinearLayout(ctx)
        texts.orientation = LinearLayout.VERTICAL
        texts.setPadding(ctx.dpf(12f), 0, ctx.dpf(8f), 0)
        texts.addView(ctx.textView(title, 14.5f, Palette.TEXT, true))
        if (subtitle.isNotEmpty()) {
            val s = ctx.textView(subtitle, 11.5f, Palette.TEXT_FAINT)
            s.setPadding(0, ctx.dpf(2f), 0, 0)
            texts.addView(s)
        }
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))

        val checkWrap = FrameLayout(ctx)
        checkWrap.background = if (checked)
            roundedDrawable(Palette.ACCENT, ctx.dpf(99f))
        else
            roundedDrawable(Color.TRANSPARENT, ctx.dpf(99f), ctx.dpf(1.4f), Palette.CHECK_BORDER)
        if (checked) {
            val c = ctx.iconView(R.drawable.ic_check, 13f, Color.WHITE)
            checkWrap.addView(c, FrameLayout.LayoutParams(ctx.dpf(13f), ctx.dpf(13f), Gravity.CENTER))
        }
        row.addView(checkWrap, LinearLayout.LayoutParams(ctx.dpf(22f), ctx.dpf(22f)))
        return row
    }

    // ---------------- 选项列表 ----------------

    fun showOptions(
        activity: Activity,
        title: String,
        options: List<String>,
        selected: Int,
        hints: Map<Int, () -> Unit> = emptyMap(),
        onPick: (Int) -> Unit
    ) {
        val ctx = activity
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.background = topRounded(Palette.SURFACE, ctx)
        col.addView(handleBar(ctx))
        if (title.isNotBlank()) {
            val t = ctx.textView(title, 16.5f, Palette.TEXT, true)
            t.setPadding(ctx.dpf(20f), ctx.dpf(6f), ctx.dpf(20f), ctx.dpf(10f))
            col.addView(t)
        } else {
            col.addView(View(ctx), LinearLayout.LayoutParams(-1, ctx.dpf(8f)))
        }

        var dialog: Dialog? = null
        options.forEachIndexed { index, option ->
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(ctx.dpf(20f), ctx.dpf(13f), ctx.dpf(20f), ctx.dpf(13f))
            row.background = ctx.rippleBg(Color.TRANSPARENT, 0)
            val tv = ctx.textView(option, 15f, if (index == selected) Palette.ACCENT else Palette.TEXT, index == selected)
            // 菜单项永远单行：长文件夹路径多一个字就换行，整条菜单的行高会忽高忽低
            tv.isSingleLine = true
            tv.ellipsize = TextUtils.TruncateAt.END
            row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
            if (index == selected) {
                row.addView(ctx.iconView(R.drawable.ic_check, 16f, Palette.ACCENT))
            }
            // 右侧小问号：点开解释这一项到底是干什么的（不影响点行进功能）
            hints[index]?.let { explain ->
                val q = ctx.textView("?", 13f, Palette.TEXT_DIM, true)
                q.gravity = Gravity.CENTER
                q.background = roundedDrawable(Palette.SURFACE_HI, ctx.dpf(99f))
                val qlp = LinearLayout.LayoutParams(ctx.dpf(22f), ctx.dpf(22f))
                qlp.leftMargin = ctx.dpf(10f)
                q.setOnClickListener {
                    dialog?.dismiss()
                    explain()
                }
                row.addView(q, qlp)
            }
            row.setOnClickListener {
                dialog?.dismiss()
                onPick(index)
            }
            col.addView(row)
        }
        val spacer = View(ctx)
        col.addView(spacer, LinearLayout.LayoutParams(-1, ctx.dpf(12f)))
        dialog = bottomDialog(activity, col)
        dialog.show()
    }

    /**
     * 选项列表 + 底部一个开关项（排序面板用）：
     * 单选项点完即关闭；开关项点一下切换状态并关闭。
     */
    fun showOptionsWithToggle(
        activity: Activity,
        title: String,
        options: List<String>,
        selected: Int,
        toggleLabel: String,
        toggleOn: Boolean,
        onPick: (Int) -> Unit,
        onToggle: (Boolean) -> Unit
    ) {
        val ctx = activity
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.background = topRounded(Palette.SURFACE, ctx)
        col.addView(handleBar(ctx))
        if (title.isNotBlank()) {
            val t = ctx.textView(title, 16.5f, Palette.TEXT, true)
            t.setPadding(ctx.dpf(20f), ctx.dpf(6f), ctx.dpf(20f), ctx.dpf(10f))
            col.addView(t)
        }

        var dialog: Dialog? = null
        options.forEachIndexed { index, option ->
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(ctx.dpf(20f), ctx.dpf(13f), ctx.dpf(20f), ctx.dpf(13f))
            row.background = ctx.rippleBg(Color.TRANSPARENT, 0)
            val tv = ctx.textView(option, 15f, if (index == selected) Palette.ACCENT else Palette.TEXT, index == selected)
            // 菜单项永远单行：长文件夹路径多一个字就换行，整条菜单的行高会忽高忽低
            tv.isSingleLine = true
            tv.ellipsize = TextUtils.TruncateAt.END
            row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
            if (index == selected) row.addView(ctx.iconView(R.drawable.ic_check, 16f, Palette.ACCENT))
            row.setOnClickListener {
                dialog?.dismiss()
                onPick(index)
            }
            col.addView(row)
        }

        // 分隔线
        val line = View(ctx)
        line.setBackgroundColor(Palette.STROKE)
        col.addView(line, LinearLayout.LayoutParams(-1, ctx.dpf(1f)).also {
            it.leftMargin = ctx.dpf(20f)
            it.rightMargin = ctx.dpf(20f)
            it.topMargin = ctx.dpf(4f)
        })

        val toggleRow = LinearLayout(ctx)
        toggleRow.orientation = LinearLayout.HORIZONTAL
        toggleRow.gravity = Gravity.CENTER_VERTICAL
        toggleRow.setPadding(ctx.dpf(20f), ctx.dpf(13f), ctx.dpf(20f), ctx.dpf(13f))
        toggleRow.background = ctx.rippleBg(Color.TRANSPARENT, 0)
        val label = ctx.textView(toggleLabel, 15f, Palette.TEXT)
        toggleRow.addView(label, LinearLayout.LayoutParams(0, -2, 1f))

        // 胶囊开关：只做视觉，点击整行都能切换
        val pill = FrameLayout(ctx)
        pill.background = roundedDrawable(
            if (toggleOn) Palette.ACCENT else Palette.PILL, ctx.dpf(99f)
        )
        val knob = View(ctx)
        knob.background = roundedDrawable(Color.WHITE, ctx.dpf(99f))
        val knobLp = FrameLayout.LayoutParams(ctx.dpf(16f), ctx.dpf(16f))
        knobLp.leftMargin = if (toggleOn) ctx.dpf(18f) else ctx.dpf(2f)
        knobLp.topMargin = ctx.dpf(2f)
        pill.addView(knob, knobLp)
        toggleRow.addView(pill, LinearLayout.LayoutParams(ctx.dpf(36f), ctx.dpf(20f)))

        toggleRow.setOnClickListener {
            dialog?.dismiss()
            onToggle(!toggleOn)
        }
        col.addView(toggleRow)

        col.addView(View(ctx), LinearLayout.LayoutParams(-1, ctx.dpf(12f)))
        dialog = bottomDialog(activity, col)
        dialog.show()
    }

    // ---------------- 多选列表 ----------------

    /**
     * 底部弹出的多选清单：勾选若干项后一次确认。
     * 相册批量放进文件夹、批量放入私密文件夹都用它。
     */
    fun showMultiPick(
        activity: Activity,
        title: String,
        rows: List<Pair<String, String>>,
        selected: Set<Int> = emptySet(),
        onConfirm: (Set<Int>) -> Unit
    ) {
        val ctx = activity
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.background = topRounded(Palette.SURFACE, ctx)
        col.addView(handleBar(ctx))

        val picked = LinkedHashSet(selected)
        val dialogHolder = arrayOfNulls<Dialog>(1)

        val header = LinearLayout(ctx)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(ctx.dpf(20f), ctx.dpf(4f), ctx.dpf(12f), ctx.dpf(8f))
        val titleCol = LinearLayout(ctx)
        titleCol.orientation = LinearLayout.VERTICAL
        titleCol.addView(ctx.textView(title, 16.5f, Palette.TEXT, true))
        val sub = ctx.textView("已选 0 项", 11.5f, Palette.TEXT_FAINT)
        sub.setPadding(0, ctx.dpf(3f), 0, 0)
        titleCol.addView(sub)
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        val ok = ctx.pillButton("完成", Palette.ACCENT, Color.WHITE, 13.5f, 18f, 9f)
        header.addView(ok)
        col.addView(header)

        val listCol = LinearLayout(ctx)
        listCol.orientation = LinearLayout.VERTICAL
        listCol.setPadding(ctx.dpf(10f), 0, ctx.dpf(10f), ctx.dpf(8f))
        val scroll = ScrollView(ctx)
        scroll.addView(listCol, FrameLayout.LayoutParams(-1, -2))
        col.addView(scroll, LinearLayout.LayoutParams(-1, ctx.dpf(380f)))

        fun refresh() {
            sub.text = "已选 ${picked.size} 项"
            ok.alpha = if (picked.isEmpty()) 0.45f else 1f
        }

        rows.forEachIndexed { index, (name, subtitle) ->
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(ctx.dpf(12f), ctx.dpf(11f), ctx.dpf(12f), ctx.dpf(11f))
            row.background = ctx.rippleBg(Color.TRANSPARENT, ctx.dpf(12f))

            val texts = LinearLayout(ctx)
            texts.orientation = LinearLayout.VERTICAL
            texts.addView(ctx.textView(name, 14.5f, Palette.TEXT, true))
            if (subtitle.isNotEmpty()) {
                val s = ctx.textView(subtitle, 11.5f, Palette.TEXT_FAINT)
                s.setPadding(0, ctx.dpf(2f), 0, 0)
                texts.addView(s)
            }
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))

            val checkWrap = FrameLayout(ctx)
            val checkIcon = ctx.iconView(R.drawable.ic_check, 13f, Color.WHITE)
            checkIcon.visibility = View.GONE
            checkWrap.addView(checkIcon, FrameLayout.LayoutParams(ctx.dpf(13f), ctx.dpf(13f), Gravity.CENTER))
            row.addView(checkWrap, LinearLayout.LayoutParams(ctx.dpf(22f), ctx.dpf(22f)))

            fun paint() {
                val on = picked.contains(index)
                checkWrap.background = if (on) roundedDrawable(Palette.ACCENT, ctx.dpf(99f))
                else roundedDrawable(Color.TRANSPARENT, ctx.dpf(99f), ctx.dpf(1.4f), Palette.CHECK_BORDER)
                checkIcon.visibility = if (on) View.VISIBLE else View.GONE
            }
            paint()
            row.setOnClickListener {
                if (picked.contains(index)) picked.remove(index) else picked.add(index)
                paint()
                refresh()
            }
            listCol.addView(row)
        }
        refresh()

        ok.setOnClickListener {
            dialogHolder[0]?.dismiss()
            onConfirm(picked.toSet())
        }
        val dialog = bottomDialog(activity, col)
        dialogHolder[0] = dialog
        dialog.show()
    }

    // ---------------- 通用弹窗 ----------------
    fun showInput(
        activity: Activity,
        title: String,
        initial: String,
        confirmLabel: String,
        onConfirm: (String) -> Unit
    ) {
        val ctx = activity
        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.background = roundedDrawable(Palette.SURFACE, ctx.dpf(22f))
        card.setPadding(ctx.dpf(22f), ctx.dpf(22f), ctx.dpf(22f), ctx.dpf(14f))

        card.addView(ctx.textView(title, 18f, Palette.TEXT, true))
        val input = EditText(ctx)
        input.setText(initial)
        input.setHintTextColor(Palette.TEXT_FAINT)
        input.setTextColor(Palette.TEXT)
        input.textSize = 15f
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.background = roundedDrawable(Palette.SURFACE_HI, ctx.dpf(12f))
        input.setPadding(ctx.dpf(14f), ctx.dpf(12f), ctx.dpf(14f), ctx.dpf(12f))
        input.setSelection(input.text.length)
        val ilp = LinearLayout.LayoutParams(-1, -2)
        ilp.topMargin = ctx.dpf(16f)
        card.addView(input, ilp)

        val actions = LinearLayout(ctx)
        actions.orientation = LinearLayout.HORIZONTAL
        actions.gravity = Gravity.END
        val aLp = LinearLayout.LayoutParams(-2, -2)
        aLp.topMargin = ctx.dpf(18f)
        actions.layoutParams = aLp
        val cancel = ctx.pillButton("取消", Color.TRANSPARENT, Palette.TEXT_DIM, 14f, 16f, 10f)
        val ok = ctx.pillButton(confirmLabel, Palette.ACCENT, Color.WHITE, 14f, 22f, 10f)
        val cLp = LinearLayout.LayoutParams(-2, -2)
        cLp.rightMargin = ctx.dpf(8f)
        actions.addView(cancel, cLp)
        actions.addView(ok)
        card.addView(actions)

        val dialog = centerDialog(activity, card)
        cancel.setOnClickListener { dialog.dismiss() }
        ok.setOnClickListener {
            onConfirm(input.text.toString().trim())
            dialog.dismiss()
        }
        dialog.show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    /**
     * 带「可滚动正文」的确认框。
     *
     * 整合多个相册时要把每个相册的真实路径列出来，十条八条就把对话框顶穿了，
     * 底下的确认按钮直接被挤到屏幕外，用户根本点不到下一步。
     * 这里把正文单独放进一个限高的 ScrollView：框本身大小固定，
     * 只有中间那段文字可以翻，按钮永远贴在框底。
     */
    fun showConfirmScrollable(
        activity: Activity,
        title: String,
        message: String,
        confirmLabel: String,
        danger: Boolean = false,
        /** 可选第二动作：「按目录结构」/「只做归类」这类二选一，放不下就留 null */
        secondaryLabel: String? = null,
        onSecondary: (() -> Unit)? = null,
        scrollMaxDp: Float = 240f,
        onConfirm: () -> Unit
    ) {
        val ctx = activity
        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.background = roundedDrawable(Palette.SURFACE, ctx.dpf(22f))
        card.setPadding(ctx.dpf(22f), ctx.dpf(22f), ctx.dpf(22f), ctx.dpf(16f))
        card.addView(ctx.textView(title, 18f, Palette.TEXT, true))

        val msg = ctx.textView(message, 13.5f, Palette.TEXT_DIM)
        msg.setTextIsSelectable(true)
        val sv = ScrollView(ctx)
        sv.isVerticalScrollBarEnabled = true
        sv.addView(msg, FrameLayout.LayoutParams(-1, -2))
        val slp = LinearLayout.LayoutParams(-1, ctx.dpf(scrollMaxDp))
        slp.topMargin = ctx.dpf(10f)
        card.addView(sv, slp)

        val actions = LinearLayout(ctx)
        actions.orientation = LinearLayout.HORIZONTAL
        actions.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        val aLp = LinearLayout.LayoutParams(-2, -2)
        aLp.topMargin = ctx.dpf(18f)
        actions.layoutParams = aLp
        // 三个按钮挤一行会互相顶掉，取消单独走向左对齐的「文字按钮」
        val cancel = ctx.textView("取消", 13.5f, Palette.TEXT_DIM, false)
        cancel.setPadding(ctx.dpf(6f), ctx.dpf(10f), ctx.dpf(6f), ctx.dpf(10f))
        val ok = ctx.pillButton(
            confirmLabel,
            if (danger) Palette.DANGER else Palette.ACCENT,
            Color.WHITE, 13f, 20f, 10f
        )
        var second: TextView? = null
        if (secondaryLabel != null) {
            val sec = ctx.pillButton(secondaryLabel, Palette.SURFACE_HI, Palette.TEXT, 13f, 20f, 10f)
            val sLp = LinearLayout.LayoutParams(-2, -2)
            sLp.rightMargin = ctx.dpf(8f)
            actions.addView(sec, sLp)
            second = sec
        }
        val cLp = LinearLayout.LayoutParams(-2, -2)
        cLp.rightMargin = ctx.dpf(8f)
        actions.addView(cancel, cLp)
        actions.addView(ok)
        card.addView(actions)

        val dialog = centerDialog(activity, card)
        cancel.setOnClickListener { dialog.dismiss() }
        second?.setOnClickListener {
            dialog.dismiss()
            onSecondary?.invoke()
        }
        ok.setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }
        dialog.show()
    }

    fun showConfirm(
        activity: Activity,
        title: String,
        message: String,
        confirmLabel: String,
        danger: Boolean = false,
        onConfirm: () -> Unit
    ) {
        val ctx = activity
        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.background = roundedDrawable(Palette.SURFACE, ctx.dpf(22f))
        card.setPadding(ctx.dpf(22f), ctx.dpf(22f), ctx.dpf(22f), ctx.dpf(16f))
        card.addView(ctx.textView(title, 18f, Palette.TEXT, true))
        val msg = ctx.textView(message, 13.5f, Palette.TEXT_DIM)
        val mlp = LinearLayout.LayoutParams(-1, -2)
        mlp.topMargin = ctx.dpf(10f)
        card.addView(msg, mlp)

        val actions = LinearLayout(ctx)
        actions.orientation = LinearLayout.HORIZONTAL
        actions.gravity = Gravity.END
        val aLp = LinearLayout.LayoutParams(-2, -2)
        aLp.topMargin = ctx.dpf(20f)
        actions.layoutParams = aLp
        val cancel = ctx.pillButton("取消", Color.TRANSPARENT, Palette.TEXT_DIM, 14f, 16f, 10f)
        val ok = ctx.pillButton(
            confirmLabel,
            if (danger) Palette.DANGER else Palette.ACCENT,
            Color.WHITE, 14f, 22f, 10f
        )
        val cLp = LinearLayout.LayoutParams(-2, -2)
        cLp.rightMargin = ctx.dpf(8f)
        actions.addView(cancel, cLp)
        actions.addView(ok)
        card.addView(actions)

        val dialog = centerDialog(activity, card)
        cancel.setOnClickListener { dialog.dismiss() }
        ok.setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }
        dialog.show()
    }

    /**
     * 结果报告框。
     *
     * 用来取代「几秒钟就消失的小气泡」——批量搬运/还原这种操作可能出现部分目录失败，
     * 失败的目录名、原因、怎么解决都得能一条条看完，所以正文放进 ScrollView，
     * 长内容也不会超出屏幕。
     */
    fun showReport(
        activity: Activity,
        title: String,
        message: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null
    ) {
        val ctx = activity
        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.background = roundedDrawable(Palette.SURFACE, ctx.dpf(22f))
        card.setPadding(ctx.dpf(22f), ctx.dpf(22f), ctx.dpf(22f), ctx.dpf(16f))

        card.addView(ctx.textView(title, 17f, Palette.TEXT, true))

        val body = ctx.textView(message, 13f, Palette.TEXT_DIM)
        body.setLineSpacing(ctx.dpf(3f).toFloat(), 1f)

        val scroll = android.widget.ScrollView(ctx)
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(body, FrameLayout.LayoutParams(-1, -2))
        val longText = message.length > 380
        val slp = LinearLayout.LayoutParams(-1, if (longText) ctx.dpf(300f) else -2)
        slp.topMargin = ctx.dpf(12f)
        card.addView(scroll, slp)

        val actions = LinearLayout(ctx)
        actions.orientation = LinearLayout.HORIZONTAL
        actions.gravity = Gravity.END
        val alp = LinearLayout.LayoutParams(-2, -2)
        alp.topMargin = ctx.dpf(18f)
        actions.layoutParams = alp

        val dialog = centerDialog(activity, card)
        if (actionLabel != null) {
            val cancel = ctx.pillButton("关闭", Color.TRANSPARENT, Palette.TEXT_DIM, 14f, 16f, 10f)
            val act = ctx.pillButton(actionLabel, Palette.ACCENT, Color.WHITE, 14f, 22f, 10f)
            val clp = LinearLayout.LayoutParams(-2, -2)
            clp.rightMargin = ctx.dpf(8f)
            actions.addView(cancel, clp)
            actions.addView(act)
            cancel.setOnClickListener { dialog.dismiss() }
            act.setOnClickListener {
                dialog.dismiss()
                onAction?.invoke()
            }
        } else {
            val ok = ctx.pillButton("知道了", Palette.ACCENT, Color.WHITE, 14f, 26f, 10f)
            actions.addView(ok)
            ok.setOnClickListener { dialog.dismiss() }
        }
        card.addView(actions)
        dialog.show()
    }

    fun showMessage(
        activity: Activity,
        iconRes: Int,
        title: String,
        message: String,
        actionLabel: String,
        onAction: (() -> Unit)? = null
    ) {
        val ctx = activity
        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.gravity = Gravity.CENTER_HORIZONTAL
        card.background = roundedDrawable(Palette.SURFACE, ctx.dpf(24f))
        card.setPadding(ctx.dpf(24f), ctx.dpf(26f), ctx.dpf(24f), ctx.dpf(18f))

        val iconWrap = FrameLayout(ctx)
        iconWrap.background = roundedDrawable(Palette.ACCENT_SOFT, ctx.dpf(99f))
        val icon = ctx.iconView(iconRes, 26f, Palette.ACCENT)
        iconWrap.addView(icon, FrameLayout.LayoutParams(ctx.dpf(26f), ctx.dpf(26f), Gravity.CENTER))
        card.addView(iconWrap, LinearLayout.LayoutParams(ctx.dpf(56f), ctx.dpf(56f)))

        val t = ctx.textView(title, 18f, Palette.TEXT, true)
        t.gravity = Gravity.CENTER
        val tlp = LinearLayout.LayoutParams(-1, -2)
        tlp.topMargin = ctx.dpf(16f)
        card.addView(t, tlp)

        val m = ctx.textView(message, 13.5f, Palette.TEXT_DIM)
        m.gravity = Gravity.CENTER
        val mlp = LinearLayout.LayoutParams(-1, -2)
        mlp.topMargin = ctx.dpf(8f)
        card.addView(m, mlp)

        val btn = ctx.pillButton(actionLabel, Palette.ACCENT, Color.WHITE, 15f, 32f, 12f)
        val blp = LinearLayout.LayoutParams(-1, -2)
        blp.topMargin = ctx.dpf(22f)
        card.addView(btn, blp)

        val dialog = centerDialog(activity, card)
        btn.setOnClickListener {
            dialog.dismiss()
            onAction?.invoke()
        }
        dialog.show()
    }
}
