package com.luma.gallery

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.luma.gallery.data.AlbumRef
import com.luma.gallery.data.DirRef
import com.luma.gallery.data.FolderRef
import com.luma.gallery.data.NameOrder
import com.luma.gallery.data.Nomedia
import com.luma.gallery.data.RealVault
import com.luma.gallery.data.RestoreMeta
import com.luma.gallery.data.ScanManager
import com.luma.gallery.data.DuplicateSession
import com.luma.gallery.data.DuplicateStore
import com.luma.gallery.data.Settings
import com.luma.gallery.data.Tips
import com.luma.gallery.data.VAULT_DECOY_FOLDER_ID
import com.luma.gallery.data.VAULT_FOLDER_ID
import com.luma.gallery.data.VAULT_MEDIA_NAME
import com.luma.gallery.data.VAULT_NAME
import com.luma.gallery.data.isVaultMediaKey
import com.luma.gallery.data.VaultUnlock
import com.luma.gallery.data.isVaultFolder
import com.luma.gallery.data.vaultMediaKeyOf
import com.luma.gallery.model.MediaItem
import com.luma.gallery.model.formatSize
import com.luma.gallery.ui.BusyOverlay
import com.luma.gallery.ui.MediaActions
import com.luma.gallery.ui.MediaGridAdapter
import com.luma.gallery.ui.MediaShare
import com.luma.gallery.ui.AlbumGridAdapter
import com.luma.gallery.ui.CoverPicker
import com.luma.gallery.ui.DirBrowserAdapter
import com.luma.gallery.ui.NoteFont
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.PullRefreshLayout
import com.luma.gallery.ui.Sheets
import com.luma.gallery.ui.StickyDateDecoration
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.TimelineBar
import com.luma.gallery.ui.VaultInfo
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.pillButton
import com.luma.gallery.ui.pressFeedback
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.softElevation
import com.luma.gallery.ui.textView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : GalleryActivity(), MediaActions {

    companion object {
        const val EXTRA_OPEN_SCAN = "open_scan"
        const val REQ_NOTIF = 9003
        const val REQ_VAULT = 9004
        const val REQ_PICK_MEDIA = 9005
        const val REQ_SETTINGS = 9006
    }

    private enum class Tab { ALL, PHOTOS, VIDEOS, ALBUMS }

    private lateinit var root: LinearLayout
    private lateinit var statusSpacer: View
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    /**
     * 顶层头部：大字的「全部 / 相册」两个 tab，选中项下面一条会滑动的短线。
     * 进入文件夹 / 相册 / 目录之后换回 [titleView] 显示名称。
     */
    private lateinit var bigTabsRow: FrameLayout
    private lateinit var tabAllView: TextView
    private lateinit var tabAlbumsView: TextView
    private lateinit var tabIndicator: View
    /** 只属于「全部」的二级筛选：照片 / 视频，胶囊滑块会在两者之间平移 */
    private lateinit var filterRow: FrameLayout
    private lateinit var filterPhotos: TextView
    private lateinit var filterVideos: TextView
    private lateinit var filterThumb: View
    private lateinit var filterTrack: FrameLayout
    private lateinit var chipsRow: LinearLayout
    private lateinit var selectRow: LinearLayout
    private lateinit var selectCount: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var pull: PullRefreshLayout
    private lateinit var emptyView: LinearLayout
    private lateinit var emptyTitle: TextView
    private lateinit var emptyDesc: TextView
    private lateinit var emptyAction: TextView
    private lateinit var bottomBar: LinearLayout
    private lateinit var loadingView: LinearLayout
    private lateinit var colHint: TextView
    private lateinit var backBtn: ImageView
    private lateinit var actionRow: LinearLayout
    private lateinit var contentArea: FrameLayout

    /** 右侧月份刻度 + 顶部吸顶月份标题：只在按时间排序时启用 */
    private lateinit var timelineBar: TimelineBar
    private lateinit var stickyDate: StickyDateDecoration

    /** 回到顶部的浮动圆钮 */
    private lateinit var topFab: FrameLayout
    private var fabVisible = false

    /** 顶部胶囊上一次的选中状态，见 updateChips */
    private var chipsStateKey: String? = null

    private lateinit var vaultLockBtn: ImageView
    private lateinit var albumBar: LinearLayout
    private lateinit var albumBarAdd: TextView
    private lateinit var albumBarMerge: TextView
    private lateinit var albumBarVault: TextView
    private lateinit var albumBarRemove: TextView
    private lateinit var albumBarDelete: FrameLayout
    private lateinit var vaultOutBtn: TextView

    private lateinit var mediaAdapter: MediaGridAdapter
    private lateinit var albumAdapter: AlbumGridAdapter
    private lateinit var dirAdapter: DirBrowserAdapter

    /** 「按文件夹结构」浏览时当前所处的目录（相对路径，空串 = 根） */
    private var dirPath = ""
    private val chipViews = HashMap<Tab, TextView>()

    private var tab = Tab.ALL
    private var albumKey: String? = null
    /**
     * 进入某个相册之前停在哪一栏（相册页 / 全部）。
     * 相册内部只保留「全部 / 照片 / 视频」三档，退出时要回到进来时的那一栏，
     * 否则从相册返回会莫名其妙落在「全部」。
     */
    private var albumBackTab = Tab.ALBUMS
    private var folderId = 0L
    private var sortIndex = 0

    /** 「启动时打开 = 上次停留的界面」要还原的位置，等媒体库读出来后再套用 */
    private var pendingFolderId = 0L
    private var pendingAlbumKey = ""
    /** 从搜索页直接跳到某个文件夹时，不让「上次停留」把它覆盖掉 */
    private var openedFromIntent = false
    /** true = 不再按日期分段，所有内容连续排布 */
    private var hideTimeGroup = false
    private var spanCount = 3
    private var albumSpanCount = 2
    /** 私密文件夹里相册页的列数：默认 3，捏合后单独记住，不被公开页的设置顶掉 */
    private var vaultAlbumSpan = 3
    private var selectionMode = false
    private val selection = LinkedHashSet<Long>()

    /** 相册多选（长按相册 → 选择）：批量放进文件夹 */
    private var albumSelectionMode = false
    private val albumSelection = LinkedHashSet<String>()
    private var albumCandidates: List<AlbumRef> = emptyList()
    private var vaultFlowEnter = false

    /**
     * 首屏数据是否已经到位（缓存读到了，或者第一轮扫描结束）。
     * 没到位之前只显示加载态，别把「0 项」画给用户看。
     */
    private var bootReady = false

    /** 用户手动捏合调过列数后，启动设置里的默认列数就不再覆盖 */
    private var spanTouched = false

    /** 当前文件夹里直接铺出来的媒体（私密内容，或「按路径存到相册列表」的目录内容） */
    private var shownFolderMedias: List<MediaItem> = emptyList()

    private var zoomStartSpan = 3
    private var zoomAccum = 1f
    private lateinit var scaleDetector: ScaleGestureDetector

    private lateinit var scanRing: ScanRingView
    private var scanDialog: ScanDialog? = null

    private val sortNames = arrayOf(
        "按时间（新→旧）",
        "按时间（旧→新）",
        "按文件大小（大→小）",
        "按文件夹结构（逐层浏览）",
        "按名称（A→Z）"
    )

    private val repoListener: () -> Unit = {
        runOnUiThread {
            // 数据变了，列表缓存整体作废
            listCache.clear()
            seenVersion = repo.dataVersion
            render()
        }
    }

    /** 建界面时用的深浅色。别用 Palette.dark 比，设置页自己会改 Palette，
     *  那样回到主页就永远「觉得没变」，非要重启才刷新 */
    private var builtDark = true

    override fun onCreate(savedInstanceState: Bundle?) {
        // 明信片要用的四个字体文件加起来十几 MB，趁启动的空档先在后台读进内存，
        // 免得到时候打开明信片，第一帧要等字体加载，卡一下
        Thread { runCatching { NoteFont.of(applicationContext, 0) } }.start()

        super.onCreate(savedInstanceState)
        builtDark = Palette.dark
        openedFromIntent = (intent?.getLongExtra("openFolderId", 0L) ?: 0L) != 0L
        applyLaunchSettings(savedInstanceState)
        // 从搜索页点文件夹跳过来时，直接落到那个文件夹
        intent?.getLongExtra("openFolderId", 0L)?.let { id ->
            if (id != 0L) {
                tab = Tab.ALBUMS
                albumKey = null
                folderId = id
            }
        }
        buildUi()
        mediaAdapter = MediaGridAdapter(this, this)
        mediaAdapter.onOpenFolder = { bucketId ->
            albumBackTab = tab
            albumKey = "bucket:$bucketId"
            render()
        }
        dirAdapter = DirBrowserAdapter(this, this) { ref ->
            dirPath = ref.path
            render()
            recycler.scrollToPosition(0)
        }
        albumAdapter = AlbumGridAdapter(
            this,
            onOpen = { ref ->
                if (albumSelectionMode) toggleAlbumSelect(ref) else openAlbumRef(ref)
            },
            onCreate = { promptCreateAlbum() },
            onCreateFolder = { promptCreateFolder() },
            onOpenFolder = { ref ->
                // id == 0 表示「这个真实目录还没被登记过」：点开时才登记成应用内文件夹，
                // 这样一层层点下去，每一层都会留下一个可以继续往下走的文件夹
                folderId = if (ref.id == 0L) {
                    if (ref.path.isBlank()) folderId
                    else repo.createFolderForPath(ref.path, folderId)
                } else ref.id
                render()
                recycler.scrollToPosition(0)
            },
            onFolderLongPress = { ref -> if (ref.id != 0L) showFolderMenu(ref) },
            onAlbumLongPress = { ref, cell ->
                if (inVaultTreeNow()) showVaultAlbumMenu(ref, cell) else beginAlbumDrag(ref, cell)
            },
            onAlbumTouch = { ref, cell, ev -> handleAlbumDragTouch(ref, cell, ev) },
            onOpenVault = { openVaultFlow() },
            onAddVaultContent = { showVaultAddSheet() },
            onToggleAlbumSelect = { ref -> toggleAlbumSelect(ref) },
            onOpenMedia = { item ->
                val ids = shownFolderMedias.map { it.id }.toLongArray()
                startActivity(Intent(this, ViewerActivity::class.java).apply {
                    putExtra("ids", ids)
                    putExtra("pos", ids.indexOf(item.id).coerceAtLeast(0))
                })
            },
            onMediaLongPress = { item -> showVaultMediaMenu(item) }
        )
        recycler.adapter = mediaAdapter
        recycler.layoutManager = makeGrid(spanCount)
        setupGestures()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    albumSelectionMode -> exitAlbumSelection()
                    selectionMode -> exitSelection()
                    isDirBrowser() && dirPath.isNotEmpty() -> {
                        dirPath = dirPath.substringBeforeLast('/', "")
                        render()
                        recycler.scrollToPosition(0)
                    }
                    albumKey != null -> {
                        albumKey = null
                        tab = albumBackTab
                        render()
                    }
                    folderId != 0L -> {
                        folderId = repo.folder(folderId)?.parentId ?: 0L
                        render()
                    }
                    tab != Tab.ALL -> {
                        tab = Tab.ALL
                        render()
                    }
                    else -> requestExit()
                }
            }
        })

        loadInitial()
        // 崩溃堆栈不再每次启动都弹：全部收进「设置 → 查看崩溃日志」，
        // 需要时再翻，免得死机过一次之后每次打开都被旧记录糊一脸。
    }

    /** 启动时按设置决定：先看哪个板块、几列、什么排序 */
    private fun applyLaunchSettings(state: Bundle?) {
        hideTimeGroup = Settings.hideTimeGroup(this)
        sortIndex = Settings.defaultSort(this)
        if (!spanTouched) spanCount = Settings.gridSpan(this)
        albumSpanCount = Settings.albumSpan(this)
        vaultAlbumSpan = Settings.vaultSpan(this)
        if (state != null) {
            // 重建（横竖屏切换 / 换主题）时保留当前板块，不要跳回设置的首页
            tab = when (state.getInt("tab", 0)) {
                1 -> Tab.PHOTOS
                2 -> Tab.VIDEOS
                3 -> Tab.ALBUMS
                else -> Tab.ALL
            }
            return
        }
        tab = when (Settings.startTab(this)) {
            Settings.START_PHOTOS -> Tab.PHOTOS
            Settings.START_VIDEOS -> Tab.VIDEOS
            Settings.START_ALBUMS -> Tab.ALBUMS
            Settings.START_LAST -> Tab.values().getOrElse(Settings.lastTab(this)) { Tab.ALL }
            else -> Tab.ALL
        }
        // 选了「上次停留的界面」：位置等媒体库读出来之后再还原（要确认文件夹还在）
        if (Settings.startTab(this) == Settings.START_LAST && !openedFromIntent) {
            pendingFolderId = Settings.lastFolderId(this)
            pendingAlbumKey = Settings.lastAlbumKey(this)
        }
    }

    /**
     * 还原上次停留的文件夹 / 相册。
     *
     * 必须等 [MediaRepository] 读完缓存再调用：文件夹可能已经被解散、相册可能已经空了，
     * 直接套用就会落在一个不存在的页面上。私密文件夹永远不还原，
     * 否则等于绕过了密码。
     */
    private fun restorePendingLocation() {
        val fid = pendingFolderId
        val key = pendingAlbumKey
        pendingFolderId = 0L
        pendingAlbumKey = ""
        if (fid != 0L && fid != VAULT_FOLDER_ID && repo.folder(fid) != null &&
            !repo.inVaultTree(fid)
        ) {
            folderId = fid
            albumKey = null
            tab = Tab.ALBUMS
            return
        }
        // 相册如果在私密里，也不还原（成员列表会把私密内容带出来）
        val albumFolder = key.takeIf { it.isNotBlank() }?.let { k ->
            if (k.startsWith("user:")) {
                val id = k.removePrefix("user:").toLongOrNull() ?: 0L
                repo.userAlbumRefs(includeVault = true).firstOrNull { it.userAlbumId == id }?.folderId
            } else null
        } ?: 0L
        if (key.isNotBlank() && !repo.inVaultTree(albumFolder) && repo.albumItems(key).isNotEmpty()) {
            albumKey = key
            // 相册里只有「全部 / 照片 / 视频」三档
            albumBackTab = Tab.ALBUMS
            if (tab == Tab.ALBUMS) tab = Tab.ALL
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab.ordinal)
    }

    override fun onPause() {
        super.onPause()
        Settings.setLastTab(this, tab.ordinal)
        // 私密文件夹不记：下次启动直接还原等于绕过密码。
        // 必须用「整棵子树」判断：私密里的子文件夹同样不能记。
        if (!inVaultTreeNow()) {
            Settings.setLastFolderId(this, folderId)
            Settings.setLastAlbumKey(this, albumKey.orEmpty())
        } else {
            Settings.setLastFolderId(this, 0L)
            Settings.setLastAlbumKey(this, "")
        }
    }

    override fun onResume() {
        super.onResume()
        // 拿到权限之后再注册媒体库监听，别的地方新增/删除的文件也能自动进来
        if (hasPermission()) repo.ensureObserving()
        // 设置里换了深浅色：重建一次，让所有按旧配色建好的视图换掉
        val want = Settings.isDark(this)
        if (::root.isInitialized && want != builtDark) {
            Palette.apply(want)
            recreate()
            return
        }
        // 从「所有文件访问」授权页回来，继续刚才被挡下的 .nomedia 操作
        pendingNomediaDirs?.let { dirs ->
            val granted = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
                Environment.isExternalStorageManager()
            if (granted) {
                pendingNomediaDirs = null
                doEnableNomedia(dirs)
            }
        }
        // 从私密文件夹回来：容器停在半空的话（动画被打断、密码页直接关掉），原地复位
        if (::pull.isInitialized) pull.resetQuietly()
        // 密码页 / 设置页可能刚改过密码或诱饵密码：把内存里的状态和磁盘对一次，
        // 否则「刚设完诱饵密码，回来还是显示未设置」
        if (hasPermission()) {
            repo.reloadVault()
            // 停在私密文件夹里时，顺便核对一遍 .nomedia 与当前内容的目录是否对得上
            if (isVaultFolder(folderId)) syncVaultHidingQuietly()
        }
    }

    /** 进入私密文件夹 / 回到私密文件夹时的一次静默对账，不弹任何浮层 */
    private fun syncVaultHidingQuietly() {
        // 索引都还没读出来时不要动磁盘：这时候算出来的目录必然不全
        if (repo.items.isEmpty()) return
        val want = vaultDirs()
        if (want.isEmpty() || Nomedia.dirs(this).isEmpty()) return
        lifecycleScope.launch {
            val changed = withContext(Dispatchers.IO) {
                Nomedia.reconcile(this@MainActivity, repo.items, want).changed
            }
            if (changed) {
                withContext(Dispatchers.IO) { repo.refresh() }
                render()
            }
        }
    }

    private var pendingNomediaDirs: Set<String>? = null

    /** 正在跑的阻塞式进度浮层（批量搬运/还原期间不许做别的） */
    private var busyOverlay: BusyOverlay? = null

    private var touchInGrid = false

    // ---------------------------------------------------------------- 退出二次确认

    private var exitArmedAt = 0L
    private var exitHint: View? = null
    private val hideExitHint = Runnable {
        exitHint?.animate()?.alpha(0f)?.setDuration(180)?.withEndAction {
            exitHint?.let { contentArea.removeView(it) }
            exitHint = null
        }?.start()
        exitArmedAt = 0L
    }

    /** 第一次返回只弹一个浮动提示，再滑一次才真的退出 */
    private fun requestExit() {
        // 进度浮层还在跑的时候，返回键一律不理——半截状态退出会让人以为操作成功了
        if (busyOverlay != null || BusyOverlay.isShowing) return
        val now = android.os.SystemClock.uptimeMillis()
        if (exitArmedAt != 0L && now - exitArmedAt < 2400L) {
            contentArea.removeCallbacks(hideExitHint)
            exitHint?.let { contentArea.removeView(it) }
            exitHint = null
            exitArmedAt = 0L
            finish()
            return
        }
        exitArmedAt = now
        showExitHint()
    }

    private fun showExitHint() {
        if (exitHint == null) {
            val pill = LinearLayout(this)
            pill.orientation = LinearLayout.HORIZONTAL
            pill.gravity = Gravity.CENTER_VERTICAL
            pill.setPadding(dpf(16f), dpf(10f), dpf(18f), dpf(10f))
            pill.background = roundedDrawable(0xE61C1C22.toInt(), dpf(999f), dpf(1f), 0x33FFFFFF)
            pill.elevation = dpf(8f).toFloat()
            val icon = iconView(R.drawable.ic_back, 16f, 0xE6FFFFFF.toInt())
            pill.addView(icon, LinearLayout.LayoutParams(dpf(16f), dpf(16f)).also {
                it.rightMargin = dpf(8f)
            })
            pill.addView(textView("再滑一次退出", 13.5f, 0xFFFFFFFF.toInt(), true))
            pill.alpha = 0f
            val lp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            lp.bottomMargin = dpf(110f)
            contentArea.addView(pill, lp)
            pill.animate().alpha(1f).setDuration(160).start()
            exitHint = pill
        }
        contentArea.removeCallbacks(hideExitHint)
        contentArea.postDelayed(hideExitHint, 2400)
    }

    /**
     * 双指缩放与板块横滑放在 Activity 分发层处理：
     * 网格格子本身是可点击的，会把事件吃掉，挂在 RecyclerView 上的监听收不到手势。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::scaleDetector.isInitialized && ::recycler.isInitialized && recycler.isAttachedToWindow) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val loc = IntArray(2)
                    recycler.getLocationOnScreen(loc)
                    touchInGrid = ev.rawX >= loc[0] && ev.rawX <= loc[0] + recycler.width &&
                        ev.rawY >= loc[1] && ev.rawY <= loc[1] + recycler.height
                    if (touchInGrid) {
                        scaleDetector.onTouchEvent(ev)
                        trackTabSwipe(ev)
                    } else {
                        swipeAbort = true
                    }
                }

                else -> if (touchInGrid) {
                    scaleDetector.onTouchEvent(ev)
                    // 横滑一旦接管，后面的 MOVE / UP 就不再下发给网格
                    if (trackTabSwipe(ev)) return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onStart() {
        super.onStart()
        repo.addListener(repoListener)
        ScanManager.addListener(scanListener)
        onScanStateChanged()
        /*
         * 离开这一屏的这段时间里，媒体库可能已经变了（导出视频、保存图片、删文件）。
         * onStop 里监听器是摘掉的，所以那些通知收不到——回来时用版本号比一下，
         * 变过就重画一遍，用户不用手动下拉刷新。
         */
        if (::recycler.isInitialized && repo.dataVersion != seenVersion) {
            seenVersion = repo.dataVersion
            listCache.clear()
            render()
        }
        if (repo.libraryDirty) repo.refreshSoon()
        if (intent?.getBooleanExtra(EXTRA_OPEN_SCAN, false) == true) {
            intent?.removeExtra(EXTRA_OPEN_SCAN)
            handleScanOpen()
        }
    }

    /** 上一次渲染时看到的数据版本 */
    private var seenVersion = -1L

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_SCAN, false)) {
            intent.removeExtra(EXTRA_OPEN_SCAN)
            handleScanOpen()
        }
        val openFolder = intent.getLongExtra("openFolderId", 0L)
        if (openFolder != 0L) {
            intent.removeExtra("openFolderId")
            tab = Tab.ALBUMS
            albumKey = null
            folderId = openFolder
            render()
            recycler.scrollToPosition(0)
        }
    }

    override fun onStop() {
        repo.removeListener(repoListener)
        ScanManager.removeListener(scanListener)
        super.onStop()
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi() {
        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Palette.BG)
        setContentView(root)
        statusSpacer = View(this)
        topBarAll()
        contentArea()
        installInsets(root) { _, _ ->
            statusSpacer.layoutParams = LinearLayout.LayoutParams(-1, insetTop)
            (bottomBar.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.bottomMargin = dpf(14f) + if (insetBottom > dpf(10f)) insetBottom - dpf(10f) else 0
                bottomBar.layoutParams = it
            }
        }
    }

    private fun topBarAll() {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.VERTICAL
        bar.setBackgroundColor(Palette.BG)
        bar.addView(statusSpacer, LinearLayout.LayoutParams(-1, 0))

        // 第一行：标题 + 操作
        val headRow = LinearLayout(this)
        headRow.orientation = LinearLayout.HORIZONTAL
        headRow.gravity = Gravity.CENTER_VERTICAL
        headRow.setPadding(dpf(18f), dpf(6f), dpf(10f), dpf(6f))

        backBtn = iconView(R.drawable.ic_back, 20f, Palette.TEXT)
        backBtn.visibility = View.GONE
        backBtn.background = rippleBg(Color.TRANSPARENT, dpf(22f), Palette.PRESS)
        val blp = LinearLayout.LayoutParams(dpf(38f), dpf(38f))
        blp.rightMargin = dpf(6f)
        headRow.addView(backBtn, blp)
        backBtn.setOnClickListener {
            when {
                albumSelectionMode -> exitAlbumSelection()
                selectionMode -> exitSelection()
                isDirBrowser() && dirPath.isNotEmpty() ->
                    dirPath = dirPath.substringBeforeLast('/', "")
                albumKey != null -> {
                    albumKey = null
                    tab = albumBackTab
                }
                folderId != 0L -> folderId = repo.folder(folderId)?.parentId ?: 0L
            }
            render()
        }

        val titleCol = LinearLayout(this)
        titleCol.orientation = LinearLayout.VERTICAL
        /*
         * 顶层导航改成「两个大字」：全部 / 相册。
         *
         * 以前的版面是「一个 23sp 的大字 + 下面一排四个胶囊」，大字写的又是当前板块，
         * 与那排胶囊里的同名项重复，一眼看过去像标题写错了。
         * 现在大字本身就是一级导航：全部（照片+视频混排）和相册（相册集合）。
         * 具体到「只看照片 / 只看视频」这种二级筛选，收进下面的胶囊条里，
         * 只在「全部」这一侧出现——选了相册就没有第二排，版面立刻长回来。
         */
        bigTabsRow = FrameLayout(this)
        val tabsLine = LinearLayout(this)
        tabsLine.orientation = LinearLayout.HORIZONTAL
        tabsLine.gravity = Gravity.BOTTOM
        tabAllView = bigTabText("全部") { onBigTab(Tab.ALL) }
        tabAlbumsView = bigTabText("相册") { onBigTab(Tab.ALBUMS) }
        val allTp = LinearLayout.LayoutParams(-2, -2)
        allTp.rightMargin = dpf(24f)
        tabsLine.addView(tabAllView, allTp)
        tabsLine.addView(tabAlbumsView, LinearLayout.LayoutParams(-2, -2))
        bigTabsRow.addView(tabsLine, FrameLayout.LayoutParams(-2, -2))
        tabIndicator = View(this)
        tabIndicator.background = roundedDrawable(Palette.ACCENT, dpf(2f))
        bigTabsRow.addView(
            tabIndicator,
            FrameLayout.LayoutParams(dpf(24f), dpf(3f)).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                bottomMargin = dpf(2f)
            }
        )
        bigTabsRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            moveTabIndicator(false)
        }

        titleView = textView("全部", 23f, Palette.TEXT, true)
        subtitleView = textView("正在读取…", 11.5f, Palette.TEXT_FAINT)
        subtitleView.setPadding(0, dpf(2f), 0, 0)
        titleCol.addView(bigTabsRow)
        titleCol.addView(titleView)
        titleCol.addView(subtitleView)
        headRow.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

        actionRow = LinearLayout(this)
        actionRow.orientation = LinearLayout.HORIZONTAL
        actionRow.gravity = Gravity.CENTER_VERTICAL
        fun actionIcon(res: Int, desc: String, click: () -> Unit) {
            val iv = iconView(res, 21f, Palette.TEXT)
            val lp = LinearLayout.LayoutParams(dpf(40f), dpf(40f))
            iv.layoutParams = lp
            iv.background = rippleBg(Color.TRANSPARENT, dpf(20f), Palette.PRESS)
            iv.setPadding(dpf(10f), dpf(10f), dpf(10f), dpf(10f))
            iv.contentDescription = desc
            iv.setOnClickListener { click() }
            iv.pressFeedback(0.90f)
            actionRow.addView(iv)
        }
        // 右上角圆环进度：扫描时出现，点开看详情
        scanRing = ScanRingView(this)
        scanRing.visibility = View.GONE
        val ringLp = LinearLayout.LayoutParams(dpf(34f), dpf(34f))
        ringLp.rightMargin = dpf(4f)
        scanRing.layoutParams = ringLp
        scanRing.background = rippleBg(Color.TRANSPARENT, dpf(17f), Palette.PRESS)
        scanRing.contentDescription = "扫描进度"
        scanRing.setOnClickListener { showScanDialog() }
        actionRow.addView(scanRing)

        // 仅在私密文件夹内部出现的「锁定」按钮
        vaultLockBtn = iconView(R.drawable.ic_lock, 21f, 0xFFB9A9FF.toInt())
        vaultLockBtn.background = rippleBg(Color.TRANSPARENT, dpf(20f), Palette.PRESS)
        vaultLockBtn.setPadding(dpf(10f), dpf(10f), dpf(10f), dpf(10f))
        vaultLockBtn.contentDescription = "锁定私密文件夹"
        vaultLockBtn.visibility = View.GONE
        vaultLockBtn.setOnClickListener {
            folderId = 0L
            albumKey = null
            render()
            toast("私密文件夹已锁定")
        }
        actionRow.addView(vaultLockBtn, LinearLayout.LayoutParams(dpf(40f), dpf(40f)))

        actionIcon(R.drawable.ic_search, "搜索") { startActivity(SearchActivity.intent(this)) }
        actionIcon(R.drawable.ic_dedupe, "相似项") { openDuplicates() }
        actionIcon(R.drawable.ic_sort, "排序") { showSortSheet() }
        actionIcon(R.drawable.ic_more, "更多") { showMoreSheet() }
        headRow.addView(actionRow, LinearLayout.LayoutParams(-2, -2))
        bar.addView(headRow, LinearLayout.LayoutParams(-1, -2))

        /*
         * 顶层「全部」下面的二级筛选：照片 / 视频。
         *
         * 宽度按文字实测（照片、视频都是两个汉字，等宽），选中块用 translationX
         * 平移过去，而不是重建一份背景——每帧只改一个位移，比重设 drawable 稳得多。
         * 两个都不选 = 全部（照片视频混排），再点一下当前项就退回全部。
         */
        filterRow = FrameLayout(this)
        filterRow.setPadding(dpf(18f), 0, dpf(18f), dpf(10f))
        filterTrack = FrameLayout(this)
        filterTrack.background = roundedDrawable(Palette.ROW_TINT, dpf(99f))
        filterTrack.setPadding(dpf(3f), dpf(3f), dpf(3f), dpf(3f))
        filterThumb = View(this)
        filterThumb.background =
            roundedDrawable(Palette.SURFACE_HI, dpf(99f), dpf(1f), Palette.STROKE_SOFT)
        filterThumb.alpha = 0f
        filterTrack.addView(filterThumb, FrameLayout.LayoutParams(0, 0))
        val filterLine = LinearLayout(this)
        filterLine.orientation = LinearLayout.HORIZONTAL
        filterPhotos = filterChip("照片", Tab.PHOTOS)
        filterVideos = filterChip("视频", Tab.VIDEOS)
        filterLine.addView(filterPhotos, LinearLayout.LayoutParams(-2, -2))
        filterLine.addView(filterVideos, LinearLayout.LayoutParams(-2, -2))
        filterTrack.addView(filterLine, FrameLayout.LayoutParams(-2, -2))
        filterRow.addView(filterTrack, FrameLayout.LayoutParams(-2, -2))
        filterLine.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncFilterThumb(false) }
        bar.addView(filterRow, LinearLayout.LayoutParams(-1, -2))

        // 第三行：分类 chips（只在进入文件夹 / 相册 / 目录之后使用）
        chipsRow = LinearLayout(this)
        chipsRow.orientation = LinearLayout.HORIZONTAL
        chipsRow.setPadding(dpf(14f), 0, dpf(14f), dpf(8f))
        addChip(chipsRow, Tab.ALL, "全部")
        addChip(chipsRow, Tab.PHOTOS, "照片")
        addChip(chipsRow, Tab.VIDEOS, "视频")
        addChip(chipsRow, Tab.ALBUMS, "相册")
        bar.addView(chipsRow, LinearLayout.LayoutParams(-1, -2))

        // 选择模式行
        selectRow = LinearLayout(this)
        selectRow.orientation = LinearLayout.HORIZONTAL
        selectRow.gravity = Gravity.CENTER_VERTICAL
        selectRow.setPadding(dpf(18f), dpf(2f), dpf(12f), dpf(10f))
        val cancel = textView("取消", 14f, Palette.ACCENT, true)
        cancel.setPadding(dpf(4f), dpf(8f), dpf(12f), dpf(8f))
        cancel.setOnClickListener { if (albumSelectionMode) exitAlbumSelection() else exitSelection() }
        selectRow.addView(cancel)
        selectCount = textView("已选 0 项", 15f, Palette.TEXT, true)
        selectCount.setPadding(dpf(6f), 0, 0, 0)
        selectRow.addView(selectCount, LinearLayout.LayoutParams(0, -2, 1f))
        val selectAll = textView("全选", 14f, Palette.ACCENT, true)
        selectAll.setPadding(dpf(10f), dpf(8f), dpf(10f), dpf(8f))
        selectAll.setOnClickListener { selectAll() }
        selectRow.addView(selectAll)
        selectRow.visibility = View.GONE
        bar.addView(selectRow, LinearLayout.LayoutParams(-1, -2))

        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    // ---------------------------------------------------------------- 头部两级导航

    /** 顶层（没进文件夹 / 相册 / 目录，也不是私密）才用大字 tab 这一套 */
    private fun isTopHeader(): Boolean =
        albumKey == null && folderId == 0L && dirPath.isEmpty() && !isVaultFolder(folderId)

    private fun bigTabText(label: String, click: () -> Unit): TextView {
        val tv = textView(label, 23f, Palette.TEXT_DIM, false)
        tv.gravity = Gravity.CENTER
        // 底部留出下划线的高度：下划线要压在文字正下方，不能顶到字脚
        tv.setPadding(0, 0, 0, dpf(9f))
        tv.setOnClickListener { click() }
        return tv
    }

    private fun filterChip(label: String, target: Tab): TextView {
        val tv = textView(label, 12.5f, Palette.TEXT_DIM, false)
        tv.gravity = Gravity.CENTER
        tv.isSingleLine = true
        tv.setPadding(dpf(18f), dpf(7f), dpf(18f), dpf(7f))
        tv.setOnClickListener { onFilterTab(target) }
        return tv
    }

    /**
     * 两种字重只建一次。
     *
     * `Typeface.create()` 每次都要解析字体族名、查系统字体表，比真正设一次字体贵得多。
     * 以前 render() 每次都调 4 次（两个大 tab + 照片/视频），切来切去就是几十次
     * 无意义的字体创建，还会连带触发 requestLayout。
     */
    private val tfMedium by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val tfRegular by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }

    private fun styleTab(tv: TextView, selected: Boolean) {
        val color = if (selected) Palette.TEXT else Palette.TEXT_DIM
        if (tv.currentTextColor != color) tv.setTextColor(color)
        val tf = if (selected) tfMedium else tfRegular
        if (tv.typeface !== tf) tv.typeface = tf
    }

    private fun onBigTab(target: Tab) {
        if (tab == target && albumKey == null && folderId == 0L && dirPath.isEmpty()) return
        tab = target
        albumKey = null
        if (folderId == 0L && sortIndex == 3) dirPath = ""
        render()
        recycler.scrollToPosition(0)
        showColHint(if (target == Tab.ALBUMS) "相册" else "全部")
    }

    /** 二级筛选是开关：再点一次当前项就退回「全部」 */
    private fun onFilterTab(target: Tab) {
        tab = if (tab == target) Tab.ALL else target
        albumKey = null
        if (folderId == 0L && sortIndex == 3) dirPath = ""
        render()
        recycler.scrollToPosition(0)
        showColHint(
            when (tab) {
                Tab.PHOTOS -> "照片"
                Tab.VIDEOS -> "视频"
                else -> "全部"
            }
        )
    }

    private var tabBandX = -1f
    private var filterBandTab: Tab? = null
    private var filterBandX = -1f

    /**
     * 头部三种形态的开关都在这里：
     * 顶层 = 大字 tab（+ 照片/视频筛选），里面 = 名称 + 四胶囊，选择模式 = 名称 + 选择条。
     * 合成一处之后不会再出现「某条路径忘了隐藏某一排」。
     */
    private fun syncHeader(animate: Boolean) {
        val top = isTopHeader() && hasPermission()
        val selecting = selectionMode || albumSelectionMode
        bigTabsRow.visibility = if (top && !selecting) View.VISIBLE else View.GONE
        titleView.visibility = if (top && !selecting) View.GONE else View.VISIBLE
        filterRow.visibility = if (top && !selecting && tab != Tab.ALBUMS) View.VISIBLE else View.GONE
        // 筛选条藏起来时顺手把滑块归零：否则从「相册」回到「全部」会看到
        // 上一次选中位置的滑块先亮一下再淡出
        if (filterRow.visibility != View.VISIBLE) {
            filterThumb.animate().cancel()
            filterThumb.alpha = 0f
            filterBandTab = null
            filterBandX = -1f
        }
        chipsRow.visibility =
            if (inVaultTreeNow() || (top && !selecting) || selecting) View.GONE else View.VISIBLE
        if (!top) return

        val albums = tab == Tab.ALBUMS
        styleTab(tabAllView, !albums)
        styleTab(tabAlbumsView, albums)
        styleTab(filterPhotos, tab == Tab.PHOTOS)
        styleTab(filterVideos, tab == Tab.VIDEOS)
        moveTabIndicator(animate)
        syncFilterThumb(animate)
    }

    /** 大字 tab 下面的短线：宽度跟选中的文字等齐，平移过去 */
    private fun moveTabIndicator(animate: Boolean) {
        if (!::tabIndicator.isInitialized) return
        val sel = if (tab == Tab.ALBUMS) tabAlbumsView else tabAllView
        if (sel.width <= 0) return
        val inset = dpf(3f)
        val x = (sel.left + inset).toFloat()
        val w = (sel.width - inset * 2).coerceAtLeast(dpf(12f))
        val lp = tabIndicator.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != w) {
            lp.width = w
            tabIndicator.layoutParams = lp
        }
        // 位置没变就什么都别做。这一条很关键：以前这里会无条件
        // 把 translationX 直接赋值，而 render() 里 syncHeader(true) 之后
        // 紧跟着还有一次布局回调再调一次 syncHeader(false)，
        // 动画刚起步就被钉到终点，看上去就是「根本没有过渡」。
        if (kotlin.math.abs(x - tabBandX) <= 0.5f) return
        val first = tabBandX < 0f
        tabBandX = x
        tabIndicator.animate().cancel()
        if (animate && !first) {
            // 由慢到快再到慢：加速-减速曲线，起点和终点都没有突兀的顿挫
            tabIndicator.animate().translationX(x).setDuration(340)
                .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator()).start()
        } else {
            tabIndicator.translationX = x
        }
    }

    /** 照片 / 视频 的胶囊滑块 */
    private fun syncFilterThumb(animate: Boolean) {
        if (!::filterThumb.isInitialized) return
        val line = filterTrack.getChildAt(1) as? View ?: return
        if (line.width <= 0) return
        val sel = when (tab) {
            Tab.PHOTOS -> filterPhotos
            Tab.VIDEOS -> filterVideos
            else -> null
        }
        if (sel == null || sel.width <= 0) {
            filterBandTab = null
            filterBandX = -1f
            if (filterThumb.alpha > 0f) {
                filterThumb.animate().cancel()
                filterThumb.animate().alpha(0f).setDuration(150).start()
            }
            return
        }
        val lp = filterThumb.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != sel.width || lp.height != line.height) {
            lp.width = sel.width
            lp.height = line.height
            filterThumb.layoutParams = lp
        }
        val x = sel.left.toFloat()
        filterBandTab = tab
        // 从「全部」切进来：滑块在被点的那一侧淡入，不要凭空出现
        if (filterThumb.alpha < 1f) {
            filterBandX = x
            filterThumb.animate().cancel()
            filterThumb.translationX = x
            filterThumb.scaleX = 0.88f
            filterThumb.scaleY = 0.88f
            filterThumb.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
            return
        }
        // 已经在目标位置：不要赋值，否则会把正在跑的平移动画一帧打断
        if (kotlin.math.abs(x - filterBandX) <= 0.5f) return
        filterBandX = x
        filterThumb.animate().cancel()
        if (animate) {
            filterThumb.animate().translationX(x).setDuration(320)
                .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator()).start()
        } else {
            filterThumb.translationX = x
        }
    }

    private fun addChip(parent: LinearLayout, target: Tab, label: String) {
        val tv = textView(label, 13.5f, Palette.TEXT_DIM, false)
        tv.gravity = Gravity.CENTER
        tv.setPadding(dpf(15f), dpf(8f), dpf(15f), dpf(8f))
        val lp = LinearLayout.LayoutParams(-2, -2)
        lp.rightMargin = dpf(8f)
        tv.layoutParams = lp
        tv.setOnClickListener {
            if (tab != target) {
                tab = target
                // 不退出当前相册 / 文件夹：这里只换筛选口径。
                // 以前会顺手把 albumKey 清掉，于是在相册里点「视频」就跳回了主界面。
                if (folderId == 0L && sortIndex == 3) dirPath = ""
            }
            render()
            recycler.scrollToPosition(0)
        }
        parent.addView(tv)
        chipViews[target] = tv
    }

    private fun contentArea() {
        val content = FrameLayout(this)
        contentArea = content
        // 时间轴的月份气泡要画在它自己那 26dp 竖带的左侧（超出自身边界），
        // 子 View 越界绘制必须由父容器放行，否则气泡又被裁成一条缝
        content.clipChildren = false
        content.clipToPadding = false
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        /*
         * 下拉刷新 + 「继续下拉进入私密文件夹」。
         *
         * 私密文件夹的入口原先是相册列表里的一行，进了任何文件夹都还杵在那儿，
         * 既容易误触也破坏「文件夹里只有文件夹里的东西」这条规则。
         * 现在改成手势：在列表顶部往下拉，出现完整的刷新图标后继续拉，
         * 松手就进密码页——入口还在，但不会出现在任何一屏的版面上。
         */
        pull = PullRefreshLayout(this)
        content.addView(pull, FrameLayout.LayoutParams(-1, -1))
        pull.onRefresh = {
            lifecycleScope.launch {
                val started = android.os.SystemClock.elapsedRealtime()
                // 主动刷新要「抹掉这一屏的旧结论」：列表缓存先作废，
                // 等数据层把新索引交上来时，它自己那次重画就会按最新数据重算
                listCache.clear()
                // 私密里刷新：媒体库看不到这些目录，先按目录把盘上的内容补齐，
                // 再走公共刷新，否则写再多次「刷新」也不会多出东西
                if (inVaultTreeNow()) runCatching { repo.syncVaultFromDisk() }
                runCatching { repo.refresh() }
                // 数据层在刷新结束时已经重画过一次（见 renderedVersion 的说明），
                // 这里只补「还没画到最新版本」的情况
                if (renderedVersion != repo.dataVersion) {
                    listCache.clear()
                    render()
                }
                // 一轮扫描常常一两百毫秒就结束，转圈一闪而过会让人以为没响应。
                // 不足一圈就补到 420ms，让「正在刷新 → 收起」这段动作看得见
                val left = 420L - (android.os.SystemClock.elapsedRealtime() - started)
                if (left > 0) kotlinx.coroutines.delay(left)
                pull.finishRefresh()
            }
        }
        pull.onSecret = { openVaultFlow() }
        recycler = RecyclerView(this)
        recycler.setBackgroundColor(Palette.BG)
        recycler.setPadding(dpf(5f), dpf(2f), dpf(5f), dpf(100f))
        recycler.clipToPadding = false
        recycler.overScrollMode = View.OVER_SCROLL_NEVER
        recycler.itemAnimator = null
        recycler.setHasFixedSize(true)
        // 切板块时整屏内容都换了，默认只有 2 个的复用缓存根本不够用，
        // 结果每次都要重新 new 一批 ViewHolder（连同里面的 ImageView）。
        // 放大到 10 之后，来回滑动基本只做重新绑定，不再重新创建；
        // 再往大调就要占上百 MB 位图，低内存时反而拖死整机，不值。
        recycler.setItemViewCacheSize(10)
        pull.addView(recycler, FrameLayout.LayoutParams(-1, -1))
        recycler.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
            if (r - l != or_ - ol || b - t != ob - ot) updateCellSize()
        }
        recycler.post { updateCellSize() }

        /*
         * 时间轴导航：右侧一列月份刻度，按住上下拖直接跳到那个月。
         * 只在「按时间排序」时出现——按大小/名称/目录结构排的时候，
         * 月份本身就不连续了，摆一条刻度只会误导。
         */
        // 右侧给时间轴留出一条专属竖带：轨道不再压在最后一列缩略图上
        timelineBar = TimelineBar(this)
        content.addView(timelineBar, FrameLayout.LayoutParams(-2, -1, Gravity.END))
        timelineBar.onSeek = { pos ->
            (recycler.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(pos, 0)
        }
        stickyDate = StickyDateDecoration(this).apply {
            headerAt = { pos -> mediaAdapter.headerIndexAt(pos) }
            titleAt = { headerPos -> mediaAdapter.headerTitleAt(headerPos) }
        }
        recycler.addItemDecoration(stickyDate)
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                updateTopFab()
                if (!::timelineBar.isInitialized || timelineBar.visibility != View.VISIBLE) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                val p = lm.findFirstVisibleItemPosition()
                if (p != RecyclerView.NO_POSITION) timelineBar.setActivePosition(p)
            }
        })

        /*
         * 回顶部：往下翻过一屏之后，右下角浮出一枚圆形按钮。
         *
         * 只在「全部 / 照片 / 视频 / 相册」这四类列表里出现（文件夹内部、私密、
         * 目录浏览这些地方内容本来就短，用不上）；选择模式下让位给底部操作栏。
         */
        topFab = FrameLayout(this)
        topFab.background = rippleBg(Palette.ACCENT, dpf(23f), 0x40FFFFFF)
        topFab.softElevation(8f)
        topFab.contentDescription = "回到顶部"
        topFab.addView(
            iconView(R.drawable.ic_arrow_up, 22f, Color.WHITE),
            FrameLayout.LayoutParams(dpf(22f), dpf(22f), Gravity.CENTER)
        )
        topFab.setOnClickListener {
            runCatching { recycler.smoothScrollToPosition(0) }
            updateTopFab()
        }
        topFab.visibility = View.GONE
        val fabLp = FrameLayout.LayoutParams(dpf(46f), dpf(46f), Gravity.BOTTOM or Gravity.END)
        fabLp.setMargins(0, 0, dpf(14f), dpf(96f))
        content.addView(topFab, fabLp)

        // 空状态
        emptyView = LinearLayout(this)
        emptyView.orientation = LinearLayout.VERTICAL
        emptyView.gravity = Gravity.CENTER
        emptyView.setPadding(dpf(36f), 0, dpf(36f), dpf(60f))
        val emptyIcon = ImageView(this)
        emptyIcon.setImageResource(R.drawable.ic_image)
        emptyIcon.setColorFilter(Palette.TEXT_FAINT)
        emptyView.addView(emptyIcon, LinearLayout.LayoutParams(dpf(52f), dpf(52f)))
        emptyTitle = textView("", 17f, Palette.TEXT, true)
        emptyTitle.gravity = Gravity.CENTER
        val etLp = LinearLayout.LayoutParams(-1, -2)
        etLp.topMargin = dpf(16f)
        emptyView.addView(emptyTitle, etLp)
        emptyDesc = textView("", 13f, Palette.TEXT_FAINT)
        emptyDesc.gravity = Gravity.CENTER
        val edLp = LinearLayout.LayoutParams(-1, -2)
        edLp.topMargin = dpf(8f)
        emptyView.addView(emptyDesc, edLp)
        emptyAction = pillButton("授予权限", Palette.ACCENT, Color.WHITE, 14.5f, 26f, 12f)
        val ea = LinearLayout.LayoutParams(-2, -2)
        ea.topMargin = dpf(22f)
        ea.gravity = Gravity.CENTER_HORIZONTAL
        emptyView.addView(emptyAction, ea)
        emptyView.visibility = View.GONE
        content.addView(emptyView, FrameLayout.LayoutParams(-1, -1))
        // 空状态在 pull 外面，下拉时也要跟着一起走，否则会停在那儿和私密面板重叠
        pull.follow(emptyView)

        // 加载中
        loadingView = LinearLayout(this)
        loadingView.orientation = LinearLayout.VERTICAL
        loadingView.gravity = Gravity.CENTER
        loadingView.setBackgroundColor(Palette.BG)
        val bar = View(this)
        bar.background = roundedDrawable(Palette.STROKE, dpf(99f))
        loadingView.addView(bar, LinearLayout.LayoutParams(dpf(120f), dpf(3f)))
        val loadingText = textView("正在读取相册…", 13f, Palette.TEXT_DIM, false)
        val ltLp = LinearLayout.LayoutParams(-2, -2)
        ltLp.topMargin = dpf(16f)
        loadingView.addView(loadingText, ltLp)
        content.addView(loadingView, FrameLayout.LayoutParams(-1, -1))

        // 列数提示
        colHint = textView("3 列", 12f, Color.WHITE, true)
        colHint.gravity = Gravity.CENTER
        colHint.setPadding(dpf(14f), dpf(7f), dpf(14f), dpf(7f))
        colHint.background = roundedDrawable(0xCC1C1C23.toInt(), dpf(99f))
        colHint.alpha = 0f
        val chLp = FrameLayout.LayoutParams(-2, -2)
        chLp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        chLp.topMargin = dpf(14f)
        content.addView(colHint, chLp)

        // 选择模式底部操作栏
        bottomBar = LinearLayout(this)
        bottomBar.orientation = LinearLayout.HORIZONTAL
        bottomBar.gravity = Gravity.CENTER_VERTICAL
        bottomBar.setPadding(dpf(10f), dpf(9f), dpf(10f), dpf(9f))
        bottomBar.background = roundedDrawable(Palette.CARD_BAR, dpf(20f), dpf(1f), Palette.STROKE)
        bottomBar.softElevation(10f)
        bottomBar.visibility = View.GONE

        val addAlbum = pillButton("添加到相册", Palette.SURFACE_HI, Palette.TEXT, 13.5f, 10f, 10f, 10f)
        val albumLp = LinearLayout.LayoutParams(0, -2, 1f)
        albumLp.rightMargin = dpf(8f)
        bottomBar.addView(addAlbum, albumLp)
        addAlbum.setOnClickListener { pickAlbumForSelection() }

        val share = pillButton("分享", Palette.SURFACE_HI, Palette.TEXT, 13.5f, 10f, 10f)
        val shareLp = LinearLayout.LayoutParams(0, -2, 1f)
        shareLp.rightMargin = dpf(8f)
        bottomBar.addView(share, shareLp)
        share.setOnClickListener {
            MediaShare.share(this, repo.itemsByIds(selection.toList()))
        }

        val delete = pillButton("删除", 0x33FF5A5F, Palette.DANGER, 13.5f, 10f, 10f)
        bottomBar.addView(delete, LinearLayout.LayoutParams(0, -2, 1f))
        delete.setOnClickListener { confirmDeleteSelection() }

        // 只有私密文件夹里才出现：把内容从私密移除
        // 四个按钮同排时「从私密移除」会多挤出一个字换行，短标签用「移出私密」
        vaultOutBtn = pillButton("移出私密", 0x337C5CFF, 0xFFB9A9FF.toInt(), 13.5f, 10f, 10f, 10f)
        vaultOutBtn.contentDescription = "从私密文件夹移除"
        val voLp = LinearLayout.LayoutParams(0, -2, 1f)
        voLp.leftMargin = dpf(8f)
        bottomBar.addView(vaultOutBtn, voLp)
        vaultOutBtn.visibility = View.GONE
        vaultOutBtn.setOnClickListener { confirmRemoveFromVault() }

        val bbLp = FrameLayout.LayoutParams(-1, -2)
        bbLp.gravity = Gravity.BOTTOM
        bbLp.setMargins(dpf(14f), 0, dpf(14f), dpf(14f))
        content.addView(bottomBar, bbLp)

        // 相册多选底部栏：批量添加到文件夹 / 从文件夹移除
        albumBar = LinearLayout(this)
        albumBar.orientation = LinearLayout.HORIZONTAL
        albumBar.gravity = Gravity.CENTER_VERTICAL
        albumBar.setPadding(dpf(10f), dpf(9f), dpf(10f), dpf(9f))
        albumBar.background = roundedDrawable(Palette.CARD_BAR, dpf(20f), dpf(1f), Palette.STROKE)
        albumBar.softElevation(10f)
        albumBar.visibility = View.GONE

        // 这一行有四个文字按钮 + 一个删除图标，长标签（「添加到文件夹」「从文件夹移除」）
        // 在 6.1 英寸机器上正好差一两个字换行，整条底栏高度翻倍。
        // 现在改用短标签 + 单行自适应，完整含义放在 contentDescription 里。
        albumBarAdd = pillButton("添加", Palette.ACCENT, Color.WHITE, 12.5f, 10f, 9f)
        albumBarAdd.contentDescription = "添加到文件夹"
        val abLp = LinearLayout.LayoutParams(0, -2, 1f)
        abLp.rightMargin = dpf(6f)
        albumBar.addView(albumBarAdd, abLp)
        albumBarAdd.setOnClickListener { pickFolderForAlbumSelection() }

        // 按真实路径整合：选中的几个相册如果同属一个目录，就用那个目录的名字建文件夹
        albumBarMerge = pillButton("整合", Palette.SURFACE_HI, Palette.TEXT, 12.5f, 8f, 9f)
        val amLp = LinearLayout.LayoutParams(0, -2, 1f)
        amLp.rightMargin = dpf(6f)
        albumBar.addView(albumBarMerge, amLp)
        albumBarMerge.setOnClickListener { mergeSelectionToFolder() }

        albumBarVault = pillButton("移到私密", Palette.SURFACE_HI, Palette.TEXT, 12.5f, 8f, 9f)
        val avLp = LinearLayout.LayoutParams(0, -2, 1f)
        avLp.rightMargin = dpf(6f)
        albumBar.addView(albumBarVault, avLp)
        albumBarVault.setOnClickListener { confirmMoveSelectionToVault() }

        albumBarRemove = pillButton("移除", Palette.SURFACE_HI, Palette.TEXT, 12.5f, 8f, 9f)
        albumBarRemove.contentDescription = "从文件夹移除"
        albumBar.addView(albumBarRemove, LinearLayout.LayoutParams(0, -2, 1f))
        albumBarRemove.setOnClickListener { confirmMoveSelectionOut() }

        // 删除只用一个图标：四个文字按钮已经把这一行占满了，
        // 再塞「删除相册」四个字，每个按钮都会被压成两个字宽
        albumBarDelete = FrameLayout(this)
        albumBarDelete.background = rippleBg(Color.TRANSPARENT, dpf(99f), 0x33FFFFFF)
        albumBarDelete.contentDescription = "删除选中的相册"
        albumBarDelete.addView(
            iconView(R.drawable.ic_delete, 18f, 0xFFFF6B6B.toInt()),
            FrameLayout.LayoutParams(dpf(18f), dpf(18f), Gravity.CENTER)
        )
        albumBar.addView(albumBarDelete, LinearLayout.LayoutParams(dpf(40f), dpf(40f)).also {
            it.leftMargin = dpf(6f)
        })
        albumBarDelete.setOnClickListener { confirmDeleteAlbumSelection() }

        val abBarLp = FrameLayout.LayoutParams(-1, -2)
        abBarLp.gravity = Gravity.BOTTOM
        abBarLp.setMargins(dpf(14f), 0, dpf(14f), dpf(14f))
        content.addView(albumBar, abBarLp)
    }

    private fun makeGrid(span: Int): MediaGridLM {
        val lm = MediaGridLM(this, span)
        lm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                // 整行与否**只问 mediaAdapter 自己**。
                // 以前这里先看 `recycler.adapter === mediaAdapter`，再拿外部的 spanCount
                // 算跨度，遇到「相册页 → 全部页」两边列数都是 3 的情况，LayoutManager
                // 会被原样复用，而 lookup 仍是相册页那一个，它用相册列表的 position
                // 去判断照片列表，前几格被当成分组标题撑满整行 ——
                // 界面上就是「前几行只有左边一格有图，第二三列空着」。
                val full = lm.spanCount.coerceAtLeast(1)
                return if (mediaAdapter.isFullRow(position)) full else 1
            }
        }
        return lm
    }

    /**
     * 照片网格专用 LayoutManager。
     * 单独一个类型，是为了能在切页时判断「挂的是不是这一套网格」：
     * 光比 spanCount 不够，相册页同样是 3 列，会被误判成可复用。
     */
    private class MediaGridLM(context: android.content.Context, span: Int) :
        GridLayoutManager(context, span)

    private fun updateCellSize() {
        val w = recycler.width - recycler.paddingLeft - recycler.paddingRight
        if (w <= 0) return
        val cell = w / spanCount
        if (mediaAdapter.cellSize != cell) {
            mediaAdapter.cellSize = cell
            if (recycler.adapter === mediaAdapter) mediaAdapter.notifyDataSetChanged()
        }
        // 私密里（含子文件夹）的相册页统一按 3 列摆，格子宽度必须跟着同一个数字算，
        // 否则按 2 列算出来的封面尺寸会大一圈，缩略图发虚、边缘像被裁掉
        val albumSpans =
            if (tab == Tab.ALBUMS && albumKey == null) albumSpansNow() else albumSpanCount
        val albumCell = (w / albumSpans) - dpf(3f)
        if (albumAdapter.cellWidth != albumCell) {
            albumAdapter.cellWidth = albumCell
            if (recycler.adapter === albumAdapter) albumAdapter.notifyDataSetChanged()
        }
        ThumbLoader.prefetch(currentVisibleItems(), cell, 8)
    }

    private fun setupGestures() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                zoomStartSpan =
                    if (tab == Tab.ALBUMS && albumKey == null) albumSpansNow() else spanCount
                zoomAccum = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomAccum *= detector.scaleFactor
                val target = (zoomStartSpan / zoomAccum).roundToInt().coerceIn(2, 6)
                val onAlbums = tab == Tab.ALBUMS && albumKey == null
                val onVault = onAlbums && inVaultTreeNow()
                val onDirs = isDirBrowser()
                val current = if (onAlbums) albumSpansNow() else spanCount
                if (target != current) {
                    val oldCell = when {
                        onAlbums -> albumAdapter.cellWidth
                        onDirs -> dirAdapter.dirCellWidth
                        else -> mediaAdapter.cellSize
                    }
                    when {
                        onVault -> vaultAlbumSpan = target
                        onAlbums -> albumSpanCount = target
                        else -> {
                            spanCount = target
                            spanTouched = true
                        }
                    }
                    (recycler.layoutManager as? GridLayoutManager)?.spanCount = target
                    if (onDirs) updateDirCellSize() else updateCellSize()
                    animateGridResize(oldCell)
                }
                showColHint("$target 列")
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                /*
                 * 捏合的结果写回设置：刷新、切深浅色重建、下次启动都按这个数字来。
                 * 以前只在内存里改，任何一次重新读设置（返回设置页、重建界面）
                 * 都会把它顶回默认值，看起来就是「一刷新列数就复位」。
                 */
                Settings.setGridSpan(this@MainActivity, spanCount)
                Settings.setAlbumSpan(this@MainActivity, albumSpanCount)
                Settings.setVaultSpan(this@MainActivity, vaultAlbumSpan)
            }
        })
        recycler.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {}

            override fun onChildViewDetachedFromWindow(view: View) {
                view.animate().cancel()
                view.scaleX = 1f
                view.scaleY = 1f
                view.alpha = 1f
            }
        })
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    ThumbLoader.prefetch(currentVisibleItems(), mediaAdapter.cellSize, 10)
                }
            }
        })
    }

    /**
     * 列数变化后给当前可见格子做一次缩放过渡：
     * 先把格子按「旧尺寸 / 新尺寸」的比例摆好，再动画回到 1.0，
     * 视觉上就是格子平滑地长大/缩小，而不是瞬间跳变。
     */
    private fun animateGridResize(oldCell: Int) {
        val onAlbums = tab == Tab.ALBUMS && albumKey == null
        val newCell = when {
            onAlbums -> albumAdapter.cellWidth
            isDirBrowser() -> dirAdapter.dirCellWidth
            else -> mediaAdapter.cellSize
        }
        if (oldCell <= 0 || newCell <= 0 || oldCell == newCell) return
        val ratio = (oldCell.toFloat() / newCell).coerceIn(0.5f, 2f)
        recycler.post {
            for (i in 0 until recycler.childCount) {
                val child = recycler.getChildAt(i) ?: continue
                child.animate().cancel()
                child.scaleX = ratio
                child.scaleY = ratio
                child.alpha = 0.4f
                child.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(200)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(1.4f))
                    .start()
            }
        }
    }

    // -------- 主界面左右横滑切换四个板块（跟手拖动，松手后才翻页） --------

    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeDownTime = 0L
    private var swipeAbort = false
    private var tabDragging = false
    private var swipeResolved = false
    private val swipeSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    /**
     * 返回 true 表示手势已被横滑接管。
     * 以前只在 ACTION_UP 里判断位移，所以必须「滑完松手」界面才动；
     * 现在拖动过程中就把网格按手指位移平移，松手再决定翻页还是弹回。
     */
    private fun trackTabSwipe(ev: MotionEvent): Boolean {
        // 私密文件夹里只有「相册」一栏，左右滑没有可切换的目标，直接不接手势，
        // 免得手一滑就翻出私密文件夹去了别的板块
        if (isVaultFolder(folderId)) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) swipeAbort = true
            return false
        }
        if (selectionMode || albumSelectionMode || dragAlbum != null) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) swipeAbort = true
            return false
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeDownX = ev.x
                swipeDownY = ev.y
                swipeDownTime = System.currentTimeMillis()
                swipeAbort = false
                tabDragging = false
                swipeResolved = false
                recycler.animate().cancel()
            }

            MotionEvent.ACTION_POINTER_DOWN -> swipeAbort = true

            MotionEvent.ACTION_MOVE -> {
                if (swipeAbort) return false
                val dx = ev.x - swipeDownX
                val dy = ev.y - swipeDownY
                if (!swipeResolved) {
                    if (abs(dx) > swipeSlop && abs(dx) > abs(dy) * 1.25f) {
                        swipeResolved = true
                        tabDragging = true
                        cancelGridTouch(ev)
                    } else if (abs(dy) > swipeSlop) {
                        // 判定成上下滚动，这一轮不再考虑横滑
                        swipeAbort = true
                        return false
                    }
                }
                if (tabDragging) {
                    // 只位移，不动 alpha：半透明的 RecyclerView 要单独合成一层，
                    // 拖动的每一帧都在为这一层付钱，手感会发涩
                    recycler.translationX = resistance(dx)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (tabDragging) {
                    tabDragging = false
                    settleTabDrag(ev.x - swipeDownX, System.currentTimeMillis() - swipeDownTime)
                    return ev.actionMasked == MotionEvent.ACTION_UP
                }
            }
        }
        return false
    }

    /** 到头了还想继续滑：加阻尼，告诉用户没有下一页了 */
    private fun resistance(dx: Float): Float {
        val order = listOf(Tab.ALL, Tab.PHOTOS, Tab.VIDEOS, Tab.ALBUMS)
        val index = order.indexOf(tab)
        val canNext = index < order.size - 1
        val canPrev = index > 0
        return when {
            dx < 0 && !canNext -> dx * 0.28f
            dx > 0 && !canPrev -> dx * 0.28f
            else -> dx
        }
    }

    /** 横滑接管时给网格补一个 CANCEL，免得它以为还按着 */
    private fun cancelGridTouch(ev: MotionEvent) {
        val cancel = MotionEvent.obtain(ev)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    private fun settleTabDrag(dx: Float, duration: Long) {
        val w = recycler.width.coerceAtLeast(1).toFloat()
        val fast = duration in 1..260 && abs(dx) > w * 0.08f
        val far = abs(dx) > w * 0.22f
        if ((fast || far) && abs(dx) > swipeSlop * 2) {
            switchTabBy(if (dx < 0) 1 else -1, dx)
        } else {
            recycler.animate().translationX(0f).alpha(1f)
                .setDuration(170)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
    }

    private fun switchTabBy(delta: Int, fromOffset: Float = 0f) {
        val order = listOf(Tab.ALL, Tab.PHOTOS, Tab.VIDEOS, Tab.ALBUMS)
        val index = order.indexOf(tab) + delta
        if (index !in order.indices) {
            settleTabDrag(0f, 999L)
            return
        }
        tab = order[index]
        albumKey = null
        // 在文件夹里横滑不跳出文件夹：folderId 保持不动，
        // 全部/照片/视频只在文件夹范围内筛（见 currentList），相册就是这一层的相册
        if (folderId == 0L && sortIndex == 3) dirPath = ""
        /*
         * 顺序：先确认起手位置 → 换内容 → 从起手位置滑回 0。
         *
         * 关键改动是**不要把手势的位置改掉**。
         *
         * 以前这里无条件写 `translationX = ±22%屏宽`：手指已经拖到 -400px 了，
         * 松手瞬间被拉回 -237px，眼睛看到的是网格「倒抽」一下，再往回滑——
         * 主观上就是「松手卡了一下」。现在直接沿用网格当时停在的地方，
         * 从那儿继续滑，位移是连续的，只有内容在底下换掉了。
         *
         * 也不做 alpha 动画：整块 RecyclerView 半透明会单独合成一层
         * （offscreen layer），几十个格子一起上屏时很贵，本身就是卡顿来源。
         */
        val w = recycler.width.coerceAtLeast(1).toFloat()
        val offset = w * 0.22f
        recycler.animate().cancel()
        // 手势进来的（fromOffset != 0）：从手指停下的地方继续；
        // 其它入口（按钮/快捷键）没有手指位置，就按方向给一个起手位移。
        val start = if (fromOffset != 0f) recycler.translationX
        else if (delta > 0) offset else -offset
        recycler.alpha = 1f
        render()
        recycler.scrollToPosition(0)
        recycler.translationX = start
        // 手指留下的是负值（往左拖），滑回 0 就是「新一页从左边归位」。
        // 位移大时给一点额外时间，避免一瞬间冲回去像闪了一下。
        val duration = (150L + (abs(start) / w * 160L).toLong()).coerceIn(150L, 240L)
        recycler.animate()
            .translationX(0f)
            .setDuration(duration)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .start()
        showColHint(
            when (tab) {
                Tab.ALL -> "全部"
                Tab.PHOTOS -> "照片"
                Tab.VIDEOS -> "视频"
                Tab.ALBUMS -> "相册"
            }
        )
    }

    private fun showColHint(text: String) {
        colHint.text = text
        colHint.animate().cancel()
        colHint.animate().alpha(1f).setDuration(120).start()
        colHint.removeCallbacks(hideHint)
        colHint.postDelayed(hideHint, 700)
    }

    private val hideHint = Runnable { colHint.animate().alpha(0f).setDuration(220).start() }

    // ---------------------------------------------------------------- 数据

    private fun loadInitial() {
        lifecycleScope.launch {
            val hasCache = repo.loadFromCache()
            // 缓存读完才能判断「上次那个文件夹」还在不在
            if (pendingFolderId != 0L || pendingAlbumKey.isNotBlank()) restorePendingLocation()
            if (!hasPermission()) {
                bootReady = true
                render()
                return@launch
            }
            /*
             * 有缓存就先画一屏。
             *
             * 以前这里要等整轮媒体库扫描结束才第一次 render()，这几秒里界面是空的，
             * 用户第一眼看到的就是「0 张照片 / 0 个视频」。缓存本来就是上次的完整索引，
             * 先拿它铺满，扫描结束后再刷新一次，才是真正的秒开。
             */
            if (hasCache) {
                bootReady = true
                loadingView.visibility = View.GONE
                recycler.visibility = View.VISIBLE
                render()
            } else {
                loadingView.visibility = View.VISIBLE
                recycler.visibility = View.INVISIBLE
            }
            /*
             * 第二次启动开始，这里不再无条件全表重扫。
             *
             * 缓存里带着「上次扫描结束时媒体库的指纹」，先让首帧落地，再拿当前媒体库
             * 比一次（只查两列，几十毫秒）。对得上说明手机里的照片没变过，一行都不用扫；
             * 对不上才走全量。以前每开一次应用都要把一万多条重读一遍、再把几 MB 的
             * 索引重写一遍，慢的正是这一段。
             */
            val count = when {
                hasCache && !Settings.autoRefresh(this@MainActivity) -> repo.items.size
                hasCache -> {
                    delay(180)
                    repo.refreshIfLibraryChanged()
                    repo.items.size
                }
                else -> repo.refresh()
            }
            bootReady = true
            loadingView.visibility = View.GONE
            recycler.visibility = View.VISIBLE
            render()
            if (count == 0) showEmptyState()
        }
    }

    /**
     * 当前要显示的列表。
     *
     * 每次左右滑切板块都会重新 filter + sort 一遍整个媒体库（几千条是常事），
     * 而这一步是在主线程上跑的——滑动动画正要开始的那一帧被它卡住，
     * 看起来就是「切换时中间顿一下」。
     * 这里按「位置」缓存，滑回来时直接复用；数据一变就整体清空（见 [repoListener]）。
     */
    private val listCache = HashMap<String, List<MediaItem>>()

    private fun currentList(): List<MediaItem> {
        val key = listKey()
        listCache[key]?.let { return it }
        // 文件夹内部：媒体的范围就是「这个文件夹里的东西」，切 tab 只在这个范围里筛，
        // 不去动全局列表（以前会一路 query 全局，等于把用户从文件夹里踢出去）
        val out = if (folderId != 0L && albumKey == null) {
            repo.arrange(repo.folderMedia(folderId), tab.ordinal, sortIndex)
        } else {
            repo.query(albumKey, tab.ordinal, sortIndex)
        }
        if (listCache.size > 16) listCache.clear()
        listCache[key] = out
        return out
    }

    // ---------------------------------------------------------------- 滚动位置

    /**
     * 每个「位置」（板块 / 文件夹 / 相册 / 目录）单独记一份滚动位置。
     * 之前从相册返回首页会跳回顶部，就是因为网格复用了同一份 RecyclerView，
     * 数据一换下标就失效了。
     */
    private val scrollMemo = HashMap<String, Pair<Int, Int>>()
    private var lastListKey: String? = null
    private var restorePending = false

    private fun listKey(): String =
        "${tab.ordinal}|$folderId|${albumKey ?: ""}|${if (sortIndex == 3) dirPath else ""}|$sortIndex"

    private fun trackListSwitch() {
        val key = listKey()
        val previous = lastListKey
        if (previous != null && previous != key) {
            saveScroll(previous)
            restorePending = true
        }
        lastListKey = key
    }

    private fun saveScroll(key: String) {
        if (!::recycler.isInitialized) return
        val lm = recycler.layoutManager as? GridLayoutManager ?: return
        val pos = lm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return
        val view = lm.findViewByPosition(pos) ?: return
        scrollMemo[key] = pos to view.top
    }

    private fun applyScrollRestore() {
        if (!restorePending) return
        restorePending = false
        val target = scrollMemo[listKey()]
        recycler.post {
            val lm = recycler.layoutManager as? GridLayoutManager ?: return@post
            if (target == null) lm.scrollToPosition(0)
            else lm.scrollToPositionWithOffset(target.first, target.second)
        }
    }

    // ---------------------------------------------------------------- 按文件夹结构浏览

    /** 相册/文件夹按名称排序用的比较器（中文按拼音、数字按数值） */
    private val byAlbumName = Comparator<AlbumRef> { a, b -> NameOrder.compare(a.name, b.name) }
    private val byFolderName = Comparator<FolderRef> { a, b -> NameOrder.compare(a.name, b.name) }

    private fun isDirBrowser(): Boolean =
        sortIndex == 3 && albumKey == null && tab != Tab.ALBUMS

    private fun makeDirGrid(): GridLayoutManager {
        // 逐层浏览也走「列数」这一套：所有格子各占 1 格，
        // 文件夹和照片视频大小完全一致，双指缩放也能正常用。
        // （以前文件夹占 3/6、照片占 2/6，同一屏里就一大一小，跨度也算容易算崩）
        return DirGridLM(this, spanCount.coerceIn(2, 6))
    }

    /**
     * 逐层浏览专用网格。单独一个类型是为了能判断当前 RecyclerView 挂的是哪种网格：
     * 它的列数和普通网格一样，但**没有跨列标题**，切回普通列表时必须换掉，
     * 否则日期标题会被挤进一个格子里。
     */
    private class DirGridLM(context: android.content.Context, span: Int) :
        GridLayoutManager(context, span)

    private fun updateDirCellSize(allowRetry: Boolean = true) {
        val w = recycler.width - recycler.paddingLeft - recycler.paddingRight
        if (w <= 0) {
            if (allowRetry) recycler.post { updateDirCellSize(false) }
            return
        }
        // 所有格子各占一列，所以文件夹和照片视频是同一个边长
        val cell = w / spanCount.coerceAtLeast(1)
        if (dirAdapter.dirCellWidth != cell || dirAdapter.mediaCellSize != cell) {
            dirAdapter.dirCellWidth = cell
            dirAdapter.mediaCellSize = cell
            dirAdapter.notifyDataSetChanged()
        }
    }

    private fun renderDirBrowser(list: List<MediaItem>) {
        albumBar.visibility = View.GONE
        vaultOutBtn.visibility = View.GONE
        // 分组用「小写路径」当 key：手机存储不区分大小写，但 MediaStore 会原样保存
        // 写入时的写法，同一个 Download 目录可能一半是 Download、一半是 download，
        // 不合并的话首页就会出现两个看起来一模一样的文件夹。
        val groups = LinkedHashMap<String, MutableList<MediaItem>>()
        val votes = HashMap<String, HashMap<String, Int>>()
        for (m in list) {
            val raw = repo.dirOf(m)
            val key = repo.dirKey(raw)
            groups.getOrPut(key) { mutableListOf() }.add(m)
            val v = votes.getOrPut(key) { HashMap() }
            v[raw] = (v[raw] ?: 0) + 1
        }
        // 显示名取「文件数最多的那个写法」，多数情况下就是正确的大小写
        val display: (String) -> String = { key ->
            votes[key]?.entries?.maxByOrNull { it.value }?.key ?: key
        }
        val parentKey = repo.dirKey(dirPath)
        val dirs = dirChildren(groups, parentKey, display, byName = sortIndex == 4)
        val medias = (groups[parentKey] ?: emptyList()).let { list ->
            if (sortIndex == 4) list.sortedWith(compareBy(NameOrder.byName) { it.name })
            else list.sortedByDescending { it.sortTime }
        }

        val lm = recycler.layoutManager
        if (recycler.adapter !== dirAdapter || lm !is DirGridLM || lm.spanCount != spanCount) {
            recycler.layoutManager = makeDirGrid()
        }
        // 先量好格子尺寸再提交数据：否则第一帧会用上一次的旧尺寸绑定，格子看起来忽大忽小
        updateDirCellSize()
        if (recycler.adapter !== dirAdapter) recycler.adapter = dirAdapter
        dirAdapter.submit(dirs, medias)
        recycler.post { updateDirCellSize() }

        if (dirs.isEmpty() && medias.isEmpty()) showEmptyState() else emptyView.visibility = View.GONE
        recycler.visibility = View.VISIBLE
    }

    /** 取当前目录下的子文件夹（只算这一层，成员数含更深层） */
    private fun dirChildren(
        map: Map<String, List<MediaItem>>,
        parentKey: String,
        display: (String) -> String,
        byName: Boolean = false
    ): List<DirRef> {
        val deep = LinkedHashMap<String, Int>()
        val direct = LinkedHashMap<String, Int>()
        val covers = LinkedHashMap<String, MediaItem?>()
        for ((dir, items) in map) {
            if (dir == parentKey) continue
            val rest = when {
                parentKey.isEmpty() -> dir
                dir.startsWith("$parentKey/") -> dir.substring(parentKey.length + 1)
                else -> continue
            }
            if (rest.isEmpty()) continue
            val name = rest.substringBefore('/')
            val childKey = if (parentKey.isEmpty()) name else "$parentKey/$name"
            deep[childKey] = (deep[childKey] ?: 0) + items.size
            if (!covers.containsKey(childKey)) {
                covers[childKey] = items.firstOrNull { !it.isVideo } ?: items.firstOrNull()
            }
            if (!rest.contains('/')) direct[childKey] = items.size
        }
        return deep.keys.map { key ->
            val shown = display(key)
            DirRef(
                path = shown,
                name = shown.substringAfterLast('/'),
                countDeep = deep[key] ?: 0,
                countDirect = direct[key] ?: 0,
                cover = covers[key]
            )
        }.let { list ->
            // 「按名称」时以名字为准（中文按拼音、数字按数值），
            // 其它排序才按「这一层有多少张 → 含子目录多少张」排
            if (byName) list.sortedWith(compareBy(NameOrder.byName) { it.name })
            else list.sortedWith(compareBy({ it.countDirect == 0 }, { -it.countDeep }, { it.name }))
        }
    }

    /** 点顶部路径：直接跳回某一层，省得一层层按返回 */
    private fun showDirJumpSheet() {
        val options = ArrayList<String>()
        options.add("根目录")
        var acc = ""
        for (seg in dirPath.split('/')) {
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            options.add(acc)
        }
        Sheets.showOptions(this, "跳转到", options, options.size - 1) { index ->
            dirPath = if (index == 0) "" else options[index]
            render()
            recycler.scrollToPosition(0)
        }
    }

    private fun currentVisibleItems(): List<MediaItem> = currentList()

    /** 当前是否在私密文件夹里——包括移进私密之后它下面的那些子文件夹 */
    private fun inVaultTreeNow(): Boolean =
        folderId != 0L && (isVaultFolder(folderId) || repo.inVaultTree(folderId))

    /**
     * 相册页当前该用几列。
     * 私密文件夹里单独记一份（默认 3 列，捏合可改），公开页用「相册页每行」。
     * 以前私密页在这里写死 3，捏合刚拉开，一次刷新就被打回 3——所以单独存一份。
     */
    private fun albumSpansNow(): Int =
        if (inVaultTreeNow()) vaultAlbumSpan else albumSpanCount

    private var folderTipPosted = false

    /**
     * 第一次进相册页的根目录：讲一次「文件夹是怎么来的」。
     *
     * 文件夹有三种来源，但界面上只有几种长得差不多的卡片，不讲一遍
     * 很容易以为「整合」和「按路径保存」是自己凭空多出来的东西。
     */
    private fun maybeShowFolderTip() {
        if (folderTipPosted) return
        if (!Tips.shouldShow(this, Tips.FOLDER)) return
        folderTipPosted = true
        contentArea.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            Tips.mark(this, Tips.FOLDER)
            Sheets.showMessage(
                this, R.drawable.ic_folder, "文件夹用来做什么",
                "文件夹把几个相册归到一起。它只是 Luma 里的归类入口，" +
                    "手机里的目录和文件不会被移动或改名。\n\n" +
                    "来源有三种：在相册页新建；把搜索到的目录存下来；" +
                    "把同一目录下的几个相册整合成一个。\n\n" +
                    "解散文件夹只是拿掉归类，里面的照片一张都不会少。",
                "知道了"
            )
        }, 620)
    }

    /**
     * 已经画到屏幕上的数据版本。
     *
     * 下拉刷新时数据层自己会通知一次重画，回调里再无条件画一次就是同一帧画两遍：
     * 几千条的筛选、排序、分组都在主线程上，连做两次足够让转圈动画卡一下。
     * 用版本号对一下，只在「确实还没画到最新」时补一次。
     */
    private var renderedVersion = -1L

    private fun render() {
        renderNow()
        renderedVersion = repo.dataVersion
    }

    private fun renderNow() {
        /*
         * 首屏还没读到任何数据时不要画「0 项 / 0 张照片」。
         *
         * 以前进应用的第一帧是空列表：标题下面写着 0，网格一片空白，几秒后
         * 扫描完才突然铺满。现在这段等待交给加载态，读到缓存或扫完再画。
         */
        if (!bootReady && repo.items.isEmpty() && hasPermission() && !inVaultTreeNow()) {
            loadingView.visibility = View.VISIBLE
            emptyView.visibility = View.GONE
            recycler.visibility = View.INVISIBLE
            return
        }
        // 私密文件夹里只有「相册」这一栏：全部/照片/视频都只统计非私密内容，
        // 在这里切过去只会看到跟当前无关的东西，所以强制回到相册。
        // 注意别动 albumKey——那是在私密里打开某个相册的状态，清了会被踢回列表。
        if (inVaultTreeNow() && albumKey == null && tab != Tab.ALBUMS) {
            tab = Tab.ALBUMS
        }
        // 相册内部没有「相册」这一档：万一从别的入口带着 ALBUMS 进来，
        // 统一落到「全部」，胶囊才会有一个明确的选中项
        if (albumKey != null && tab == Tab.ALBUMS) tab = Tab.ALL
        // 进出相册 / 切换板块时，先记住上一屏的滚动位置
        trackListSwitch()
        // 版面换过之后滚动偏移会变，等这一帧布局结束再判断要不要露出回顶部按钮
        recycler.post { updateTopFab() }
        colHint.text = "${if (tab == Tab.ALBUMS && albumKey == null) albumSpansNow() else spanCount} 列"
        val canRead = hasPermission()
        val isAlbums = tab == Tab.ALBUMS && albumKey == null
        val inVault = inVaultTreeNow()
        // 「按文件夹结构」= 一层一层下钻的目录浏览，不是同一页里分组
        val dirMode = isDirBrowser()
        val dirList = if (dirMode) currentList() else emptyList()

        backBtn.visibility =
            if (albumKey != null || folderId != 0L || (dirMode && dirPath.isNotEmpty())) View.VISIBLE
            else View.GONE
        actionRow.visibility = if (selectionMode || albumSelectionMode) View.GONE else View.VISIBLE
        vaultLockBtn.visibility = if (inVault) View.VISIBLE else View.GONE
        /*
         * 「下拉进私密」只在相册根页面有效——也就是相册这一栏、还没进任何文件夹、
         * 也没点开某个具体相册的那一屏。
         *
         * 之前是「只要不在私密内部就允许」，于是在自建文件夹、整合文件夹、
         * 甚至某个相册里面拉一下都会被弹去输密码，非常打断。现在收窄到唯一一屏：
         * 其他任何位置下拉只有刷新，永远碰不到第二档。
         */
        pull.secretEnabled = !inVault && folderId == 0L && albumKey == null &&
            tab == Tab.ALBUMS && dirPath.isEmpty()

        if (albumKey != null) {
            titleView.text = repo.albumName(albumKey!!)
        } else if (folderId != 0L) {
            // 文件夹内部的每个板块都用文件夹名做标题，一眼知道自己在哪一层
            titleView.text = repo.folder(folderId)?.name ?: "文件夹"
        } else if (dirMode) {
            titleView.text = if (dirPath.isEmpty()) "文件夹" else dirPath.substringAfterLast('/')
        } else {
            titleView.text = when (tab) {
                Tab.ALL -> "全部"
                Tab.PHOTOS -> "照片"
                Tab.VIDEOS -> "视频"
                Tab.ALBUMS -> "相册"
            }
        }

        when {
            !canRead -> {
                titleView.text = "Luma"
                subtitleView.text = "照片与视频"
                // 没有权限时头上不该出现「全部 / 相册」两个 tab：那里没有可切的东西
                syncHeader(false)
                showPermissionState()
                return
            }
            isAlbums -> {
                // 只要数字：不为了「N 个相册」建一份列表再排序
                val mine = repo.albumCountIn(folderId)
                val sys = repo.bucketRefsInCount(folderId)
                val subs = repo.folderCountIn(folderId)
                subtitleView.text = when {
                    inVault -> {
                        /*
                         * 这里以前写死「已加密」。Luma 现在并没有做内容加密——
                         * 真正生效的是「对其他应用隐藏」(.nomedia)，所以副标题必须
                         * 跟着那个开关走：开了就是已隐藏，没开就是未隐藏。
                         * 等以后真的做了加密，再把「已加密」加回来。
                         */
                        val hideOn = Nomedia.dirs(this).isNotEmpty()
                        val count = repo.hiddenCount()
                        val parts = ArrayList<String>(3)
                        parts.add("私密内容 · 共 $count 项")
                        if (hideOn) parts.add("已隐藏")
                        // 有「系统相册看不到」的文件时把这个数写在脸上：
                        // 用户正是在这里才会纳闷「明明编辑过，系统相册里怎么没有」
                        val diskOnly = if (hideOn) repo.diskOnlyCount() else 0
                        if (diskOnly > 0) parts.add("$diskOnly 项系统相册不可见")
                        parts.joinToString(" · ")
                    }
                    else -> {
                        // 0 个的类别直接不写：以前「0 个系统相册」这种半句没有任何信息量
                        val parts = ArrayList<String>(4)
                        if (folderId != 0L) {
                            val path = repo.folderPath(folderId).dropLast(1)
                                .joinToString(" / ") { it.name }
                            if (path.isNotBlank()) parts.add(path)
                            if (mine > 0) parts.add("$mine 个相册")
                            if (sys > 0) parts.add("$sys 个系统相册")
                            if (subs > 0) parts.add("$subs 个子文件夹")
                        } else {
                            if (mine > 0) parts.add("$mine 个自建相册")
                            if (sys > 0) parts.add("$sys 个系统相册")
                            // 只数根层级的文件夹：以前用 folders.size 把嵌套的和私密的
                            // 全算进来，副标题会凭空多出好几个
                            val rootFolders = repo.foldersIn(0L).size
                            if (rootFolders > 0) parts.add("$rootFolders 个文件夹")
                        }
                        if (parts.isEmpty()) "还没有相册" else parts.joinToString(" · ")
                    }
                }
            }
            dirMode -> {
                val path = if (dirPath.isEmpty()) "根目录" else "根目录 / " + dirPath.replace("/", " / ")
                subtitleView.text = String.format(
                    Locale.getDefault(), "%s · %,d 项", path, dirList.size
                )
                // 点路径可在层级之间直接跳（相当于一次性收起好几层）
                subtitleView.setOnClickListener { if (dirPath.isNotEmpty()) showDirJumpSheet() }
            }
            else -> {
                val list = currentList()
                val videos = list.count { it.isVideo }
                val photos = list.size - videos
                val prefix = if (folderId != 0L) "这个文件夹 · " else ""
                // 只看照片就别写「0 个视频」，只看视频也别写「0 张照片」——
                // 这种恒为 0 的统计只会让副标题变长，还挤掉真正想看的数字
                val body = when {
                    list.isEmpty() -> "0 项"
                    videos == 0 -> String.format(Locale.getDefault(), "%,d 张照片", photos)
                    photos == 0 -> String.format(Locale.getDefault(), "%,d 个视频", videos)
                    else -> String.format(
                        Locale.getDefault(), "%,d 项 · %,d 张照片 · %,d 个视频",
                        list.size, photos, videos
                    )
                }
                subtitleView.text = prefix + body
                subtitleView.setOnClickListener(null)
            }
        }

        loadingView.visibility = View.GONE
        emptyView.visibility = View.GONE
        recycler.visibility = View.VISIBLE

        updateChips()
        syncHeader(true)

        if (isAlbums) {
            hideTimeline()
            // 私密文件夹里相册和照片混排，默认 3 列（捏合能改，数字存在 vaultSpan 里）
            val spans = if (inVault) vaultAlbumSpan else albumSpanCount
            val lm = recycler.layoutManager
            if (lm !is GridLayoutManager || lm is DirGridLM || lm is MediaGridLM ||
                lm.spanCount != spans || recycler.adapter !== albumAdapter
            ) {
                recycler.layoutManager = GridLayoutManager(this, spans).also { g ->
                    g.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                        override fun getSpanSize(position: Int): Int {
                            val full = g.spanCount.coerceAtLeast(1)
                            return if (albumAdapter.isFullRow(position)) full else 1
                        }
                    }
                }
            }
            recycler.adapter = albumAdapter
            val albums = if (inVault) {
                // 不再默认塞一个「私密文件」假相册：单独放进去的照片直接平铺在下面
                repo.userAlbumRefs(includeVault = true).filter { it.folderId == folderId }
            } else {
                repo.userAlbumRefs().filter { it.folderId == folderId }
            }
            // 「按真实路径存到相册列表」的文件夹，直接把那个目录下的媒体铺在下面；
            // 私密文件夹则是单独放进去的那些照片视频。
            val srcPath = if (inVault) null
            else repo.folder(folderId)?.sourcePath?.takeIf { it.isNotBlank() }
            val extraMedias: List<MediaItem>
            // 真实目录里的子文件夹：点开才登记成应用内文件夹，于是一层层都能走下去
            val dirFolders: List<FolderRef>
            if (isVaultFolder(folderId)) {
                extraMedias = repo.vaultMediaItems(folderId)
                dirFolders = emptyList()
            } else if (inVault) {
                // 私密文件夹里的子文件夹：内容要用「含私密」的那份索引去取，
                // 否则 visibleItems 已经把它们剔掉了，点进去就是一片空白。
                // 另外还要带上「单独放进这个子文件夹」的照片视频。
                val src = repo.folder(folderId)?.sourcePath?.takeIf { it.isNotBlank() }
                val byPath = if (src != null)
                    repo.mediaInPath(src, deep = false, limit = 800, includeVault = true)
                else emptyList()
                extraMedias = byPath + repo.vaultMediaItems(folderId)
                val existing = repo.foldersIn(folderId).map { it.sourcePath.lowercase() }.toSet()
                dirFolders = if (src != null) repo.subDirStats(src, includeVault = true)
                    // 已经登记成应用内文件夹的目录不再重复列出（哪怕它被移到了私密里），
                    // 否则这里会冒出一个同名、0 项、点开却能看到内容的「幽灵文件夹」
                    .filter { it.path.lowercase() !in existing && repo.folderByPath(it.path) == null }
                    .map { st ->
                        FolderRef(
                            id = 0L,
                            name = st.path.substringAfterLast('/'),
                            albumCount = 0,
                            folderCount = 0,
                            cover = st.cover,
                            mediaCount = st.count,
                            path = st.path
                        )
                    }
                else emptyList()
            } else if (srcPath != null) {
                extraMedias = repo.mediaInPath(srcPath, deep = false, limit = 800)
                val existing = repo.foldersIn(folderId).map { it.sourcePath.lowercase() }.toSet()
                // 一次遍历拿齐所有子目录的项数与封面。以前是每个子目录各调两次
                // mediaInPath（取封面 + 数数量），几十个子目录就要扫几十遍全库。
                dirFolders = repo.subDirStats(srcPath)
                    .filter { it.path.lowercase() !in existing && repo.folderByPath(it.path) == null }
                    .map { s ->
                        FolderRef(
                            id = 0L,
                            name = s.path.substringAfterLast('/'),
                            albumCount = 0,
                            folderCount = 0,
                            cover = s.cover,
                            mediaCount = s.count,
                            path = s.path
                        )
                    }
            } else {
                extraMedias = emptyList()
                dirFolders = emptyList()
            }
            shownFolderMedias = extraMedias
            val buckets = repo.bucketRefsIn(folderId)
            val folders = repo.folderRefs(folderId) + dirFolders
            // 相册页也要服从「排序」这个开关：以前这里从来没有按名称排过，
            // 选「按名称」只是在排照片，相册列表原样不动，看起来就是「没生效 / 被打乱」。
            val byName = sortIndex == 4
            albumAdapter.submit(
                userAlbums = if (byName) albums.sortedWith(byAlbumName) else albums,
                folders = if (byName) folders.sortedWith(byFolderName) else folders,
                buckets = if (byName) buckets.sortedWith(byAlbumName) else buckets,
                /*
                 * 私密文件夹的入口已经搬到「下拉刷新继续下拉」那条手势上（见 refreshPull），
                 * 这里只在**已经进入私密文件夹内部**时才传，用来显示「添加内容」那一行。
                 * 顺带满足「进入任意文件夹后，界面上不能再出现私密文件夹入口」。
                 */
                vault = if (inVault) VaultInfo(
                    albumCount = 0,
                    mediaCount = 0,
                    configured = repo.vaultConfigured(),
                    inside = true
                ) else null,
                medias = extraMedias
            )
            albumAdapter.setSelectionMode(albumSelectionMode, albumSelection.toSet())
            albumCandidates = albumAdapter.albumRefs()
            updateCellSize()
            applyScrollRestore()
            if (folderId == 0L && albumKey == null && !inVault) maybeShowFolderTip()
            return
        }

        if (dirMode) {
            hideTimeline()
            renderDirBrowser(dirList)
            applyScrollRestore()
            return
        }

        val list = currentList()
        albumBar.visibility = View.GONE
        vaultOutBtn.visibility = if (albumKey?.let { isVaultMediaKey(it) } == true) View.VISIBLE else View.GONE
        mediaAdapter.folderSections = false
        // 分组标签跟着排序走：
        // · 按时间 → 月份 / 日期
        // · 按名称 → A~Z、#（数字）、汉字首字
        // · 按大小 → 不分组，改为在每格左下角标出体积（见 showSizeBadge）
        mediaAdapter.headerMode = if (sortIndex == 4) MediaGridAdapter.HEADER_NAME else MediaGridAdapter.HEADER_TIME
        mediaAdapter.showHeaders =
            (sortIndex == 0 || sortIndex == 1 || sortIndex == 4) && !hideTimeGroup
        mediaAdapter.showSizeBadge = sortIndex == 2
        mediaAdapter.selectionMode = selectionMode
        mediaAdapter.selectedIds = selection.toSet()
        mediaAdapter.spanCount = spanCount
        // 先把数据交上去，再决定网格：`isFullRow()` 读的是 adapter 自己的行表，
        // 如果还留着上一屏的行表，第一帧可能把分组标题量成一格宽。
        mediaAdapter.submit(list)
        // 换 adapter 之前先判断「网格要不要换」：setAdapter 之后再比，
        // `recycler.adapter !== mediaAdapter` 永远为 false，相册页那套网格就被留下了。
        val needNewLm = recycler.adapter !== mediaAdapter ||
            recycler.layoutManager !is MediaGridLM ||
            (recycler.layoutManager as GridLayoutManager?)?.spanCount != spanCount
        if (recycler.adapter !== mediaAdapter) recycler.adapter = mediaAdapter
        if (needNewLm) recycler.layoutManager = makeGrid(spanCount)
        updateCellSize()
        updateTimeline(list)

        if (list.isEmpty()) showEmptyState() else applyScrollRestore()
    }

    /**
     * 时间轴只在「按时间排序」时出现。
     *
     * 其余排序下月份不再连续（按大小、按名称、按目录结构），
     * 摆一条月份刻度只会让人拖到不相干的位置，所以直接收起。
     * 相册列表、目录浏览、搜索页也都没有时间轴。
     */
    private fun updateTimeline(list: List<MediaItem>) {
        if (!::timelineBar.isInitialized || !::stickyDate.isInitialized) return
        val on = (sortIndex == 0 || sortIndex == 1) && !hideTimeGroup &&
            list.isNotEmpty() && recycler.adapter === mediaAdapter
        if (!on) {
            hideTimeline()
            return
        }
        // 刻度会占住右侧一条竖带，网格整片左移并让出这段宽度（不是压在图上）
        val railPad = dpf(TimelineBar.railWidthDp + TimelineBar.railGapDp)
        if (recycler.paddingRight != railPad) {
            recycler.setPadding(dpf(5f), dpf(2f), railPad, dpf(100f))
            updateCellSize()
        }
        stickyDate.enabled = true
        timelineBar.setMarks(mediaAdapter.timelineMarks())
        val p = (recycler.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition()
        if (p != null && p != RecyclerView.NO_POSITION) timelineBar.setActivePosition(p)
        recycler.invalidate()
        syncFabMargin()
    }

    private fun hideTimeline() {
        if (::timelineBar.isInitialized) {
            timelineBar.visibility = View.GONE
            timelineBar.setMarks(emptyList())
        }
        if (::stickyDate.isInitialized) stickyDate.enabled = false
        if (::recycler.isInitialized) {
            if (recycler.paddingRight != dpf(5f)) {
                recycler.setPadding(dpf(5f), dpf(2f), dpf(5f), dpf(100f))
                updateCellSize()
            }
            recycler.invalidate()
        }
        syncFabMargin()
    }

    /**
     * 右下角「回到顶部」按钮。
     *
     * 翻过一屏（约 360dp）才出现：刚进来列表就在顶部，摆个按钮只会挡第一行的图。
     * 选择模式下整条底栏已经在下面，再叠一个圆钮既拥挤又容易误触，直接收起。
     */
    private fun updateTopFab() {
        if (!::topFab.isInitialized || !::recycler.isInitialized) return
        syncFabMargin()
        val eligible = !selectionMode && !albumSelectionMode && !isVaultFolder(folderId)
        val deep = recycler.computeVerticalScrollOffset() > dpf(360f)
        val show = eligible && deep && recycler.visibility == View.VISIBLE
        if (show == fabVisible) return
        fabVisible = show
        topFab.animate().cancel()
        if (show) {
            topFab.visibility = View.VISIBLE
            topFab.alpha = 0f
            topFab.scaleX = 0.82f
            topFab.scaleY = 0.82f
            topFab.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(170)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        } else {
            topFab.animate().alpha(0f).scaleX(0.86f).scaleY(0.86f)
                .setDuration(130)
                .withEndAction { if (!fabVisible) topFab.visibility = View.GONE }
                .start()
        }
    }

    /** 时间轴出现时它独占右侧 26dp，圆钮要让开，否则两个叠在一起 */
    private fun syncFabMargin() {
        if (!::topFab.isInitialized || !::timelineBar.isInitialized) return
        val lp = topFab.layoutParams as? FrameLayout.LayoutParams ?: return
        val right = if (timelineBar.visibility == View.VISIBLE)
            dpf(TimelineBar.railWidthDp + TimelineBar.railGapDp + 4f) else dpf(14f)
        if (lp.rightMargin != right) {
            lp.rightMargin = right
            topFab.layoutParams = lp
        }
    }

    /**
     * 头部三排的显隐统一由 [syncHeader] 决定，这里只保留旧调用点。
     * 私密文件夹里只有相册这一栏，摆着四个 tab 只会让人误以为能切过去。
     */
    private fun refreshChipsVisibility() {
        syncHeader(false)
    }

    private fun updateChips() {
        // 选中项没变就别碰这些 View：每次赋值 background / typeface 都会让
        // 胶囊重新测量、重画一遍，而 render() 在刷新、增删、改名的每一步都会走一次
        val key = "$tab|${albumKey != null}"
        if (key == chipsStateKey) return
        chipsStateKey = key
        // 相册内部只保留「全部 / 照片 / 视频」：在相册里再点「相册」没有意义，
        // 摆着它只会让人以为还能切回相册列表
        chipViews[Tab.ALBUMS]?.visibility = if (albumKey != null) View.GONE else View.VISIBLE
        for ((t, v) in chipViews) {
            val selected = t == tab && albumKey == null
            v.setTextColor(if (selected) Palette.TEXT else Palette.TEXT_DIM)
            v.typeface = if (selected) tfMedium else tfRegular
            v.background = if (selected)
                roundedDrawable(Palette.SURFACE_HI, dpf(99f), dpf(1f), Palette.STROKE)
            else roundedDrawable(Color.TRANSPARENT, dpf(99f))
        }
    }

    private fun showEmptyState() {
        hideTimeline()
        if (!hasPermission()) {
            showPermissionState()
            return
        }
        emptyView.visibility = View.VISIBLE
        // 同一个「空」在不同位置含义不一样：不说清楚，用户会以为扫描坏了
        when {
            isVaultFolder(folderId) -> {
                emptyTitle.text = "私密文件夹是空的"
                emptyDesc.text = "长按照片选「移到私密」，或在相册页点「＋」添加"
            }
            folderId != 0L -> {
                emptyTitle.text = "这个文件夹是空的"
                emptyDesc.text = "长按相册或照片，把它们放进来"
            }
            albumKey != null -> {
                emptyTitle.text = "这个相册是空的"
                emptyDesc.text = "长按照片，选择「添加到相册」即可"
            }
            tab == Tab.PHOTOS -> {
                emptyTitle.text = "还没有照片"
                emptyDesc.text = "手机里的照片会自动出现在这里"
            }
            tab == Tab.VIDEOS -> {
                emptyTitle.text = "还没有视频"
                emptyDesc.text = "录一段视频，或从其他位置导入"
            }
            else -> {
                emptyTitle.text = "这里还没有内容"
                emptyDesc.text = "拍点照片或视频，它们会自动出现在这里"
            }
        }
        emptyAction.visibility = View.GONE
    }

    private fun showPermissionState() {
        hideTimeline()
        recycler.visibility = View.INVISIBLE
        emptyView.visibility = View.VISIBLE
        emptyTitle.text = "允许访问照片与视频"
        emptyDesc.text = "Luma 只在本机读取你的相册，不会上传任何文件"
        emptyAction.visibility = View.VISIBLE
        emptyAction.text = "授予权限"
        emptyAction.setOnClickListener { requestMediaPermission() }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            if (hasPermission()) {
                loadingView.visibility = View.VISIBLE
                lifecycleScope.launch {
                    repo.refresh()
                    loadingView.visibility = View.GONE
                    render()
                }
            } else {
                toast("没有权限无法读取相册")
            }
        }
    }

    // ---------------------------------------------------------------- 交互

    override fun onOpen(item: MediaItem, position: Int) {
        if (selectionMode) {
            onToggleSelect(item)
            return
        }
        val list = currentList()
        val index = list.indexOfFirst { it.id == item.id }
        startActivity(Intent(this, ViewerActivity::class.java).apply {
            putExtra("albumKey", albumKey)
            putExtra("tab", tab.ordinal)
            putExtra("sort", sortIndex)
            // 文件夹里点开照片时必须把「在哪个文件夹」也带上：看图页只拿到
            // 板块/排序会重建一份全局列表，下标对不上，经常打开的另一张，
            // 左右滑也会滑出文件夹
            putExtra("folderId", if (albumKey == null) folderId else 0L)
            putExtra("pos", index.coerceAtLeast(0))
        })
    }

    override fun onLongPress(item: MediaItem) {
        if (!selectionMode) enterSelection(item)
    }

    override fun onToggleSelect(item: MediaItem) {
        if (selection.contains(item.id)) selection.remove(item.id) else selection.add(item.id)
        if (selection.isEmpty()) exitSelection() else updateSelectionUi()
    }

    private fun enterSelection(item: MediaItem) {
        selectionMode = true
        selection.clear()
        selection.add(item.id)
        // 选择条要顶掉筛选条的位置：头部三排的显隐统一走 syncHeader
        refreshChipsVisibility()
        selectRow.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        bottomBar.alpha = 0f
        bottomBar.translationY = dpf(20f).toFloat()
        bottomBar.animate().alpha(1f).translationY(0f).setDuration(200).start()
        mediaAdapter.setSelectionMode(true, selection.toSet())
        updateSelectionUi()
        updateTopFab()
    }

    private fun updateSelectionUi() {
        selectCount.text = "已选 ${selection.size} 项"
        mediaAdapter.selectionMode = true
        mediaAdapter.selectedIds = selection.toSet()
        mediaAdapter.notifyDataSetChanged()
    }

    private fun exitSelection() {
        selectionMode = false
        selection.clear()
        refreshChipsVisibility()
        selectRow.visibility = View.GONE
        bottomBar.visibility = View.GONE
        actionRow.visibility = View.VISIBLE
        mediaAdapter.setSelectionMode(false, emptySet())
        updateTopFab()
    }

    private fun selectAll() {
        if (albumSelectionMode) {
            selectAllAlbums()
            return
        }
        val all = currentList().map { it.id }
        if (selection.size == all.size) selection.clear() else {
            selection.clear()
            selection.addAll(all)
        }
        updateSelectionUi()
    }

    private fun pickAlbumForSelection() {
        if (selection.isEmpty()) return
        val ids = selection.toList()
        Sheets.showAlbumPicker(this, repo, ids, onChanged = {
            toast("已添加到相册 · 原图仍然只保存一份")
            if (albumKey != null) render()
        })
    }

    private fun confirmDeleteSelection() {
        if (selection.isEmpty()) return
        val count = selection.size
        Sheets.showConfirm(
            this, "删除 $count 项？",
            "文件会从设备中永久删除，所在相册里的这条也会一并移除。",
            "删除", danger = true
        ) {
            val items = repo.itemsByIds(selection.toList())
            deleteMedia(items) { deleted ->
                exitSelection()
                if (deleted > 0) toast("已删除 $deleted 项")
            }
        }
    }

    private fun promptCreateAlbum() {
        Sheets.showInput(this, "新建相册", "", "创建") { name ->
            if (name.isNotBlank()) {
                repo.createAlbum(name, folderId = folderId)
                toast("已创建相册「$name」")
                render()
            }
        }
    }

    private fun showSortSheet() {
        Sheets.showOptionsWithToggle(
            this, "排序方式", sortNames.toList(), sortIndex,
            toggleLabel = "隐藏时间分组（全部混排）",
            toggleOn = hideTimeGroup,
            onPick = {
                sortIndex = it
                dirPath = ""
                render()
                recycler.scrollToPosition(0)
            },
            onToggle = { on ->
                hideTimeGroup = on
                Settings.setHideTimeGroup(this, on)
                render()
                toast(if (on) "已隐藏时间分组" else "已恢复时间分组")
            }
        )
    }

    private fun showMoreSheet() {
        if (isVaultFolder(folderId)) {
            showVaultSettings()
            return
        }
        val options = listOf(
            "刷新媒体库", "重新扫描相似项", "清理缩略图缓存",
            "设置…", "查看崩溃日志"
        )
        Sheets.showOptions(this, "", options, -1) { index ->
            when (index) {
                0 -> lifecycleScope.launch {
                    repo.refresh()
                    render()
                    toast("已刷新")
                }
                1 -> startDuplicateScan()
                2 -> {
                    ThumbLoader.clearDisk()
                    mediaAdapter.notifyDataSetChanged()
                    toast("缩略图缓存已清理")
                }
                3 -> startActivityForResult(Intent(this, SettingsActivity::class.java), REQ_SETTINGS)
                else -> CrashLogger.showList(this)
            }
        }
    }


    // ---------------------------------------------------------------- 文件夹与拖拽

    private var dragAlbum: AlbumRef? = null
    private var dragCell: View? = null
    private var dragGhost: TextView? = null
    private var dragMoved = false
    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragDropFolder = 0L

    private fun promptCreateFolder(onCreated: (Long) -> Unit = {}) {
        Sheets.showInput(this, "新建文件夹", "", "创建") { name ->
            if (name.isNotBlank()) {
                val id = repo.createFolder(name, folderId)
                toast("已创建文件夹「$name」")
                render()
                onCreated(id)
            }
        }
    }

    private fun showFolderMenu(ref: com.luma.gallery.data.FolderRef) {
        /*
         * 「解散文件夹」和「删除文件夹」本来就是同一套操作：
         * 把里面的相册、子文件夹上移到父级，然后把这个文件夹自己从列表里拿掉，
         * 手机里的任何文件都不动（`dissolveFolder` 负责这一切，并且会连子孙一起收）。
         *
         * 既然一模一样，就不要摆两个名字让人猜区别——只留「解散」。
         */
        val srcPath = repo.folder(ref.id)?.sourcePath.orEmpty()
        val inVaultFolder = repo.inVaultTree(ref.id)
        val options = arrayListOf("新建子文件夹", "重命名文件夹", "解散文件夹")
        if (inVaultFolder) {
            options.add("移出私密文件夹")
            options.add("把整个文件夹设为真隐藏")
        } else if (!isVaultFolder(folderId)) options.add("移到私密文件夹")
        Sheets.showOptions(this, ref.name, options, -1) { index ->
            when (options[index]) {
                "移出私密文件夹" -> Sheets.showConfirm(
                    this, "把「${ref.name}」移出私密文件夹？",
                    "它和它下面的子文件夹会回到相册首页，里面的照片视频也会重新出现在「全部 / 照片 / 视频」里。", "移出"
                ) {
                    repo.moveFolderTo(ref.id, 0L)
                    afterVaultChange("已移出私密文件夹")
                }
                "把整个文件夹设为真隐藏" -> hideRealFolder(ref)
                "解散文件夹" -> {
                    val subCount = repo.subFolderCountDeep(ref.id)
                    val extra = buildString {
                        if (subCount > 0) {
                            append("\n\n它下面的 ")
                            append(subCount)
                            append(" 个子文件夹会一起解散，不用再一层层往下删。")
                        }
                        if (srcPath.isNotBlank()) {
                            append("\n\n这个文件夹对应手机里的「$srcPath」目录，解散只影响 Luma 里的归类，" +
                                "那个目录和里面的文件完全不动。")
                        } else {
                            append("\n\n里面的相册会原样回到上一层，各自独立，照片视频一张都不会少。")
                        }
                    }
                    Sheets.showConfirm(
                        this, "解散「${ref.name}」？",
                        "文件夹本身会被移除。$extra",
                        "解散"
                    ) {
                        val parent = repo.folder(ref.id)?.parentId ?: 0L
                        val removed = repo.dissolveFolder(ref.id)
                        // 人可能正站在某个被带走的子文件夹里，先跳回上一层
                        if (repo.folder(folderId) == null) folderId = parent
                        toast(
                            if (removed > 1) "已解散 $removed 个文件夹，里面的相册都放回去了"
                            else "已解散，里面的相册都放回去了"
                        )
                        render()
                    }
                }
                "移到私密文件夹" -> {
                    if (!ensureVaultReady()) return@showOptions
                    Sheets.showConfirm(
                        this, "把文件夹移到私密文件夹？",
                        "「${ref.name}」及其中的相册会只显示在私密文件夹里。不会移动或删除设备里的文件。", "移到"
                    ) {
                        repo.moveFolderTo(ref.id, VAULT_FOLDER_ID)
                        afterVaultChange("已移到私密文件夹")
                    }
                }
                "新建子文件夹" -> Sheets.showInput(this, "在「${ref.name}」里新建文件夹", "", "创建") { name ->
                    if (name.isNotBlank()) {
                        repo.createFolder(name, ref.id)
                        render()
                    }
                }
                "重命名文件夹" -> Sheets.showInput(this, "重命名文件夹", ref.name, "保存") { name ->
                    if (name.isNotBlank()) {
                        repo.renameFolder(ref.id, name)
                        render()
                    }
                }
            }
        }
    }

    private fun showAlbumMenu(ref: AlbumRef) {
        val inFolder = ref.folderId != 0L
        // 用整棵子树判断：相册挂在私密里的子文件夹上时也算私密，
        // 否则它会显示成「移到私密文件夹」，却给不出「从私密移除」的出口
        val inVault = repo.inVaultTree(ref.folderId)
        val options = ArrayList<String>()
        options.add("选择")                    // 多选：批量放进文件夹
        if (!inVault) options.add("添加到文件夹…")
        options.add(if (ref.isUser) "重命名相册" else "重命名（仅 Luma 内显示）")
        if (!ref.isVirtual) options.add("更换封面")
        if (!inVault && !ref.isVirtual) options.add("移到私密文件夹")
        if (inVault) options.add("从私密文件夹移除")
        else if (inFolder) options.add("从文件夹移除")
        if (ref.isUser) {
            options.add("删除相册")
        } else if (repo.hasBucketAlias(ref.key)) {
            options.add("恢复系统相册名")
        }
        Sheets.showOptions(this, ref.name, options, -1) { index ->
            when (val picked = options[index]) {
                "选择" -> enterAlbumSelection(ref)
                "添加到文件夹…" -> pickFolderForAlbum(ref)
                "重命名相册", "重命名（仅 Luma 内显示）" -> {
                    val hint = if (ref.isUser) "重命名相册" else "重命名（只改 Luma 里显示的名字）"
                    Sheets.showInput(this, hint, ref.name, "保存") { name ->
                        if (name.isNotBlank()) {
                            if (ref.isUser) repo.renameAlbum(ref.userAlbumId, name)
                            else repo.renameBucket(ref.key, name)
                            render()
                        }
                    }
                }
                "移到私密文件夹" -> putAlbumIntoVault(ref)
                "更换封面" -> {
                    val list = repo.albumItems(ref.key)
                    if (list.isEmpty()) {
                        toast("这个相册里还没有内容")
                    } else {
                        CoverPicker.show(
                            this, "更换封面 · ${ref.name}", list, ref.cover?.id ?: 0L
                        ) { item ->
                            repo.setCover(ref, item.id)
                            render()
                            toast("封面已更新")
                        }
                    }
                }
                "从私密文件夹移除" -> Sheets.showConfirm(
                    this, "把相册从私密文件夹移除？",
                    "「${ref.name}」会回到相册首页，里面的照片会重新出现在「全部 / 照片 / 视频」里。", "移除"
                ) {
                    repo.moveToFolder(ref, 0L)
                    afterVaultChange("已从私密文件夹移除")
                }
                "从文件夹移除" -> Sheets.showConfirm(
                    this, "把相册从文件夹移除？",
                    "「${ref.name}」会回到上一层，相册里的照片不受影响。", "移除"
                ) {
                    val parent = repo.folder(ref.folderId)?.parentId ?: 0L
                    repo.moveToFolder(ref, parent)
                    render()
                }
                "恢复系统相册名" -> repo.restoreBucketName(ref.key).also { render() }
                else -> Sheets.showConfirm(
                    this, "删除相册「${ref.name}」？",
                    "只删除这个相册的整理关系，设备里的照片和视频不会被删除。",
                    "删除相册", danger = true
                ) {
                    repo.deleteAlbum(ref.userAlbumId)
                    toast("已删除相册")
                    render()
                }
            }
        }
    }

    private fun pickFolderForAlbum(ref: AlbumRef) {
        // 不再列「根目录」：这里选的是「要放进哪个文件夹」，
        // 想回上一层有长按菜单里的「从文件夹移除」，两个入口不要混在一起。
        val rows = ArrayList<Pair<Long, String>>()
        repo.manualFolders().sortedBy { repo.folderPathText(it.id) }.forEach { f ->
            rows.add(f.id to repo.folderPathText(f.id).ifBlank { f.name })
        }
        rows.add(-1L to "＋ 新建文件夹…")
        Sheets.showOptions(this, "把「${ref.name}」添加到", rows.map { it.second }, -1) { index ->
            val target = rows[index].first
            when {
                target == -1L -> promptCreateFolder { newId ->
                    repo.moveToFolder(ref, newId)
                    render()
                    toast("已移入新文件夹")
                }
                target == ref.folderId -> toast("已经在这个位置了")
                else -> {
                    repo.moveToFolder(ref, target)
                    render()
                    toast(if (target == 0L) "已移到根目录" else "已移入「${repo.folder(target)?.name}」")
                }
            }
        }
    }

    // ---------------------------------------------------------------- 相册多选

    private fun openAlbumRef(ref: AlbumRef) {
        // 记住进来时的那一栏，退出时原样回去
        if (albumKey == null) albumBackTab = tab
        albumKey = ref.key
        /*
         * 相册内部只有「全部 / 照片 / 视频」三档，没有「相册」这一档。
         * 从相册页点进来时 tab 还是 ALBUMS，不清掉的话四个胶囊会同时出现，
         * 而且「相册」还处于选中态。这里换成「全部」，后续由胶囊在相册内部筛选。
         */
        if (tab == Tab.ALBUMS) tab = Tab.ALL
        render()
    }

    private fun toggleAlbumSelect(ref: AlbumRef) {
        if (ref.isVirtual) return
        if (albumSelection.contains(ref.key)) albumSelection.remove(ref.key)
        else albumSelection.add(ref.key)
        if (albumSelection.isEmpty()) {
            exitAlbumSelection()
        } else {
            selectCount.text = "已选 ${albumSelection.size} 个相册"
            albumAdapter.setSelectionMode(true, albumSelection.toSet())
        }
    }

    private fun enterAlbumSelection(ref: AlbumRef) {
        albumSelectionMode = true
        albumSelection.clear()
        if (!ref.isVirtual) albumSelection.add(ref.key)
        refreshChipsVisibility()
        selectRow.visibility = View.VISIBLE
        actionRow.visibility = View.GONE
        selectCount.text = "已选 ${albumSelection.size} 个相册"
        albumBar.visibility = View.VISIBLE
        albumBar.alpha = 0f
        albumBar.translationY = dpf(20f).toFloat()
        albumBar.animate().alpha(1f).translationY(0f).setDuration(200).start()
        albumAdapter.setSelectionMode(true, albumSelection.toSet())
        updateAlbumBar()
        updateTopFab()
    }

    private fun exitAlbumSelection() {
        albumSelectionMode = false
        albumSelection.clear()
        refreshChipsVisibility()
        selectRow.visibility = View.GONE
        albumBar.visibility = View.GONE
        actionRow.visibility = View.VISIBLE
        albumAdapter.setSelectionMode(false, emptySet())
        updateTopFab()
    }

    private fun updateAlbumBar() {
        // 用整棵子树判断：相册挂在私密里的子文件夹上时也要显示「移除」，
        // 否则进到私密子文件夹里，多选按钮会变成「添加」——点下去是往文件夹里塞
        val inVault = inVaultTreeNow()
        // 短标签，和建造时保持一致；完整含义放在 contentDescription 里
        albumBarAdd.text = if (inVault) "移除" else "添加"
        albumBarAdd.contentDescription = if (inVault) "从私密文件夹移除" else "添加到文件夹"
        albumBarAdd.background = roundedDrawable(
            if (inVault) 0x337C5CFF else Palette.ACCENT, dpf(999f)
        )
        albumBarAdd.setTextColor(if (inVault) 0xFFB9A9FF.toInt() else Color.WHITE)
        // 整合只在普通相册列表里可用：私密文件夹内部不再套一层
        albumBarMerge.visibility = if (inVault) View.GONE else View.VISIBLE
        albumBarVault.visibility = if (inVault) View.GONE else View.VISIBLE
        albumBarRemove.visibility = if (!inVault && folderId != 0L) View.VISIBLE else View.GONE
    }

    /**
     * 把选中的相册按它们在手机里的**真实路径**整合成一个文件夹。
     *
     * 例：选了 A/B/C 和 A/B/D，最深公共母目录是 A/B，于是建一个叫「B」的文件夹，
     * C、D 都归进去。界面上看到的层级就和文件管理器里一致了。
     *
     * 只改应用内的归属，手机里的目录和文件一个都不动。
     */
    private fun mergeSelectionToFolder() {
        val refs = albumSelectionRefs()
        if (refs.size < 2) {
            toast("至少选两个相册才能整合")
            return
        }
        val detail = refs.joinToString("\n") {
            "· ${it.name}  →  ${repo.albumPathOf(it).ifBlank { "（没有路径信息）" }}"
        }
        val common = repo.commonParentPath(refs)
        if (common.isBlank()) {
            // 路径列表可能是十几行，正文必须能滚动，否则按钮会被顶出屏幕
            Sheets.showConfirmScrollable(
                this,
                "找不到共同的母文件夹",
                "这几个相册不在同一个存储目录下（或者没有路径信息），没法按真实路径整合。\n\n" +
                    "它们当前的位置：\n$detail\n\n" +
                    "换个组合试试：只要两个相册在同一个目录下（是兄弟目录），就能整合。",
                "知道了",
                scrollMaxDp = 260f
            ) {}
            return
        }
        val name = common.substringAfterLast('/')
        val existing = repo.folders.firstOrNull { it.sourcePath.equals(common, true) }
        val head = if (existing != null) {
            "已经有一个对应「$common」的文件夹「${existing.name}」了，这次会直接把相册归档进去，" +
                "不会再建一个同名的。"
        } else {
            "会用「$name」这个名字建一个文件夹。"
        }
        Sheets.showConfirmScrollable(
            this,
            "整合成「$name」文件夹？",
            "选中的相册在手机里的位置：\n$detail\n\n" +
                "它们最深的共同母文件夹是「$common」。$head\n\n" +
                "【按目录结构】文件夹会绑到这个真实目录，点进去能一层层看到目录里的实际内容，" +
                "和搜索页「存到相册列表」的效果一样。\n\n" +
                "【只做归类】文件夹里就只是这几个相册，不跟手机目录挂钩。\n\n" +
                "两种方式都只改应用内的归类，手机里的文件不会被移动、改名或复制。",
            "按目录结构",
            secondaryLabel = "只做归类",
            onSecondary = { doMerge(refs, keepStructure = false, name = name) },
            scrollMaxDp = 280f
        ) { doMerge(refs, keepStructure = true, name = name) }
    }

    private fun doMerge(refs: List<AlbumRef>, keepStructure: Boolean, name: String) {
        val id = repo.mergeAlbumsIntoFolder(refs, keepStructure)
        if (id == 0L) {
            toast("整合失败：找不到共同母文件夹")
            return
        }
        exitAlbumSelection()
        render()
        toast(
            if (keepStructure) "已整合到「$name」，点进去就是手机里那个目录"
            else "已整合到「$name」，点进去就能看到这些相册"
        )
    }

    private fun albumSelectionRefs(): List<AlbumRef> =
        albumCandidates.filter { albumSelection.contains(it.key) }

    private fun selectAllAlbums() {
        val all = albumCandidates.map { it.key }
        if (albumSelection.size == all.size) albumSelection.clear()
        else {
            albumSelection.clear()
            albumSelection.addAll(all)
        }
        if (albumSelection.isEmpty()) exitAlbumSelection() else {
            selectCount.text = "已选 ${albumSelection.size} 个相册"
            albumAdapter.setSelectionMode(true, albumSelection.toSet())
        }
    }

    private fun pickFolderForAlbumSelection() {
        if (albumSelection.isEmpty()) return
        val refs = albumSelectionRefs()
        val count = refs.size
        if (inVaultTreeNow()) {
            Sheets.showConfirm(
                this, "把 $count 个相册从私密文件夹移除？",
                "它们会回到相册首页，里面的内容会重新出现在「全部 / 照片 / 视频」里。", "移除"
            ) {
                repo.batched { refs.forEach { r -> repo.moveToFolder(r, 0L) } }
                exitAlbumSelection()
                afterVaultChange("已移除 $count 个相册")
            }
            return
        }
        val rows = ArrayList<Pair<Long, String>>()
        // 不列「根目录」：列表里铺一个「根目录」等于把「放进哪一层」和「什么都不做」
        // 混在一起，选中它多数时候只是让相册保持原位。取消勾选或长按里的
        // 「从文件夹移除」才是退出文件夹的入口。
        repo.manualFolders().sortedBy { repo.folderPathText(it.id) }.forEach { f ->
            rows.add(f.id to repo.folderPathText(f.id).ifBlank { f.name })
        }
        rows.add(-1L to "＋ 新建文件夹…")
        Sheets.showOptions(this, "把 $count 个相册添加到", rows.map { it.second }, -1) { index ->
            val target = rows[index].first
            when {
                target == -1L -> promptCreateFolder { newId ->
                    repo.batched { refs.forEach { r -> repo.moveToFolder(r, newId) } }
                    exitAlbumSelection()
                    render()
                    toast("已移入新文件夹")
                }
                target == folderId -> toast("已经在这个位置了")
                else -> {
                    repo.batched { refs.forEach { r -> repo.moveToFolder(r, target) } }
                    exitAlbumSelection()
                    render()
                    toast(if (target == 0L) "已移到根目录" else "已移入「${repo.folder(target)?.name}」")
                }
            }
        }
    }

    /**
     * 批量删除相册。
     *
     * 只删「应用内相册」这条整理记录，设备里的照片视频一张不动。
     * 系统相册本质是手机里的真实目录（DCIM/Camera 这类），删不掉也不该删，
     * 选中了也要在确认框里说清楚，别让人以为点了没反应。
     */
    private fun confirmDeleteAlbumSelection() {
        if (albumSelection.isEmpty()) return
        val refs = albumCandidates.filter { it.key in albumSelection }
        val deletable = refs.filter { it.isUser }
        val skipped = refs.size - deletable.size
        if (deletable.isEmpty()) {
            toast("系统相册不能删除，只能整理或从文件夹移除")
            return
        }
        val extra = if (skipped > 0)
            "\n\n另外 $skipped 个是系统相册（手机里的真实目录），会保持原样。"
        else ""
        Sheets.showConfirm(
            this, "删除 ${deletable.size} 个相册？",
            "只删除这些相册的整理关系，设备里的照片和视频不会被删除。$extra",
            "删除相册", danger = true
        ) {
            repo.batched { deletable.forEach { repo.deleteAlbum(it.userAlbumId) } }
            exitAlbumSelection()
            toast("已删除 ${deletable.size} 个相册")
            render()
        }
    }

    /** 批量移出当前文件夹：一律二次确认 */
    private fun confirmMoveSelectionOut() {
        if (albumSelection.isEmpty()) return
        val refs = albumSelectionRefs()
        val parent = repo.folder(folderId)?.parentId ?: 0L
        Sheets.showConfirm(
            this, "把 ${refs.size} 个相册从文件夹移除？",
            "它们会回到上一层，相册里的照片不受影响。", "移除"
        ) {
            repo.batched { refs.forEach { r -> repo.moveToFolder(r, parent) } }
            exitAlbumSelection()
            render()
            toast("已移除 ${refs.size} 个相册")
        }
    }

    // ---------------------------------------------------------------- 私密文件夹

    private fun openVaultFlow() {
        vaultFlowEnter = true
        val mode = if (!repo.vaultConfigured()) VaultAuthActivity.MODE_SETUP
        else VaultAuthActivity.MODE_UNLOCK
        startActivityForResult(
            Intent(this, VaultAuthActivity::class.java).putExtra(VaultAuthActivity.EXTRA_MODE, mode),
            REQ_VAULT
        )
    }

    /**
     * 进入私密文件夹：**先按目录把内容一次读齐，再画第一帧**。
     *
     * 私密内容被 `.nomedia` 从系统媒体库里摘掉了，媒体库和缓存都不一定有全部条目。
     * 以前是「先画已有的、后台一轮轮刷新往上补」，用户看到的就是打开只有一部分、
     * 之后一分多钟里照片一张张往外冒，还一直闪。现在直接扫一遍私密目录，
     * 补齐后只重画一次——打开就是完整的一屏。
     */
    private fun openVaultContent() {
        lifecycleScope.launch {
            listCache.clear()
            val overlay = BusyOverlay.show(
                findViewById(android.R.id.content), "正在打开私密文件夹", "正在读取私密内容…"
            )
            busyOverlay = overlay
            try {
                repo.syncVaultFromDisk()
            } catch (_: Throwable) {
                // 读盘失败就按现有索引显示，不能把人挡在门外
            } finally {
                busyOverlay = null
                if (!isFinishing && !isDestroyed) overlay.dismiss()
            }
            listCache.clear()
            render()
            recycler.scrollToPosition(0)
        }
    }

    /**
     * 私密里单独放进去的照片 / 视频：长按给出「移出 / 删除」。
     *
     * 以前这两张图只能看不能动——「移出私密」按钮挂在那个已经不再生成的
     * 「私密文件」假相册上，而私密页的格子又没有长按，结果放进去就取不出来了。
     */
    private fun showVaultMediaMenu(item: MediaItem) {
        val individual = repo.isIndividuallyInVault(item.id)
        val isReal = RealVault.sids(this).contains(item.id)
        val realLabel = if (isReal) "从真隐藏还原" else "设为真隐藏（仅本应用可见）"
        // 真隐藏的项在清单独占一份记录，「移出私密」对它没有意义，只能还原或删除
        val options = if (isReal) arrayListOf(realLabel, "删除")
        else arrayListOf(realLabel, "移出私密文件夹", "删除")
        val title = item.name.ifBlank { if (item.isVideo) "这段视频" else "这张照片" }
        Sheets.showOptions(this, title, options, -1) { index ->
            when (options.getOrNull(index)) {
                realLabel -> if (isReal) {
                    restoreRealKeys(listOfNotNull(RealVault.keyOfId(this, item.id)))
                } else {
                    hideRealItems(listOf(item))
                }
                "移出私密文件夹" -> {
                    if (!individual) {
                        toast("这一项属于整个文件夹，请把文件夹一起移出私密")
                    } else {
                        repo.removeMediaFromVault(folderId, listOf(item.id))
                        afterVaultChange("已移出私密文件夹")
                    }
                }
                "删除" -> Sheets.showConfirm(
                    this, "删除这一项？",
                    "文件会从设备中永久删除，无法恢复。", "删除", danger = true
                ) {
                    deleteMedia(listOf(item)) { n ->
                        if (n > 0) toast("已删除")
                        render()
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 真隐藏

    /**
     * 把一批私密内容搬进应用内部私有库。
     *
     * 和 `.nomedia` 的区别：那个只是让系统扫描器跳过目录，文件还在原地；
     * 这里文件真的离开原存储，只有本进程读得到。
     */
    private fun hideRealItems(items: List<MediaItem>, into: Long = folderId) {
        if (items.isEmpty()) {
            toast("没有可以真隐藏的内容")
            return
        }
        val bytes = items.sumOf { if (it.size > 0) it.size else 0L }
        val need = if (bytes >= (1L shl 20)) formatSize(bytes) else "不到 1 MB"
        Sheets.showConfirm(
            this, "设为真隐藏？",
            "这 ${items.size} 项会被搬进应用私有目录（约 $need）。\n\n" +
                "· 搬走之后：系统相册、微信、QQ、文件管理器、电脑插线都看不到\n" +
                "· 文件内容一个字节都不改：EXIF、拍摄时间、尺寸全部原样保留\n" +
                "· 相册仍然是相册：它会留在原来的相册里，不会散成一堆图\n" +
                "· 随时可以「还原」，回到原来的位置、原来的文件名\n\n" +
                "注意：卸载本应用会连私有库一起删除，无法恢复。重要内容请先还原。",
            "开始搬运", danger = true
        ) {
            lifecycleScope.launch {
                val overlay = BusyOverlay.show(
                    findViewById(android.R.id.content), "正在设为真隐藏", "正在搬运文件…"
                )
                busyOverlay = overlay
                /*
                 * 整段包 try/finally。
                 *
                 * 浮层是「吃掉所有触摸」的，一旦某个环节抛异常而没有 dismiss，
                 * 整个界面就再也点不动了，只能杀进程。以前只有 disableNomedia
                 * 做了这层保护，这里漏了。
                 */
                val result = try {
                    /*
                     * 搬之前先问清楚每个文件属于哪个相册。
                     *
                     * 搬走之后文件就不在媒体索引里了，届时再问必然是空——
                     * 相册卡于是变成「只有名字」的空壳，内容全掉到文件夹底部。
                     * 所以归属必须在**这一步之前**从相册表里读出来，写进清单。
                     */
                    val albumKeys = withContext(Dispatchers.Default) {
                        items.associate { it.id to repo.albumKeyOf(it) }
                    }
                    withContext(Dispatchers.IO) {
                        runCatching {
                            RealVault.hide(
                                this@MainActivity, items, into
                            ) { m -> albumKeys[m.id].orEmpty() }
                        }.getOrNull()
                    }
                } finally {
                    busyOverlay = null
                    if (!isFinishing && !isDestroyed) overlay.dismiss()
                }
                listCache.clear()
                render()
                toast(
                    when {
                        result == null -> "搬运失败，原文件没有移动"
                        result.failed == 0 -> "已真隐藏 ${result.ok} 项"
                        result.ok == 0 -> "搬运失败：${result.failed} 项可能已被移动或删除"
                        else -> "已真隐藏 ${result.ok} 项，${result.failed} 项失败（原文件未动）"
                    }
                )
            }
        }
    }

    /** 把清单里的若干项还原回原路径 */
    private fun restoreRealKeys(keys: List<String>) {
        if (keys.isEmpty()) {
            toast("没有可还原的内容")
            return
        }
        lifecycleScope.launch {
            val overlay = BusyOverlay.show(
                findViewById(android.R.id.content), "正在还原", "正在写回原位置…"
            )
            busyOverlay = overlay
            // 同样包 try/finally：协程被取消（退出页面）时也要把浮层收掉
            val result = try {
                val r = withContext(Dispatchers.IO) {
                    runCatching { RealVault.restore(this@MainActivity, keys) }.getOrNull()
                }
                // 文件回到原路径之后，索引里那条旧记录要重新补上
                withContext(Dispatchers.IO) { runCatching { repo.refresh() } }
                r
            } finally {
                busyOverlay = null
                if (!isFinishing && !isDestroyed) overlay.dismiss()
            }
            listCache.clear()
            render()
            val hiddenNote = result?.stillHidden ?: 0
            when {
                result == null -> toast("还原失败，私有库里的文件还在")
                result.ok == 0 -> toast("还原失败：${result.failed} 项未能写回")
                result.failed > 0 -> toast("已还原 ${result.ok} 项，${result.failed} 项失败")
                /*
                 * 全部还原成功、但落点目录仍然带 `.nomedia`。
                 *
                 * 这不是失败：文件一个字节不差地回到原位置了，只是那一整个目录
                 * 还在私密文件夹里，系统扫描器照旧跳过它。必须把因果关系说清楚，
                 * 并告诉用户唯一的出口——把这个相册移出私密文件夹。
                 * 一旦移出，`.nomedia` 会被清掉、系统重新收录，时间也会被
                 * RestoreMeta 自动压回原来的值。
                 */
                hiddenNote > 0 -> Sheets.showReport(
                    this@MainActivity,
                    "已还原 $hiddenNote 项，但系统相册暂时看不到",
                    "文件已经回到原来的位置、原来的文件名，内容一个字节都没改。\n\n" +
                        "看不到的原因是：这些文件所在的相册还在私密文件夹里，那个目录上" +
                        "还压着一个 `.nomedia`，系统相册会跳过整个目录。\n\n" +
                        "要让它们重新出现在系统相册里：长按这个相册 →「移出私密文件夹」。" +
                        "移出的那一刻系统会重新收录它们，我也会把拍摄/加入时间自动改回原值。",
                    "知道了"
                ) {}
                else -> toast("已还原 ${result.ok} 项")
            }
        }
    }

    /** 私密里「整个相册」的菜单：长按相册原本是拖拽排序，私密里要给真隐藏留入口 */
    private fun showVaultAlbumMenu(ref: AlbumRef, cell: View) {
        val bid = if (ref.isBucket) ref.key.removePrefix("bucket:").toLongOrNull() ?: 0L else 0L
        val realKeys = if (bid != 0L) RealVault.keysInBucket(this, bid) else emptyList()
        val realCount = runCatching { RealVault.countOfAlbum(this, ref.key) }
            .getOrDefault(realKeys.size)
        // 私密里的相册以前没有出口：只能移文件夹，不能移相册，相册只能一直锁在私密里
        val options = arrayListOf("移出私密文件夹", "选择", "把整个相册设为真隐藏")
        if (realKeys.isNotEmpty()) options.add("还原这个相册的真隐藏内容（${realKeys.size} 项）")
        options.add("拖拽排序")
        Sheets.showOptions(this, ref.name, options, -1) { index ->
            when (options.getOrNull(index)) {
                "移出私密文件夹" -> {
                    val extra = if (realCount > 0) {
                        "\n\n注意：这个相册还有 $realCount 项「真隐藏」内容留在应用私有库里，移出相册不会把它们放回来——" +
                            "它们会出现在私密文件夹底部的散项里，需要的话在那里单独还原。"
                    } else ""
                    Sheets.showConfirm(
                        this, "把「${ref.name}」移出私密文件夹？",
                        "它会回到相册首页，里面的照片视频也会重新出现在「全部 / 照片 / 视频」里。$extra",
                        "移出"
                    ) {
                        repo.moveToFolder(ref, 0L)
                        afterVaultChange("已移出私密文件夹")
                    }
                }
                "把整个相册设为真隐藏" -> {
                    val items = repo.albumItems(ref.key)
                    // 必须挂回相册自己所在的文件夹，而不是当前浏览的这一层：
                    // 否则还原后这批文件会出现在父文件夹的底部「单独」一栏里
                    hideRealItems(items, if (ref.folderId != 0L) ref.folderId else folderId)
                }
                "选择" -> enterAlbumSelection(ref)
                "还原这个相册的真隐藏内容（${realKeys.size} 项）" -> restoreRealKeys(realKeys)
                "拖拽排序" -> beginAlbumDrag(ref, cell)
            }
        }
    }

    /** 私密里「整个文件夹」设为真隐藏 */
    private fun hideRealFolder(ref: FolderRef) {
        val src = repo.folder(ref.id)?.sourcePath.orEmpty()
        val items = if (src.isNotBlank()) {
            repo.mediaInPath(src, deep = true, limit = 20000, includeVault = true)
        } else {
            repo.folderMedia(ref.id)
        }
        // 内容挂到被隐藏的那个文件夹自己身上，不是当前所在的父层
        hideRealItems(items, ref.id)
    }

    /** 真隐藏的总入口：一键全搬、全还原、体检、说明 */
    private fun showRealHiddenSheet() {
        val all = repo.hiddenItems()
        val realCount = RealVault.count(this)
        val realBytes = RealVault.totalBytes(this)
        val options = arrayListOf(
            "全部设为真隐藏（${all.filterNot { RealVault.sids(this).contains(it.id) }.size} 项）",
            "还原全部真隐藏（$realCount 项 · ${formatSize(realBytes)}）",
            "校验完整性",
            "真隐藏和「对其他应用隐藏」的区别"
        )
        Sheets.showOptions(this, "真隐藏 · 仅本应用可见", options, -1) { index ->
            when (index) {
                0 -> hideRealItems(all.filterNot { RealVault.sids(this).contains(it.id) })
                1 -> restoreRealKeys(RealVault.allKeys(this))
                2 -> verifyReal()
                else -> Sheets.showReport(
                    this, "真隐藏和「对其他应用隐藏」的区别",
                    "「对其他应用隐藏」（.nomedia）：文件还在原来的目录里，只是让系统扫描器跳过它。\n" +
                        "· 系统相册可能还留着旧记录\n" +
                        "· 有存储权限的程序、电脑插线、root 都能直接拿走\n\n" +
                        "「真隐藏」：文件被搬进应用内部私有目录，只有 Luma 能读。\n" +
                        "· 系统相册、微信、QQ、文件管理器、电脑插线全部看不到\n" +
                        "· 文件内容原样搬运，EXIF / 拍摄时间不变\n" +
                        "· 随时可还原，回到原目录、原文件名\n\n" +
                        "代价只有一个：卸载应用会连私有库一起删除。",
                    "知道了"
                ) {}
            }
        }
    }

    private fun verifyReal() {
        lifecycleScope.launch {
            val problems = withContext(Dispatchers.IO) {
                runCatching { RealVault.verify(this@MainActivity) }.getOrDefault(emptyList())
            }
            if (problems.isEmpty()) {
                toast("校验通过：所有真隐藏文件都完整")
            } else {
                Sheets.showReport(
                    this@MainActivity,
                    "校验发现 ${problems.size} 个问题",
                    problems.take(30).joinToString(separator = "\n· ", prefix = "· "),
                    "知道了"
                ) {}
            }
        }
    }

    private fun showVaultAddSheet() {
        val options = listOf("添加相册", "添加照片或视频")
        Sheets.showOptions(this, "添加到私密文件夹", options, -1) { index ->
            if (index == 0) pickAlbumsForVault()
            else startActivityForResult(Intent(this, MediaPickerActivity::class.java), REQ_PICK_MEDIA)
        }
    }

    private fun pickAlbumsForVault() {
        val refs = ArrayList<AlbumRef>()
        val rows = ArrayList<Pair<String, String>>()
        repo.userAlbumRefs().forEach {
            refs.add(it)
            rows.add(it.name to "${it.count} 项")
        }
        repo.bucketAlbums().forEach {
            refs.add(it)
            // 系统相册写清楚它在手机里的真实目录，比笼统标一句「系统相册」有用
            val dir = repo.bucketDirPath(it.key.removePrefix("bucket:").toLongOrNull() ?: 0L)
            rows.add(it.name to if (dir.isBlank()) "${it.count} 项" else "${it.count} 项 · $dir")
        }
        if (refs.isEmpty()) {
            toast("没有可以添加的相册")
            return
        }
        Sheets.showMultiPick(this, "选择要放进私密文件夹的相册", rows) { picked ->
            if (picked.isEmpty()) return@showMultiPick
            repo.batched { picked.forEach { i -> repo.moveToFolder(refs[i], folderId) } }
            afterVaultChange("已移到私密文件夹 ${picked.size} 个相册")
        }
    }

    /** 私密文件夹要先设密码，否则放进去自己也进不来 */
    private fun ensureVaultReady(): Boolean {
        if (repo.vaultConfigured()) return true
        toast("请先打开私密文件夹设置密码")
        return false
    }

    private fun putAlbumIntoVault(ref: AlbumRef) {
        if (!ensureVaultReady()) return
        Sheets.showConfirm(
            this, "移到私密文件夹？",
            "「${ref.name}」会从相册页消失，只在私密文件夹里显示。不会移动或删除设备里的文件。", "移到"
        ) {
            repo.moveToFolder(ref, VAULT_FOLDER_ID)
            afterVaultChange("已移到私密文件夹")
        }
    }

    /** 相册多选：一次把多个相册放进私密文件夹 */
    private fun confirmMoveSelectionToVault() {
        val refs = albumSelectionRefs()
        if (refs.isEmpty()) return
        if (!ensureVaultReady()) return
        Sheets.showConfirm(
            this, "移到私密文件夹？",
            "选中的 ${refs.size} 个相册会从相册页消失，只在私密文件夹里显示。不会删除任何文件。", "移到"
        ) {
            repo.batched { refs.forEach { r -> repo.moveToFolder(r, VAULT_FOLDER_ID) } }
            exitAlbumSelection()
            afterVaultChange("已移到私密文件夹 ${refs.size} 个相册")
        }
    }

    /** 把「私密文件」里的项从私密移除（不删文件） */
    private fun confirmRemoveFromVault() {
        if (selection.isEmpty()) return
        val ids = selection.toList()
        val n = ids.size
        Sheets.showConfirm(
            this, "从私密文件夹移除？",
            "这 $n 项会重新出现在「全部 / 照片 / 视频」里，不会删除文件。", "移除"
        ) {
            repo.removeMediaFromVault(folderId, ids)
            exitSelection()
            afterVaultChange("已从私密文件夹移除 $n 项")
        }
    }

    private fun showVaultSettings() {
        vaultFlowEnter = false
        val bioLabel = if (repo.vault.biometric) "关闭指纹解锁" else "开启指纹解锁"
        // 真实状态要看磁盘：早几个版本清过记录，只看记录会把「其实还藏着」显示成「已关闭」
        val hideOn = Nomedia.enabled(this, vaultDirs())
        val hideLabel = if (hideOn) "关闭 .nomedia 隐藏" else "对其他应用隐藏（.nomedia）"
        /*
         * 「系统相册看不到的 N 项」只在真的有时才出现。
         *
         * 这一项专门解释用户最常撞上的困惑：在系统相册里编辑私密目录里的图片，
         * 编辑结果存回同一个目录，可系统相册里就是找不到——因为那个目录上有
         * .nomedia，系统扫描器不会收新文件。点进去一键关掉隐藏就能全部收回来。
         */
        val diskOnly = if (hideOn) repo.diskOnlyCount() else 0
        val diskLabel = if (diskOnly > 0) "系统相册看不到的 $diskOnly 项 · 处理" else null
        val options = arrayListOf(
            "修改密码",
            if (repo.vault.decoyConfigured) "修改诱饵密码" else "设置诱饵密码",
            bioLabel,
            hideLabel,
            "修复私密相册（从磁盘重建）",
            "修复照片日期（被还原弄乱的）",
            "真隐藏 · 仅本应用可见",
            "锁定私密文件夹"
        )
        if (diskLabel != null) options.add(1, diskLabel)
        // 修复项右侧挂个问号：这功能平时用不到，但数据出问题时又必须找得到，
        // 所以留在原地、把说明放在旁边，而不是删掉
        val repairIndex = options.indexOf("修复私密相册（从磁盘重建）")
        val hints: Map<Int, () -> Unit> =
            if (repairIndex >= 0) mapOf(repairIndex to { showRepairHelp() }) else emptyMap()
        Sheets.showOptions(this, "私密文件夹 · 共 ${repo.hiddenCount()} 项", options, -1, hints) { index ->
            when (options[index]) {
                diskLabel -> showDiskOnlyHelp(diskOnly)
                "修改密码" -> startActivityForResult(
                    Intent(this, VaultAuthActivity::class.java)
                        .putExtra(VaultAuthActivity.EXTRA_MODE, VaultAuthActivity.MODE_CHANGE),
                    REQ_VAULT
                )
                "修改诱饵密码", "设置诱饵密码" -> startActivityForResult(
                    Intent(this, VaultAuthActivity::class.java)
                        .putExtra(VaultAuthActivity.EXTRA_MODE, VaultAuthActivity.MODE_DECOY),
                    REQ_VAULT
                )
                bioLabel -> {
                    val on = !repo.vault.biometric
                    repo.setVaultBiometric(on)
                    toast(if (on) "已开启指纹解锁" else "已关闭指纹解锁")
                }
                hideLabel -> if (hideOn) disableNomedia() else confirmEnableNomedia()
                "修复私密相册（从磁盘重建）" -> Sheets.showConfirm(
                    this, "从磁盘重建私密相册？",
                    "会扫描手机存储里的照片视频，把「只剩一张空卡片」的相册按目录重新装满。\n\n" +
                        "· 只读磁盘，不会删除任何文件\n" +
                        "· 不会删掉已有相册，只会补回内容和名字\n" +
                        "· 实在对不上号的老相册，会按目录名重新建一张，名字取自文件夹名\n" +
                        "· 扫描可能需要几十秒",
                    "开始扫描"
                ) { runAlbumRepair() }
                "修复照片日期（被还原弄乱的）" -> Sheets.showConfirm(
                    this, "修复照片日期？",
                    "有些照片视频从私密文件夹还原之后，日期变成了「今天」。\n\n" +
                        "原因是媒体库的时间字段只存在系统数据库里，文件一搬走那一行就没了，" +
                        "重新收录时系统会按当下时间填。\n\n" +
                        "· 拿文件自身的修改时间回填，这个时间在还原时是刻意保住的\n" +
                        "· 只改「入库时间比文件时间晚一天以上」的坏记录，正常照片不动\n" +
                        "· 不删任何文件，只更新媒体库里的日期字段",
                    "开始修复"
                ) { runDateRepair() }
                "真隐藏 · 仅本应用可见" -> showRealHiddenSheet()
                else -> {
                    folderId = 0L
                    albumKey = null
                    render()
                    toast("私密文件夹已锁定")
                }
            }
        }
    }

    // -------- 方案 A：.nomedia --------

    /**
     * 当前私密内容所在的所有目录（去重排序）。
     * 隐藏 / 关闭隐藏都按这份目录跑——不依赖应用内部记录，记录丢了照样能收尾。
     */
    private fun vaultDirs(): Set<String> {
        val out = java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER)
        for (m in repo.hiddenItems()) {
            val d = Nomedia.absoluteDirOf(m)
            if (!d.isNullOrBlank()) out.add(d)
        }
        /*
         * 只按「条目所在的目录」算是不够的：私密里可以放**整个文件夹**
         * （从搜索页按路径存下来的那种）。它的内容可能还在别的目录里，
         * 或者刚放进来、媒体库还没重新索引，这些目录就漏掉不隐藏了——
         * 表现就是「相册藏起来了，可文件夹里的照片在别的应用里还看得到」。
         * 这里把私密子树里每个按路径绑定的文件夹目录也算进去。
         */
        for (f in repo.folders) {
            if (f.sourcePath.isBlank()) continue
            if (!repo.inVaultTree(f.id)) continue
            Nomedia.absoluteOf(f.sourcePath)?.let { out.add(it) }
        }
        return out.toSet()
    }

    /**
     * 私密内容变动之后的统一收尾。
     *
     * 以前「对别的应用隐藏」只是开启那一刻把当时的目录标一遍：之后新加进来的照片
     * 在别的目录里，没人给它写 .nomedia，看着就像隐藏没生效，得把开关关了再开一次。
     * 现在每次加入 / 移除都顺手对一次账（见 [Nomedia.reconcile]）：
     * 新出现的私密目录补上隐藏，已经搬空的目录把 .nomedia 撤掉。
     *
     * 对账放在后台：写文件、等系统索引都要时间，主界面先照常显示。
     */
    private fun afterVaultChange(note: String? = null) {
        if (note != null) toast(note)
        render()
        val want = vaultDirs()
        lifecycleScope.launch {
            val delta = withContext(Dispatchers.IO) {
                val record = Nomedia.dirs(this@MainActivity)
                when {
                    // 媒体库还没读出来时不要动磁盘：那时 hiddenItems 必然是空的，
                    // 会被误判成「私密文件夹已经空了」，把该隐藏的目录全撤掉
                    repo.items.isEmpty() -> 0 to 0
                    // 私密文件夹空了：还挂着的 .nomedia 只会让那些目录凭空从别的应用里消失。
                    // 判「空」必须看记录，不能看当前索引——索引不全时它总是空的
                    want.isEmpty() && record.isNotEmpty() && repo.vaultLooksEmpty() -> {
                        val r = Nomedia.disableDirs(
                            this@MainActivity, record.map { it.dir }
                        )
                        0 to r.removed
                    }
                    // 隐藏总开关是开的：补齐 / 撤销
                    record.isNotEmpty() -> {
                        val r = Nomedia.reconcile(this@MainActivity, repo.items, want)
                        r.added to r.removed
                    }
                    else -> 0 to 0
                }
            }
            val added = delta.first
            val removed = delta.second
            if (added == 0 && removed == 0) return@launch
            withContext(Dispatchers.IO) { repo.refresh() }
            render()
            toast(
                when {
                    added > 0 && removed > 0 -> "隐藏状态已同步：新增 $added 个目录，撤销 $removed 个"
                    added > 0 -> "已把新增内容所在的 $added 个目录一起隐藏"
                    else -> "已撤销 $removed 个不再需要的隐藏目录"
                }
            )
        }
    }

    private fun confirmEnableNomedia() {
        val hidden = repo.hiddenItems()
        if (hidden.isEmpty()) {
            toast("私密文件夹里还没有内容")
            return
        }
        val dirs = vaultDirs()
        if (dirs.isEmpty()) {
            toast("拿不到这些文件所在目录")
            return
        }
        val shown = dirs.take(6).joinToString("\n") { "· " + Nomedia.displayDir(it) }
        val more = if (dirs.size > 6) "\n· …等 ${dirs.size} 个目录" else ""
        Sheets.showConfirm(
            this, "用 .nomedia 隐藏 ${dirs.size} 个目录？",
            "会往这些目录里放一个 .nomedia 文件：\n$shown$more\n\n" +
                "· 目录里的所有照片视频（不只是私密的）都会从系统相册和别的应用里消失\n" +
                "· 文件本身不会被移动或修改，Luma 仍然能正常浏览\n" +
                "· 别的相册应用如果还显示，把它划掉重开一次（有的应用会缓存旧列表）\n" +
                "· 文件没有被加密，文件管理器、连电脑还能找到\n" +
                "· 卸载应用前，请先回来关掉这个开关",
            "开启隐藏", danger = true
        ) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
                !Environment.isExternalStorageManager()
            ) {
                // Android 11 起不允许往别的目录随意建文件，只能先要「所有文件访问」
                Sheets.showConfirm(
                    this, "需要「所有文件访问」权限",
                    "往相机、下载这些目录里放 .nomedia，必须要有这个权限。点击「去授权」打开系统设置，打开开关后返回即可继续。",
                    "去授权"
                ) {
                    pendingNomediaDirs = dirs
                    try {
                        startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (t: Throwable) {
                        runCatching {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            )
                        }
                    }
                }
                return@showConfirm
            }
            doEnableNomedia(dirs)
        }
    }

    private fun doEnableNomedia(dirs: Set<String>) {
        lifecycleScope.launch {
            val overlay = BusyOverlay.show(
                findViewById(android.R.id.content), "正在对其他应用隐藏"
            )
            busyOverlay = overlay
            val res = try {
                withContext(Dispatchers.IO) {
                    Nomedia.enable(this@MainActivity, repo.items, dirs) { label, done, total ->
                        overlay.update(label, done, total)
                    }
                }
            } finally {
                busyOverlay = null
                overlay.dismiss()
            }
            withContext(Dispatchers.IO) { repo.refresh() }
            render()
            showEnableReport(res)
        }
    }

    /**
     * 隐藏结束后的结果。
     *
     * 这里要分两件事讲，不能混成一句：
     * · **目录标记**——.nomedia 有没有写进去，这是「我做了没有」；
     * · **系统索引**——媒体库里还剩多少条，这是「系统处理完没有」。
     * 以前把两者揉在一起，出现了「上面说还留着 6223 条记录，下面说全部成功」的自相矛盾。
     */
    private fun showEnableReport(r: Nomedia.EnableResult) {
        val sb = StringBuilder()

        // 1) 目录标记：我们这一步的结果
        if (r.failures.isEmpty()) {
            sb.append("① 目录标记：").append(r.okDirs).append(" 个目录全部写入 .nomedia 成功")
        } else {
            sb.append("① 目录标记：成功 ").append(r.okDirs).append(" 个，失败 ")
                .append(r.failures.size).append(" 个")
        }
        if (r.files > 0) {
            sb.append("，登记了 ").append(r.files).append(" 个文件")
        }
        sb.append("\n\n")

        // 2) 系统索引：系统的进度，跟第 ① 步成败无关
        val left = r.indexedAfter
        if (left <= 0) {
            if (r.indexedBefore > 0) {
                sb.append("② 系统索引：这些目录原有的 ").append(r.indexedBefore)
                sb.append(" 条记录已经全部剔除，别的应用看不到它们了。")
            } else {
                sb.append("② 系统索引：这些目录里已经查不到任何记录，别的应用看不到它们了。")
            }
        } else {
            sb.append("② 系统索引：原有 ").append(r.indexedBefore).append(" 条，已剔除 ")
                .append((r.indexedBefore - left).coerceAtLeast(0)).append(" 条，还剩 ")
                .append(left).append(" 条。\n\n")
            sb.append("剩下的这些不是隐藏失败：.nomedia 已经写进目录了，")
            sb.append("是系统媒体库还在后台逐条清理。它按自己的节奏跑，Luma 催不动。\n\n")
            sb.append("怎么办：等十几秒，退出 Luma 再进来点一次这个开关看核对结果；")
            sb.append("或者在系统相册里把它从最近任务划掉重开一次。\n")
            if (r.leftovers.isNotEmpty()) {
                sb.append("\n还留着的目录：\n")
                r.leftovers.entries.take(8).forEach { (d, n) ->
                    sb.append("· ").append(Nomedia.displayDir(d)).append(" —— 还有 ")
                        .append(n).append(" 条\n")
                }
                if (r.leftovers.size > 8) {
                    sb.append("· …还有 ").append(r.leftovers.size - 8).append(" 个目录\n")
                }
            }
        }

        // 3) 失败的目录 + 原因 + 怎么解决
        val failed = r.failures
        if (failed.isNotEmpty()) {
            sb.append("\n\n没成功的目录：\n")
            failed.take(12).forEach { f ->
                sb.append("· ").append(Nomedia.displayDir(f.dir)).append(" —— ").append(f.reason).append("\n")
            }
            if (failed.size > 12) sb.append("· …还有 ").append(failed.size - 12).append(" 个\n")
            if (failed.any { it.fixable }) {
                sb.append("\n怎么解决：这些目录在应用私有区域之外，Android 11 起必须授予「所有文件访问」")
                sb.append("才能往里写文件。点下面「去授权」，在系统设置里打开 Luma 的开关，")
                sb.append("返回后重新开启隐藏即可。")
            }
        }

        val action = if (failed.any { it.fixable }) "去授权" else null
        val title = when {
            failed.isNotEmpty() -> "隐藏完成，${failed.size} 个目录失败"
            left > 0 -> "隐藏已生效，系统索引清理中"
            else -> "隐藏完成"
        }
        Sheets.showReport(this, title, sb.toString().trim(), action) { openAllFilesSettings() }
    }

    private fun disableNomedia() {
        lifecycleScope.launch {
            val dirs = vaultDirs()
            val overlay = BusyOverlay.show(
                findViewById(android.R.id.content), "正在关闭隐藏"
            )
            busyOverlay = overlay
            val r = try {
                withContext(Dispatchers.IO) {
                    val res = Nomedia.disableDirs(this@MainActivity, dirs) { label, done, total ->
                        overlay.update(label, done, total)
                    }
                    repo.refresh()
                    res
                }
            } finally {
                busyOverlay = null
                overlay.dismiss()
            }
            render()
            showDisableReport(r)
        }
    }

    private fun showDisableReport(r: Nomedia.DisableResult) {
        val sb = StringBuilder()
        sb.append("已移除 ").append(r.removed).append(" 个目录的 .nomedia")
        if (r.visible > 0) sb.append("，").append(r.visible).append(" 个文件重新回到系统相册")
        val failed = r.failures
        if (failed.isEmpty()) {
            if (r.removed == 0) sb.append("\n\n这些目录本来就没有 .nomedia，不需要处理。")
            else sb.append("\n\n全部成功，这些目录对外已经恢复正常可见。")
        } else {
            sb.append("\n\n有 ").append(failed.size).append(" 个目录没成功：\n")
            failed.take(12).forEach { f ->
                sb.append("· ").append(Nomedia.displayDir(f.dir)).append(" —— ").append(f.reason).append("\n")
            }
            if (failed.size > 12) sb.append("· …还有 ").append(failed.size - 12).append(" 个\n")
            if (failed.any { it.fixable }) {
                sb.append("\n怎么解决：删除 .nomedia 同样需要「所有文件访问」权限。")
                sb.append("点下面「去授权」打开系统设置，允许 Luma 访问所有文件后，")
                sb.append("返回再点一次「关闭 .nomedia 隐藏」即可。")
            }
        }
        val action = if (failed.any { it.fixable }) "去授权" else null
        Sheets.showReport(
            this,
            if (failed.isEmpty()) "关闭隐藏完成" else "关闭隐藏，${failed.size} 个目录失败",
            sb.toString().trim(),
            action
        ) { openAllFilesSettings() }
    }

    /** 跳到「所有文件访问」授权页（Android 11+ 改写别人目录里的文件需要它） */
    private fun openAllFilesSettings() {
        try {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    /** 点「修复私密相册」右边的小问号时打开的说明 */
    private fun showRepairHelp() {
        val text = StringBuilder()
            .append("它只在一种情况下有用：相册卡片还在，但名字变成「未命名」、点进去一张都没有。\n\n")
            .append("原因通常是反复开关「对其他应用隐藏」之后，系统媒体库把那批文件的索引弄丢了。\n\n")
            .append("它做的事：直接扫描手机存储，按文件夹名把相册重新建出来，再把文件读回来。")
            .append("文件本身不会被移动或修改。\n\n")
            .append("什么时候点它：\n")
            .append("· 相册数量明显比实际少\n")
            .append("· 相册名字变成「未命名」\n")
            .append("· 点进相册是空的，但文件管理器里明明有文件\n\n")
            .append("平时一切正常时点也没有副作用，只是会白扫一遍磁盘（十几秒）。\n\n")
            .append("它不会删除文件、不会删除已有相册、不会上传任何东西。")
            .toString()
        Sheets.showReport(this, "「修复私密相册」是做什么的", text, "开始修复") { runAlbumRepair() }
    }

    /**
     * 「系统相册看不到的 N 项」说明页。
     *
     * 这是「在系统相册里编辑图片，编辑结果再也找不到」的唯一原因：
     * 私密目录里有一个 `.nomedia`，系统扫描器不会给这个目录里**新出现**的文件建索引。
     * 原来的文件因为早就进了索引，所以还在系统相册里显示——新旧行为不一致，
     * 用户就会以为是应用把文件弄丢了。
     */
    private fun showDiskOnlyHelp(count: Int) {
        val text = StringBuilder()
            .append("有 ").append(count).append(" 个文件只有 Luma 能看到，系统相册里找不到它们。\n\n")
            .append("原因：这些目录里有一个 .nomedia 文件（就是「对其他应用隐藏」开关放的）。")
            .append("系统媒体库看到它就不再扫描这个目录，于是：\n")
            .append("· 隐藏之前就已经存在的照片，索引还在，系统相册照样显示\n")
            .append("· 隐藏之后**新出现**的文件不会被收录——你在系统相册里编辑私密图片、")
            .append("编辑结果存回原目录，正好就是这种，所以它凭空「消失」了\n\n")
            .append("关掉隐藏之后，这些文件会重新进系统相册，编辑结果也能正常出现。")
            .append("文件不会移动、不会改名、不会重新编码，Luma 里的相册归属也不变。\n\n")
            .append("代价：这些目录对别的应用恢复可见（本来也已经能看到旧照片了）。\n\n")
            .append("只想自己看得见、不在乎系统相册的话，点「取消」，在这里浏览就行。")
            .toString()
        Sheets.showReport(this, "为什么系统相册里找不到", text, "关闭隐藏并重新收录") {
            disableNomedia()
        }
    }

    /**
     * 从磁盘重建私密相册。
     *
     * 只在用户明确点击时执行，全程只读磁盘 + 只往列表里加数据，
     * 不会删文件，也不会删已有的相册。
     */
    /**
     * 一次性修复：把被还原弄成「今天」的日期改回去。
     *
     * 两步走，都不碰文件本身：
     *  1. [RestoreMeta.apply] —— 账本里记着还原前的精确时间，优先用它；
     *  2. [RestoreMeta.repairFromDisk] —— 账本没有的老账，按文件自身修改时间兜底，
     *     只动「入库时间比文件时间晚一天以上」的坏记录。
     */
    private fun runDateRepair() {
        lifecycleScope.launch {
            toast("正在核对日期…")
            // 私密目录先拿到主线程，扫盘放到 IO
            val dirs = vaultDirs()
            val out = withContext(Dispatchers.IO) {
                runCatching {
                    val byBook = RestoreMeta.apply(this@MainActivity, repo.items)
                    val byIndex = RestoreMeta.repairFromDisk(this@MainActivity, repo.items)
                    // 索引里没有的（.nomedia 目录、刚还原还没重扫的）按目录直接修
                    val byDir = dirs.sumOf { runCatching { RestoreMeta.repairDir(this@MainActivity, it) }.getOrDefault(0) }
                    Triple(byBook, byIndex, byDir)
                }.getOrNull()
            }
            if (out == null) {
                toast("修复失败，可能没有存储权限")
                return@launch
            }
            val (byBook, byIndex, byDir) = out
            repo.refresh()
            render()
            val total = byBook + byIndex + byDir
            val text = if (total == 0) {
                "没发现日期异常的照片视频。\n\n" +
                    "说明媒体库记的时间和文件本身的时间对得上，不用动。"
            } else {
                buildString {
                    append("已修正 ").append(total).append(" 项：\n")
                    if (byBook > 0) append("· ").append(byBook).append(" 项按还原时记下的原始时间改回\n")
                    if (byIndex > 0) append("· ").append(byIndex).append(" 项按索引里的文件时间改回\n")
                    if (byDir > 0) append("· ").append(byDir).append(" 项按文件名里的时间改回\n")
                    append("\n按日期排序刷新一下就能看到。")
                }
            }
            Sheets.showConfirm(this@MainActivity, "日期修复结果", text, "知道了") { }
        }
    }

    private fun runAlbumRepair() {        lifecycleScope.launch {
            toast("正在扫描磁盘…")
            val rep = withContext(Dispatchers.IO) {
                try {
                    val scan = com.luma.gallery.data.DiskIndex.scan()
                    val out = com.luma.gallery.data.AlbumRepair.run(
                        this@MainActivity, repo.items, repo.allBucketTags(), scan
                    )
                    repo.applyRepair(out.extraItems, out.newTags)
                    out.report
                } catch (t: Throwable) {
                    null
                }
            }
            render()
            if (rep == null) {
                toast("扫描失败，可能没有存储读取权限")
                return@launch
            }
            if (rep.hiddenDirList.isEmpty()) {
                Sheets.showConfirm(this@MainActivity, "重建结果", rep.text(), "知道了") { }
            } else {
                // 报告里点名还带着 .nomedia 的目录，并且直接给一个「解除」的出口：
                // 以前只说「还有 3 个」，既不知道是哪几个，也不知道怎么恢复
                Sheets.showConfirmScrollable(
                    this@MainActivity,
                    "重建结果",
                    rep.text(),
                    "解除这 ${rep.hiddenDirList.size} 个目录的隐藏",
                    secondaryLabel = "知道了",
                    onSecondary = { }
                ) {
                    clearHiddenDirs(rep.hiddenDirList)
                }
            }
        }
    }

    /** 按目录解除「对其他应用隐藏」：删掉我们写过的 .nomedia，再重扫一次 */
    private fun clearHiddenDirs(displays: List<String>) {
        val abs = displays.mapNotNull { Nomedia.absoluteOf(it) }.distinct()
        if (abs.isEmpty()) return
        lifecycleScope.launch {
            toast("正在解除隐藏…")
            withContext(Dispatchers.IO) {
                runCatching { Nomedia.disableDirs(this@MainActivity, abs) }
            }
            withContext(Dispatchers.IO) { runCatching { repo.refresh() } }
            render()
            toast("已解除 ${abs.size} 个目录的隐藏")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_VAULT -> if (resultCode == RESULT_OK) {
                val mode = data?.getStringExtra(VaultAuthActivity.EXTRA_RESULT)
                if (vaultFlowEnter) {
                    tab = Tab.ALBUMS
                    albumKey = null
                    folderId = if (mode == VaultAuthActivity.RESULT_DECOY) VAULT_DECOY_FOLDER_ID else VAULT_FOLDER_ID
                    openVaultContent()
                } else {
                    render()
                    toast(if (mode == VaultAuthActivity.RESULT_DECOY) "诱饵密码已更新" else "密码已更新")
                }
            }
            REQ_PICK_MEDIA -> if (resultCode == RESULT_OK) {
                val ids = data?.getLongArrayExtra(MediaPickerActivity.EXTRA_IDS)?.toList().orEmpty()
                if (ids.isNotEmpty()) {
                    repo.addMediaToVault(folderId, ids)
                    afterVaultChange("已移到私密文件夹 ${ids.size} 项")
                }
            }
            REQ_SETTINGS -> {
                // 设置页可能改了默认列数、排序、时间分组
                sortIndex = Settings.defaultSort(this)
                hideTimeGroup = Settings.hideTimeGroup(this)
                if (!spanTouched) spanCount = Settings.gridSpan(this)
                albumSpanCount = Settings.albumSpan(this)
                vaultAlbumSpan = Settings.vaultSpan(this)
                // 别在这里预设网格：当前板块可能还是相册页，
                // 预设成照片网格会让 render() 复用错 lookup。交给 render() 自己建。
                render()
            }
        }
    }

    // -------- 长按拖拽：拖到文件夹上松手 = 移动；原地松手 = 弹出选项 --------

    private fun beginAlbumDrag(ref: AlbumRef, cell: View) {

        dragAlbum = ref
        dragCell = cell
        dragMoved = false
        dragDropFolder = 0L
        cell.parent?.requestDisallowInterceptTouchEvent(true)
        cell.animate().scaleX(1.05f).scaleY(1.05f).alpha(0.5f).setDuration(120).start()
        cell.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)

        val ghost = textView(ref.name, 13f, Palette.TEXT, true)
        ghost.maxLines = 1
        ghost.ellipsize = android.text.TextUtils.TruncateAt.END
        ghost.setPadding(dpf(14f), dpf(11f), dpf(14f), dpf(11f))
        ghost.background = roundedDrawable(0xF2202028.toInt(), dpf(12f), dpf(1f), Palette.ACCENT)
        ghost.elevation = dpf(10f).toFloat()
        ghost.visibility = View.INVISIBLE
        contentArea.addView(ghost, FrameLayout.LayoutParams(-2, -2))
        dragGhost = ghost
    }

    private fun handleAlbumDragTouch(ref: AlbumRef, cell: View, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartRawX = ev.rawX
                dragStartRawY = ev.rawY
                dragMoved = false
            }

            MotionEvent.ACTION_MOVE -> {
                val current = dragAlbum ?: return false
                if (current.key != ref.key) return false
                if (kotlin.math.abs(ev.rawX - dragStartRawX) > dpf(8f) ||
                    kotlin.math.abs(ev.rawY - dragStartRawY) > dpf(8f)
                ) dragMoved = true
                if (!dragMoved) return true
                moveGhost(ev.rawX, ev.rawY)
                highlightFolderUnder(ev.rawX, ev.rawY)
                val loc = IntArray(2)
                recycler.getLocationOnScreen(loc)
                val edge = dpf(72f)
                when {
                    ev.rawY < loc[1] + edge -> recycler.scrollBy(0, -dpf(10f))
                    ev.rawY > loc[1] + recycler.height - edge -> recycler.scrollBy(0, dpf(10f))
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val current = dragAlbum ?: return false
                if (current.key != ref.key) return false
                val moved = dragMoved
                val target = dragDropFolder
                endAlbumDrag()
                if (ev.actionMasked == MotionEvent.ACTION_CANCEL) return true
                when {
                    !moved -> showAlbumMenu(ref)
                    target != 0L -> {
                        repo.moveToFolder(ref, target)
                        val name = repo.folder(target)?.name ?: "文件夹"
                        toast("已移入「$name」")
                        render()
                    }
                    ref.folderId != 0L -> toast("拖到文件夹上再松手才能移动")
                }
                return true
            }
        }
        return false
    }

    private fun moveGhost(rawX: Float, rawY: Float) {
        val ghost = dragGhost ?: return
        val loc = IntArray(2)
        contentArea.getLocationOnScreen(loc)
        if (ghost.visibility != View.VISIBLE) ghost.visibility = View.VISIBLE
        val gw = (if (ghost.width > 0) ghost.width else dpf(90f)).toFloat()
        val gh = (if (ghost.height > 0) ghost.height else dpf(40f)).toFloat()
        ghost.x = rawX - loc[0].toFloat() - gw / 2f
        ghost.y = rawY - loc[1].toFloat() - gh / 2f
    }

    private fun highlightFolderUnder(rawX: Float, rawY: Float) {
        val loc = IntArray(2)
        recycler.getLocationOnScreen(loc)
        val x = rawX - loc[0]
        val y = rawY - loc[1]
        var found = 0L
        if (x >= 0 && x <= recycler.width && y >= 0 && y <= recycler.height) {
            for (i in 0 until recycler.childCount) {
                val child = recycler.getChildAt(i) ?: continue
                if (child === dragCell) continue
                if (x < child.left || x > child.right || y < child.top || y > child.bottom) continue
                val pos = recycler.getChildAdapterPosition(child)
                val folder = albumAdapter.folderAt(pos) ?: continue
                found = folder.id
                break
            }
        }
        if (found != dragDropFolder) {
            dragDropFolder = found
            albumAdapter.highlightFolder(found)
            if (found != 0L) recycler.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    private fun endAlbumDrag() {
        dragAlbum = null
        dragDropFolder = 0L
        dragGhost?.let { g ->
            g.animate().alpha(0f).setDuration(90).withEndAction {
                (g.parent as? ViewGroup)?.removeView(g)
            }.start()
        }
        dragGhost = null
        dragCell?.animate()?.scaleX(1f)?.scaleY(1f)?.alpha(1f)?.setDuration(120)?.start()
        dragCell = null
        albumAdapter.highlightFolder(0L)
    }

    // ---------------------------------------------------------------- 相似项

    private val scanListener: () -> Unit = { runOnUiThread { onScanStateChanged() } }

    /** 扫描结束后是否直接打开列表（点按钮进来的都算） */
    private var pendingOpenDuplicates = false

    /**
     * 主界面右上角的相似项按钮。
     *
     * 有结果就直接进列表——扫一次要遍历整库，用户点这个按钮十有八九是想接着
     * 上次没清完的继续看，每次重扫既慢又像是在「刷新」。真要重扫走
     * 「更多 → 重新扫描相似项」。
     */
    private fun openDuplicates() {
        // 内存里没有就先看磁盘：上一次的结果还留着就直接打开，
        // 不再为了「看一眼」把整库重扫一遍（扫描只走「更多 → 重新扫描相似项」）
        if (DuplicateSession.groups.isEmpty()) {
            val saved = runCatching { DuplicateStore.load(this, repo) }.getOrDefault(emptyList())
            if (saved.isNotEmpty()) DuplicateSession.set(saved)
        }
        if (DuplicateSession.groups.isNotEmpty()) {
            startActivity(Intent(this, DuplicateActivity::class.java))
            return
        }
        startDuplicateScan()
    }

    /** 真正执行扫描：首次没有结果，或用户明确要求重新扫描 */
    private fun startDuplicateScan() {
        // 私密内容不参与相似项排查
        val list = repo.visibleItems
        if (list.isEmpty()) {
            toast("先让相册读取出内容吧")
            return
        }
        if (ScanManager.isRunning) {
            pendingOpenDuplicates = true
            showScanDialog()
            return
        }
        ensureNotificationPermission()
        pendingOpenDuplicates = true
        // 先起前台服务，再开扫描：通知栏立刻有进度，退到后台也不会中断
        ScanService.start(this)
        ScanManager.start(this, list)
        showScanDialog()
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }
    }

    private fun showScanDialog() {
        if (scanDialog?.isShowing != true) {
            scanDialog = ScanDialog(this).also { it.show() }
        }
    }

    /** 通知栏 / 圆环点进来：扫描中看进度，结束了直接进结果列表 */
    private fun handleScanOpen() {
        when (ScanManager.phase) {
            ScanManager.Phase.RUNNING -> {
                pendingOpenDuplicates = true
                showScanDialog()
            }
            ScanManager.Phase.DONE -> openScanResult()
            else -> toast("当前没有扫描任务")
        }
    }

    private fun onScanStateChanged() {
        val running = ScanManager.isRunning
        scanRing.visibility = if (running) View.VISIBLE else View.GONE
        if (running) {
            scanRing.setProgress(ScanManager.percent)
            scanRing.setIndeterminate(ScanManager.total <= 0)
        }
        when (ScanManager.phase) {
            ScanManager.Phase.DONE -> {
                scanDialog?.dismiss()
                scanDialog = null
                if (pendingOpenDuplicates) {
                    pendingOpenDuplicates = false
                    openScanResult()
                }
            }

            ScanManager.Phase.CANCELLED -> {
                scanDialog?.dismiss()
                scanDialog = null
                pendingOpenDuplicates = false
            }

            else -> Unit
        }
    }

    /**
     * 扫描完成 → 把结果交给列表页并直接打开。
     *
     * 以前中间还要弹一层「发现 N 组重复 / 逐一排查」，用户点完按钮、等完进度、
     * 再点一次确认才看到内容，三步变一步。
     */
    private fun openScanResult() {
        val groups = ScanManager.result
        DuplicateSession.set(groups)
        // 落盘：下次重开应用点按钮就能直接看，不必重扫
        DuplicateStore.save(this, groups)
        ScanManager.consume()
        if (groups.isEmpty()) toast("没有发现相似的照片和视频")
        startActivity(Intent(this, DuplicateActivity::class.java))
    }
}
