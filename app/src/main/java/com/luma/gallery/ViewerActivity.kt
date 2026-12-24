package com.luma.gallery

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.luma.gallery.data.VideoDiagnostics
import com.luma.gallery.model.MediaItem
import com.luma.gallery.model.formatDuration
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.GifPlayer
import com.luma.gallery.ui.MediaShare
import com.luma.gallery.ui.Sheets
import com.luma.gallery.ui.TextureVideoView
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.ZoomableImageView
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ViewerActivity : GalleryActivity() {

    private lateinit var pager: ViewPager2
    private lateinit var adapter: ViewerAdapter
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var subText: TextView
    private lateinit var lockButton: FrameLayout
    private lateinit var lockIcon: ImageView

    private var items: MutableList<MediaItem> = mutableListOf()
    private var current = 0
    private var chromeVisible = true

    /** 上锁后：触摸屏幕只会呼出那把锁，不会带回任何播放控件 */
    private var locked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 「看图时屏幕常亮」以前只是个开关，谁也没读它
        if (com.luma.gallery.data.Settings.keepScreenOn(this)) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val ids = intent.getLongArrayExtra("ids")
        current = intent.getIntExtra("pos", 0)
        val folderId = intent.getLongExtra("folderId", 0L)
        items = try {
            if (ids != null && ids.isNotEmpty()) {
                repo.itemsByIds(ids.toList()).toMutableList()
            } else if (folderId != 0L) {
                // 从文件夹里点进来的：范围就是那个文件夹，别退回全局列表
                repo.arrange(
                    repo.folderMedia(folderId),
                    intent.getIntExtra("tab", 0),
                    intent.getIntExtra("sort", 0)
                ).toMutableList()
            } else {
                // 不再把上万个 id 塞进 Intent（可能触发 TransactionTooLarge），
                // 只传筛选条件，由浏览页自己重建同一份列表
                repo.query(
                    intent.getStringExtra("albumKey"),
                    intent.getIntExtra("tab", 0),
                    intent.getIntExtra("sort", 0)
                ).toMutableList()
            }
        } catch (t: Throwable) {
            CrashLogger.record(this, Thread.currentThread().name, t)
            emptyList<MediaItem>().toMutableList()
        }
        if (items.isEmpty()) {
            finish()
            return
        }
        current = current.coerceIn(0, items.size - 1)
        try {
            buildUi()
        } catch (t: Throwable) {
            // 不在用户面前闪退，把现场留下来
            CrashLogger.record(this, Thread.currentThread().name, t)
            CrashLogger.showTrace(this, t.traceText(), "浏览页打开失败")
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        setContentView(root)

        pager = ViewPager2(this)
        pager.orientation = ViewPager2.ORIENTATION_HORIZONTAL
        pager.offscreenPageLimit = 1
        adapter = ViewerAdapter(this, items, onTap = { toggleChrome() }, hostWindow = { window })
        pager.adapter = adapter
        root.addView(pager, FrameLayout.LayoutParams(-1, -1))

        adapter.onZoom = { zoomed -> pager.isUserInputEnabled = !zoomed && !locked }
        adapter.onSwipe = { dir ->
            val target = pager.currentItem + dir
            if (target in items.indices) pager.setCurrentItem(target, true)
        }

        // 顶栏
        topBar = LinearLayout(this)
        topBar.orientation = LinearLayout.VERTICAL
        topBar.background = topGradient()
        topBar.setPadding(dpf(6f), dpf(4f), dpf(6f), dpf(8f))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        // 返回键：20dp 的图标放在 42dp 的触控区里，视觉上偏大，
        // 这里缩到 17dp / 38dp——触控区仍够大，图标和标题的比例更接近原生相册
        val back = iconView(R.drawable.ic_back, 17f, Color.WHITE)
        back.background = rippleBg(Color.TRANSPARENT, dpf(19f), 0x33FFFFFF)
        val backLp = LinearLayout.LayoutParams(dpf(38f), dpf(38f))
        row.addView(back, backLp)
        back.contentDescription = "返回"
        back.setOnClickListener { finish() }

        val titleCol = LinearLayout(this)
        titleCol.orientation = LinearLayout.VERTICAL
        titleCol.setPadding(dpf(8f), 0, 0, 0)
        titleText = textView("", 14.5f, Color.WHITE, true)
        titleText.maxLines = 1
        titleText.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        subText = textView("", 11.5f, 0xB3FFFFFF.toInt())
        subText.setPadding(0, dpf(2f), 0, 0)
        titleCol.addView(titleText)
        titleCol.addView(subText)
        row.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

        // 右上角不再放搜索：看图时几乎不会有人从这里去搜索，
        // 那块位置留给画面，顶栏更干净

        // 「详情」不再放右上角：底栏已经有一个，同一个功能摆两处只会让人犹豫点哪个
        topBar.addView(row, LinearLayout.LayoutParams(-1, -2))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // 底栏
        bottomBar = LinearLayout(this)
        bottomBar.orientation = LinearLayout.HORIZONTAL
        bottomBar.background = bottomGradient()
        bottomBar.setPadding(dpf(10f), dpf(10f), dpf(10f), dpf(10f))
        bottomBar.gravity = Gravity.CENTER
        addBottomAction(bottomBar, R.drawable.ic_album_add, "添加到相册") { pickAlbum() }
        addBottomAction(bottomBar, R.drawable.ic_fit, "编辑") { openEditor() }
        addBottomAction(bottomBar, R.drawable.ic_share, "分享") { shareCurrent() }
        addBottomAction(bottomBar, R.drawable.ic_info, "详情") { showDetails() }
        addBottomAction(bottomBar, R.drawable.ic_delete, "删除") { confirmDelete() }
        root.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // 右侧贴边的锁：沉浸看视频时锁住手势，碰屏幕不会再呼出进度条和播放键
        lockButton = FrameLayout(this)
        lockButton.background = rippleBg(0x73000000, dpf(20f), 0x33FFFFFF)
        lockIcon = iconView(R.drawable.ic_lock, 17f, Color.WHITE)
        lockButton.addView(lockIcon, FrameLayout.LayoutParams(dpf(17f), dpf(17f), Gravity.CENTER))
        val lockLp = FrameLayout.LayoutParams(dpf(38f), dpf(38f), Gravity.END or Gravity.CENTER_VERTICAL)
        lockLp.rightMargin = dpf(3f)
        lockButton.alpha = 0f
        lockButton.isClickable = false
        root.addView(lockButton, lockLp)
        lockButton.setOnClickListener { onLockClicked() }

        adapter.onToggleOrientation = { toggleOrientation() }
        // 上锁之后连翻页也要停掉：屏幕上不该有任何东西因为手滑而变样
        adapter.onLockState = { on -> pager.isUserInputEnabled = !on }

        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                current = position
                updateHeader()
                adapter.setActive(position)
                pager.isUserInputEnabled = !locked
                // 换页后同步一次：锁只属于视频页，图片页不该留着它
                pager.post { applyChrome(chromeVisible) }
                maybePostcardTip()
            }
        })
        updateHeader()
        pager.setCurrentItem(current, false)
        pager.post { adapter.setActive(current) }
        maybePostcardTip()

        installInsets(root) { top, bottom ->
            topBar.setPadding(dpf(6f), top + dpf(4f), dpf(6f), dpf(8f))
            bottomBar.setPadding(dpf(10f), dpf(10f), dpf(10f), bottom + dpf(10f))
        }
    }

    private fun addBottomAction(parent: LinearLayout, iconRes: Int, label: String, click: () -> Unit) {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER
        col.setPadding(0, dpf(6f), 0, dpf(6f))
        col.background = rippleBg(Color.TRANSPARENT, dpf(14f), 0x33FFFFFF)
        val icon = iconView(iconRes, 22f, Color.WHITE)
        col.addView(icon, LinearLayout.LayoutParams(dpf(22f), dpf(22f)))
        val t = textView(label, 11f, 0xCCFFFFFF.toInt())
        val lp = LinearLayout.LayoutParams(-2, -2)
        lp.topMargin = dpf(4f)
        col.addView(t, lp)
        col.setOnClickListener { click() }
        parent.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun topGradient(): GradientDrawable {
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xE6000000.toInt(), 0x00000000))
    }

    private fun bottomGradient(): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(0xE6000000.toInt(), 0x00000000)
        )
    }

    private fun updateHeader() {
        val item = items.getOrNull(current) ?: return
        titleText.text = item.name
        val kind = when {
            item.isVideo -> "视频 ${item.durationText}"
            item.isGif -> "动图"
            else -> item.resolution
        }
        subText.text = "${current + 1} / ${items.size}  ·  $kind"
    }

    private var postcardTipPosted = false

    /**
     * 第一次打开照片时讲一次「长按可以做明信片」。
     *
     * 这是 Luma 独有的功能，普通相册的长按不是删就是多选，不讲没人会去试。
     * 只在照片页弹（视频页会盖在播放画面上），并且一辈子只弹一次。
     */
    private fun maybePostcardTip() {
        if (postcardTipPosted) return
        val m = items.getOrNull(current) ?: return
        if (m.isVideo) return
        if (!com.luma.gallery.data.Tips.shouldShow(this, com.luma.gallery.data.Tips.POSTCARD)) return
        postcardTipPosted = true
        window.decorView.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val now = items.getOrNull(current)
            if (now == null || now.isVideo) return@postDelayed
            com.luma.gallery.data.Tips.mark(this, com.luma.gallery.data.Tips.POSTCARD)
            Sheets.showMessage(
                this, R.drawable.ic_image, "照片可以做成明信片",
                "在照片上长按，就能把它做成一张能翻面的明信片：" +
                    "正面是照片，背面可以写备注、换样式，也能直接分享出去。",
                "知道了"
            )
        }, 680)
    }

    /**
     * 点一下画面：在「全屏沉浸」和「带控件的普通模式」之间切换。
     *
     * 清屏必须清干净——上下栏、这一页的播放按钮、进度条、锁图标全都要走，
     * 系统状态栏和导航栏也一起收起来。只把上下栏淡掉、中间还留着播放键，
     * 那叫「半清屏」，看视频时非常碍眼。
     */
    private fun toggleChrome() {
        if (locked) {
            // 上锁之后，触摸只负责把这把锁请回来，其它控件一个都不许出现
            revealLock()
            return
        }
        chromeVisible = !chromeVisible
        applyChrome(chromeVisible)
    }

    private fun applyChrome(visible: Boolean) {
        val target = if (visible) 1f else 0f
        topBar.animate().alpha(target).translationY(if (visible) 0f else -dpf(20f).toFloat()).setDuration(180).start()
        bottomBar.animate().alpha(target).translationY(if (visible) 0f else dpf(20f).toFloat()).setDuration(180).start()
        adapter.setChromeVisible(visible)

        // 锁只出现在视频上：图片页没有需要「防止误触呼出控件」的场景
        val wantLock = visible && items.getOrNull(current)?.isVideo == true
        lockButton.isClickable = wantLock
        lockButton.animate().alpha(if (wantLock) 0.8f else 0f).setDuration(180).start()

        setSystemBarsVisible(visible)
    }

    /** 上锁后触摸屏幕：只让锁重新出现 */
    private fun revealLock() {
        if (lockButton.alpha > 0.5f) return
        lockButton.isClickable = true
        lockButton.animate().alpha(0.8f).setDuration(160).start()
        lockIcon.setImageResource(R.drawable.ic_lock)
    }

    private fun onLockClicked() {
        if (locked) {
            locked = false
            chromeVisible = true
            adapter.setLocked(false)
            applyChrome(true)
            toastLike("已解锁")
        } else {
            locked = true
            chromeVisible = false
            adapter.setLocked(true)
            applyChrome(false)
            toastLike("已锁定，点击屏幕右侧的锁解锁")
        }
    }

    /** 横竖屏切换：靠按钮手动转，而不是让传感器猜 */
    private fun toggleOrientation() {
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (land) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        // 转向后重新按新尺寸算一次，避免视频还按旧比例摆
        pager.post { adapter.setChromeVisible(chromeVisible) }
    }

    private fun setSystemBarsVisible(visible: Boolean) {
        val c = runCatching {
            WindowCompat.getInsetsController(window, window.decorView)
        }.getOrNull() ?: return
        c.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (visible) c.show(WindowInsetsCompat.Type.systemBars())
        else c.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun toastLike(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun showDetails() {
        val item = items.getOrNull(current) ?: return
        val names = repo.albumIdsOf(item.id).mapNotNull { id ->
            repo.userAlbums.firstOrNull { it.id == id }?.name
        }
        Sheets.showDetails(this, item, names)
    }

    private fun pickAlbum() {
        val item = items.getOrNull(current) ?: return
        Sheets.showAlbumPicker(this, repo, listOf(item.id), onChanged = {
            toast("已添加到相册 · 原图仅保存一份")
        })
    }

    private fun openEditor() {
        val item = items.getOrNull(current) ?: return
        val intent = if (item.isVideo) VideoEditorActivity.intent(this, item)
        else ImageEditorActivity.intent(this, item)
        startActivityForResult(intent, REQ_EDITOR)
    }

    private fun shareCurrent() {
        val item = items.getOrNull(current) ?: return
        MediaShare.share(this, listOf(item))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_EDITOR && resultCode == RESULT_OK) {
            // 编辑产物已经写进相册。刷新放到后台队列里跑：
            // 这一步可能要扫几秒，不能让用户看着一张空白的浏览页等。
            repo.refreshSoon()
        }
    }

    private fun confirmDelete() {
        val item = items.getOrNull(current) ?: return
        Sheets.showConfirm(this, "删除这个文件？", "删除后无法恢复，相册中的引用也会一并移除。", "删除", danger = true) {
            deleteMedia(listOf(item)) { deleted ->
                if (deleted > 0) {
                    items.removeAt(current)
                    if (items.isEmpty()) {
                        finish()
                    } else {
                        current = current.coerceAtMost(items.size - 1)
                        adapter.submit(items)
                        pager.setCurrentItem(current, false)
                        updateHeader()
                        toast("已删除")
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (::adapter.isInitialized) adapter.pauseAll()
    }

    override fun onResume() {
        super.onResume()
        // 从明信片页写完备注回来：角标要立刻出现，不能等下一次进出页面
        if (::adapter.isInitialized) {
            adapter.refreshBadges()
            // 后台回来时动图是停住的，这里只把「当前这一页」重新拉起来
            adapter.setActive(current)
        }
    }

    companion object {
        private const val REQ_EDITOR = 9010
    }
}

/** 适配器：每页一张图片或一个视频 */
class ViewerAdapter(
    private val ctx: Context,
    items: List<MediaItem>,
    private val onTap: () -> Unit,
    private val hostWindow: (() -> Window?)? = null
) : RecyclerView.Adapter<ViewerAdapter.Holder>() {

    private val data = ArrayList<MediaItem>(items)
    private val alive = HashMap<Int, MediaPageView>()
    var onZoom: ((Boolean) -> Unit)? = null
    var onSwipe: ((Int) -> Unit)? = null
    var onToggleOrientation: (() -> Unit)? = null
    var onLockState: ((Boolean) -> Unit)? = null

    /** 上锁状态要传到每一页：锁住的不是「控件显不显示」，而是「手势完全不响应」 */
    private var locked = false

    fun setLocked(on: Boolean) {
        if (locked == on) return
        locked = on
        alive.values.forEach { it.setLocked(on) }
        onLockState?.invoke(on)
    }

    /** 上层切沉浸时，把每一页自己的播放控件一起收起来 */
    fun setChromeVisible(visible: Boolean) {
        chromeOn = visible
        alive.values.forEach { it.setChrome(visible) }
    }

    private var chromeOn = true

    fun submit(newItems: List<MediaItem>) {
        data.clear()
        data.addAll(newItems)
        notifyDataSetChanged()
    }

    /** 从明信片页回来：每一页重新判断一下有没有备注 */
    fun refreshBadges() {
        alive.values.forEach { runCatching { it.refreshNoteBadge() } }
    }

    fun setActive(position: Int) {
        for ((index, page) in alive) {
            if (index != position) page.pause() else page.resume()
        }
    }

    fun pauseAll() {
        alive.values.forEach { it.pause() }
    }

    override fun getItemCount(): Int = data.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val page = MediaPageView(ctx)
        // ViewPager2 强制要求页面 LayoutParams 是 MATCH_PARENT，
        // 代码 new 出来的 View 默认是 WRAP_CONTENT，会直接抛
        // IllegalStateException: Pages must fill the whole ViewPager2
        page.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        page.onZoomChanged = { zoomed -> onZoom?.invoke(zoomed) }
        page.onTap = onTap
        page.onToggleOrientation = { onToggleOrientation?.invoke() }
        page.hostWindowProvider = hostWindow
        // 横向手势没被 ViewPager2 接管时（视频页常见），由页面自己请求翻页
        page.onSwipe = { dir -> onSwipe?.invoke(dir) }
        return Holder(page)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = data[position]
        holder.page.bind(item, position)
        if (position == 0) holder.page.preload(data.getOrNull(1))
    }

    override fun onViewAttachedToWindow(holder: Holder) {
        alive[holder.bindingAdapterPosition] = holder.page
        // 新页面进场时跟上当前的沉浸状态，否则清屏状态下翻页会突然冒出一条进度条
        holder.page.setChrome(chromeOn)
        holder.page.setLocked(locked)
    }

    override fun onViewDetachedFromWindow(holder: Holder) {
        alive.remove(holder.bindingAdapterPosition)
        holder.page.pause()
    }

    override fun onViewRecycled(holder: Holder) {
        holder.page.release()
        super.onViewRecycled(holder)
    }

    class Holder(val page: MediaPageView) : RecyclerView.ViewHolder(page)
}

/** 单页：图片可双指缩放，视频带进度条 + 播放按钮，上下滑动调亮度/音量 */
class MediaPageView(context: Context) : FrameLayout(context) {

    private val zoom: ZoomableImageView
    private val spinner: ProgressBar
    private val playButton: FrameLayout
    private val playIcon: ImageView
    private val controlBar: LinearLayout
    private val ctrlPlay: ImageView
    private val seekBar: SeekBar
    private val posText: TextView
    private val durText: TextView
    /** 播放条上的静音按钮（喇叭图标，静音时变淡） */
    private lateinit var muteIcon: ImageView
    private val hud: LinearLayout
    private val hudIcon: ImageView
    private val hudText: TextView
    /** 有备注的图片，右下角挂一个「备注」角标，点了直接翻到明信片背面 */
    private val noteBadge: TextView
    private var hasNote = false

    private var video: TextureVideoView? = null
    private var item: MediaItem? = null

    // 视频缩放（视频页没有可用的子 View，缩放由页面自己接管）
    private var videoZoom = 1f
    private var videoPanX = 0f
    private var videoPanY = 0f
    private var panStartX = 0f
    private var panStartY = 0f
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    /** 「播放后才能放大」这条提示一条视频只弹一次，别每次捏合都烦人 */
    private var zoomHinted = false
    private val singleTapRunnable = Runnable { onTap?.invoke() }

    /**
     * 视频能不能缩放。
     *
     * 以前任何状态下都能捏合、双击，而缩略图和视频画面是**两个 View 各转一次**：
     * 视频控件要等 onPrepared 拿到真实宽高之后才会被重新量成视频比例
     * （`aspectFit`），在那之前它的尺寸是整屏。此时缩放用的 pivot 和平移范围
     * 都是按整屏算的，一点播放、控件按视频比例重新布局，同一个 translation
     * 落到更小的框上，画面就跑到另一个位置——正是「先放大再播放，位置错位」。
     *
     * 现在只有画面真的在显示时才允许缩放：播放中，或者暂停在中间某一帧
     * （此时视频 View 已经可见、比例已经确定）。停在封面缩略图上时一律不动。
     */
    private fun videoZoomAllowed(): Boolean =
        item?.isVideo == true && (playing || video?.visibility == View.VISIBLE)

    /** 想缩但还没开播：给一次提示，说明不是坏了 */
    private fun hintZoomAfterPlay() {
        if (zoomHinted || item?.isVideo != true || playing) return
        zoomHinted = true
        toastLike("播放后才能放大画面")
    }

    private val videoScale = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (!videoZoomAllowed()) {
                    hintZoomAfterPlay()
                    return false
                }
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!videoZoomAllowed()) return false
                val target = (videoZoom * detector.scaleFactor).coerceIn(1f, 5f)
                zoomVideoAround(target, detector.focusX, detector.focusY)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                if (videoZoom < 1.02f) {
                    videoZoom = 1f
                    videoPanX = 0f
                    videoPanY = 0f
                    applyVideoZoom()
                }
            }
        }
    )
    private var playing = false
    private var seeking = false
    private var isZoomed = false
    private var prepared = false

    /** 静音状态：初始值来自设置，播放条上的喇叭按钮可以随时改 */
    private var muted = com.luma.gallery.data.Settings.videoMuted(context)

    /**
     * 上层的沉浸状态。false 时本页不显示任何播放控件（播放按钮、进度条都不出现），
     * 这样「点一下空白处清屏」才能真的清干净，而不是只把上下栏淡掉、
     * 中间还剩一个播放键和一条进度条。
     */
    private var chromeOn = true

    /** 上层切换沉浸模式时调用 */
    fun setChrome(on: Boolean) {
        chromeOn = on
        syncChrome()
        refreshNoteBadge()
    }

    /**
     * 上锁。
     *
     * 以前只做到「不显示控件」，手势链路原封不动：双击照样放大、上下滑照样改
     * 亮度和音量、左右滑照样翻页。锁屏的意义是「看完这段之前别动画面」，
     * 所以这里直接把整页的手势关掉——只留「轻点一下把锁请出来」这一件事。
     */
    private var locked = false

    fun setLocked(on: Boolean) {
        if (locked == on) return
        locked = on
        if (on) {
            // 锁上时如果画面是放大状态，先回到原样，免得一进来就是歪的
            resetVideoZoom()
            zoom.resetZoom(false)
            hud.visibility = View.GONE
            gestureMode = 0
            swipeHorizontal = false
            handler.removeCallbacks(singleTapRunnable)
            lastTapAt = 0L
        }
        refreshNoteBadge()
    }

    /** 重新判断这一页有没有备注（从明信片页回来时调） */
    fun refreshNoteBadge() {
        val m = item ?: return
        hasNote = !m.isVideo && com.luma.gallery.data.PostcardStore.has(context, m.id)
        setNoteBadge(hasNote)
    }

    private fun setNoteBadge(on: Boolean) {
        noteBadge.visibility = if (on && chromeOn && !locked) View.VISIBLE else View.GONE
    }

    private fun openPostcard(back: Boolean) {
        val m = item ?: return
        if (m.isVideo) return
        val why = PostcardActivity.rejectReason(m)
        if (why != null) {
            android.widget.Toast.makeText(context, why, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val act = context as? android.app.Activity ?: return
        runCatching {
            act.startActivity(PostcardActivity.intent(context, m.id, back))
        }
    }

    private fun syncChrome() {
        if (item?.isVideo != true) return
        setBarVisible(prepared)
        setPlayVisible(!playing)
    }

    private fun setPlayVisible(want: Boolean) {
        playButton.visibility = if (want && chromeOn) View.VISIBLE else View.GONE
    }

    private fun setBarVisible(want: Boolean) {
        controlBar.visibility = if (want && chromeOn) View.VISIBLE else View.GONE
    }

    var onZoomChanged: ((Boolean) -> Unit)? = null
    var onTap: (() -> Unit)? = null
    var onToggleOrientation: (() -> Unit)? = null
    var hostWindowProvider: (() -> Window?)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            if (playing) handler.postDelayed(this, 300)
        }
    }

    // -------- 上下滑动手势（左亮度 / 右音量） --------
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var gestureMode = 0          // 0=未开始 1=亮度 2=音量
    private var startValue = 0f
    private var startVolumeIndex = 0
    private var tapDownX = 0f
    private var tapDownY = 0f
    private var tapDownTime = 0L
    private var swipeHorizontal = false

    /** 左右横滑回调：+1 下一个，-1 上一个 */
    var onSwipe: ((Int) -> Unit)? = null

    private lateinit var hudTrack: FrameLayout
    private lateinit var hudFill: View
    private lateinit var superHint: TextView

    private fun dpf(v: Float): Int = context.dpf(v)

    /** 「超清预览」提示：淡入 → 停 1.4 秒 → 淡出，不挡任何操作 */
    private fun showSuperHint() {
        if (!::superHint.isInitialized) return
        superHint.animate().cancel()
        superHint.visibility = View.VISIBLE
        superHint.animate().alpha(1f).setDuration(150).withEndAction {
            superHint.postDelayed({
                if (!::superHint.isInitialized) return@postDelayed
                superHint.animate().alpha(0f).setDuration(280).withEndAction {
                    if (::superHint.isInitialized) superHint.visibility = View.GONE
                }.start()
            }, 1400)
        }.start()
    }

    init {
        setBackgroundColor(Color.BLACK)
        zoom = ZoomableImageView(context)
        addView(zoom, LayoutParams(-1, -1))
        zoom.onZoomStateChanged = { z ->
            isZoomed = z
            onZoomChanged?.invoke(z)
        }
        zoom.onTap = { onTap?.invoke() }
        // 放大到需要真细节时，右上角飘一行小字（和系统相册的「超清预览」一个意思）
        zoom.onSuperDetail = { showSuperHint() }

        spinner = ProgressBar(context)
        addView(spinner, LayoutParams(dpf(34f), dpf(34f), Gravity.CENTER))

        superHint = TextView(context).apply {
            text = "超清预览"
            setTextColor(0xFFF2EFFA.toInt())
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dpf(13f), dpf(6f), dpf(13f), dpf(6f))
            background = roundedDrawable(0xB3000000.toInt(), dpf(99f), dpf(1f), 0x33FFFFFF)
            alpha = 0f
            visibility = View.GONE
        }
        val shlp = LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        shlp.topMargin = dpf(26f)
        addView(superHint, shlp)

        playIcon = ImageView(context)
        playIcon.setImageResource(R.drawable.ic_play)
        playIcon.setColorFilter(Color.WHITE)
        playButton = FrameLayout(context)
        playButton.background = roundedDrawable(0x66000000, dpf(99f), dpf(1.2f), 0x66FFFFFF)
        playButton.addView(playIcon, FrameLayout.LayoutParams(dpf(24f), dpf(24f), Gravity.CENTER))
        playButton.visibility = View.GONE
        addView(playButton, LayoutParams(dpf(64f), dpf(64f), Gravity.CENTER))
        playButton.setOnClickListener { togglePlay() }

        noteBadge = TextView(context).apply {
            text = "备注"
            setTextColor(Color.WHITE)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dpf(11f), dpf(5f), dpf(11f), dpf(5f))
            background = roundedDrawable(0xB37C5CFF.toInt(), dpf(99f))
            visibility = View.GONE
        }
        val nlp = LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM)
        nlp.rightMargin = dpf(16f)
        nlp.bottomMargin = dpf(96f)
        addView(noteBadge, nlp)
        noteBadge.setOnClickListener { openPostcard(true) }

        // 长按照片 = 做成明信片
        zoom.onLongPress = {
            val m = item
            if (m != null && !m.isVideo) {
                val why = PostcardActivity.rejectReason(m)
                if (why != null) {
                    android.widget.Toast.makeText(context, why, android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    openPostcard(false)
                }
            }
        }

        // 视频控制条：播放/暂停 + 时间 + 可拖动进度条
        controlBar = LinearLayout(context)
        controlBar.orientation = LinearLayout.HORIZONTAL
        controlBar.gravity = Gravity.CENTER_VERTICAL
        controlBar.setPadding(dpf(10f), dpf(7f), dpf(12f), dpf(7f))
        controlBar.background = roundedDrawable(0xB3000000.toInt(), dpf(14f))
        controlBar.visibility = View.GONE

        val ctrlWrap = FrameLayout(context)
        ctrlWrap.background = context.rippleBg(Color.TRANSPARENT, dpf(99f), 0x33FFFFFF)
        ctrlPlay = ImageView(context)
        ctrlPlay.setImageResource(R.drawable.ic_play)
        ctrlPlay.setColorFilter(Color.WHITE)
        ctrlWrap.addView(ctrlPlay, FrameLayout.LayoutParams(dpf(16f), dpf(16f), Gravity.CENTER))
        ctrlWrap.setOnClickListener { togglePlay() }
        controlBar.addView(ctrlWrap, LinearLayout.LayoutParams(dpf(32f), dpf(32f)))

        posText = context.textView("0:00", 11f, 0xCCFFFFFF.toInt(), true)
        controlBar.addView(posText, LinearLayout.LayoutParams(-2, -2).also { it.leftMargin = dpf(6f) })

        seekBar = SeekBar(context)
        seekBar.max = 1000
        seekBar.progress = 0
        seekBar.progressTintList = android.content.res.ColorStateList.valueOf(Palette.ACCENT)
        seekBar.thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        seekBar.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x4DFFFFFF)
        seekBar.splitTrack = false
        controlBar.addView(
            seekBar,
            LinearLayout.LayoutParams(0, dpf(30f), 1f).also { it.leftMargin = dpf(4f); it.rightMargin = dpf(4f) }
        )

        durText = context.textView("0:00", 11f, 0x99FFFFFF.toInt())
        controlBar.addView(durText, LinearLayout.LayoutParams(-2, -2).also { it.rightMargin = dpf(8f) })

        // 静音开关：设置里选「默认静音」时这里就是已静音状态，点一下开声音。
        // 以前设置里写着「右上角可随时开声音」，但整个播放页根本没有这个入口。
        val muteBtn = FrameLayout(context)
        muteBtn.background = context.rippleBg(Color.TRANSPARENT, dpf(99f), 0x33FFFFFF)
        muteIcon = context.iconView(R.drawable.ic_volume, 16f, Color.WHITE)
        muteBtn.addView(muteIcon, FrameLayout.LayoutParams(dpf(16f), dpf(16f), Gravity.CENTER))
        muteBtn.setOnClickListener {
            muted = !muted
            video?.muted = muted
            applyMuteIcon()
        }
        controlBar.addView(muteBtn, LinearLayout.LayoutParams(dpf(32f), dpf(32f)).also {
            it.rightMargin = dpf(2f)
        })
        applyMuteIcon()

        val orientBtn = FrameLayout(context)
        orientBtn.background = context.rippleBg(Color.TRANSPARENT, dpf(99f), 0x33FFFFFF)
        val orientIcon = context.iconView(R.drawable.ic_orient, 16f, Color.WHITE)
        orientBtn.addView(orientIcon, FrameLayout.LayoutParams(dpf(16f), dpf(16f), Gravity.CENTER))
        // 以前这里是个「双指缩放 / 双击可放大」的提示按钮——功能本身一直在，
        // 提示却占着右下角最顺手的位置。现在换成横竖屏切换。
        // 双指缩放和双击缩放都没动，只是不再需要一个专门的说明按钮。
        orientBtn.setOnClickListener { onToggleOrientation?.invoke() }
        controlBar.addView(orientBtn, LinearLayout.LayoutParams(dpf(32f), dpf(32f)))

        addView(controlBar, LayoutParams(-1, -2, Gravity.BOTTOM).also {
            it.leftMargin = dpf(10f)
            it.rightMargin = dpf(10f)
            it.bottomMargin = dpf(96f)
        })

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) posText.text = formatDuration(progress.toLong())
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                seeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                seeking = false
                val vv = video ?: return
                if (sb == null) return
                runCatching { vv.seekTo(sb.progress) }
                // 暂停状态下拖动进度条也要看到对应画面
                if (!playing) {
                    vv.visibility = View.VISIBLE
                    zoom.animate().alpha(0f).setDuration(120).start()
                }
            }
        })

        // 亮度 / 音量提示（图标 + 数值 + 进度条）
        hud = LinearLayout(context)
        hud.orientation = LinearLayout.VERTICAL
        hud.gravity = Gravity.CENTER
        hud.isClickable = false
        hud.isFocusable = false
        hud.setPadding(dpf(22f), dpf(16f), dpf(22f), dpf(18f))
        hud.background = roundedDrawable(0xE614141A.toInt(), dpf(20f), dpf(1f), 0x26FFFFFF)
        hud.elevation = dpf(8f).toFloat()

        hudIcon = ImageView(context)
        hudIcon.setColorFilter(Color.WHITE)
        hud.addView(hudIcon, LinearLayout.LayoutParams(dpf(26f), dpf(26f)).also {
            it.gravity = Gravity.CENTER_HORIZONTAL
        })

        hudText = context.textView("", 12.5f, 0xE6FFFFFF.toInt(), true)
        hudText.gravity = Gravity.CENTER
        hud.addView(hudText, LinearLayout.LayoutParams(-2, -2).also {
            it.topMargin = dpf(8f)
            it.gravity = Gravity.CENTER_HORIZONTAL
        })

        hudTrack = FrameLayout(context)
        hudTrack.background = roundedDrawable(0x33FFFFFF, dpf(99f))
        hudFill = View(context)
        hudFill.background = roundedDrawable(Color.WHITE, dpf(99f))
        hudTrack.addView(hudFill, FrameLayout.LayoutParams(0, -1))
        hud.addView(hudTrack, LinearLayout.LayoutParams(dpf(122f), dpf(4f)).also {
            it.topMargin = dpf(10f)
            it.gravity = Gravity.CENTER_HORIZONTAL
        })

        hud.visibility = View.GONE
        addView(hud, LayoutParams(-2, -2, Gravity.CENTER))
    }

    fun bind(media: MediaItem, position: Int) {
        if (item?.id == media.id) return
        item = media
        // 换了一条媒体，错误报告的「只报一次」计数要复位
        errorReportFor = 0L
        zoomHinted = false
        releaseVideo()
        spinner.visibility = View.VISIBLE
        zoom.visibility = View.VISIBLE
        zoom.resetZoom(false)
        resetVideoZoom()
        GifPlayer.stop(zoom.drawable)
        zoom.setImageDrawable(null)
        zoom.alpha = 1f
        setPlayVisible(false)
        setBarVisible(false)
        prepared = false
        // 视频页不需要图片的区域解码，清掉免得上一页的细节层还挂在这里
        zoom.setRegionSource(null)
        // 这一页有没有「备注」角标，换页时立刻判定，不等 chrome 同步
        refreshNoteBadge()

        if (media.isVideo) {
            zoom.isEnabled = false
            // 关键：先把视频的代表帧铺上，VideoView 在真正播放前保持不可见，
            // 否则 SurfaceView 会先盖一层纯黑，用户必须点播放才能看到画面。
            zoom.setImageDrawable(null)
            // 视频代表帧不需要原图尺寸，1280 足够铺满屏幕还省内存
            ThumbLoader.requestFull(media, min(targetMaxDim(), 1280)) { bmp ->
                if (item?.id != media.id) return@requestFull
                spinner.visibility = View.GONE
                runCatching {
                    if (bmp != null) zoom.setImageBitmap(bmp)
                    else zoom.setImageResource(R.drawable.ic_video)
                }
            }
            // 控件在拿到时长之前就该在：显示「--:--」，避免看起来像一张静态图
            setBarVisible(true)
            setPlayVisible(true)
            posText.text = "0:00"
            durText.text = "--:--"
            setupVideo(media)
            // 兜底：个别机型 onPrepared 迟到或不回调，1.2 秒后强制补上控件
            handler.removeCallbacks(ensureControls)
            handler.postDelayed(ensureControls, 1200)
            setNoteBadge(false)
        } else {
            zoom.isEnabled = true
            /*
             * 动图单独走一条出口。
             *
             * 底图那条链路解出来只有一帧，GIF 打开后就停在第一张；这里换成
             * 会逐帧重绘的 Drawable，缩放 / 双击 / 拖动仍然由 ZoomableImageView
             * 用同一套 imageMatrix 处理，手感与普通照片完全一致。
             * 同时把细节层关掉：BitmapRegionDecoder 不支持 GIF，开着只会空跑。
             */
            if (media.isGif) {
                zoom.setRegionSource(null)
                GifPlayer.load(media) { d ->
                    if (item?.id != media.id) {
                        GifPlayer.stop(d)
                        return@load
                    }
                    spinner.visibility = View.GONE
                    if (d != null) {
                        runCatching {
                            zoom.setImageDrawable(d)
                            GifPlayer.start(d)
                        }.onFailure {
                            // 动画 Drawable 个别机型会拒绝上屏，退回静态首帧
                            GifPlayer.stop(d)
                            fallbackStill(media)
                        }
                    } else {
                        fallbackStill(media)
                    }
                }
                // 动图同样可以写备注，角标沿用 bind 开头那次判定，不要在这里清掉
                return
            }
            /*
             * 原图信息**立刻**挂上，不等底图解完。
             *
             * 细节层现在是按视口分块的：只要知道原图有多大、怎么打开流，
             * 放大时就能一块块解出真正的清晰细节。底图解码慢一点、甚至失败，
             * 都不影响「放大看清楚」这件事——这正是超大图以前最难受的地方。
             */
            val rw = media.width
            val rh = media.height
            if (rw > 0 && rh > 0) {
                zoom.setRegionSource(regionSourceOf(media, rw, rh))
            }
            ThumbLoader.requestFull(media, targetMaxDim()) { bmp ->
                if (item?.id != media.id) return@requestFull
                spinner.visibility = View.GONE
                // 超大图 occasionally 会在纹理上传阶段抛错，兜住避免整个应用退出
                runCatching {
                    if (bmp != null) zoom.setImageBitmap(bmp)
                    else zoom.setImageResource(R.drawable.ic_image)
                }.onFailure {
                    CrashLogger.record(context, Thread.currentThread().name, it)
                    runCatching { zoom.setImageResource(R.drawable.ic_image) }
                }
                // MediaStore 的宽高不靠谱时（部分带 EXIF 旋转的照片是反的），
                // 用实际解出来的底图比例兜底；真正的尺寸以解码器报的为准，
                // ZoomableImageView 内部会自动纠正一次。
                if (bmp != null && (rw <= 0 || rh <= 0)) {
                    zoom.setRegionSource(regionSourceOf(media, bmp.width, bmp.height))
                }
            }
        }
    }

    /** 动图放不出来时的保底：退回首帧静图，至少不是一片黑 */
    private fun fallbackStill(media: MediaItem) {
        ThumbLoader.requestFull(media, targetMaxDim()) { bmp ->
            if (item?.id != media.id) return@requestFull
            spinner.visibility = View.GONE
            runCatching {
                if (bmp != null) zoom.setImageBitmap(bmp)
                else zoom.setImageResource(R.drawable.ic_image)
            }.onFailure {
                CrashLogger.record(context, Thread.currentThread().name, it)
                runCatching { zoom.setImageResource(R.drawable.ic_image) }
            }
        }
    }

    private fun regionSourceOf(
        media: MediaItem,
        w: Int,
        h: Int
    ): ZoomableImageView.RegionSource = ZoomableImageView.RegionSource(
        width = w,
        height = h,
        open = { runCatching { ThumbLoader.openStream(media) }.getOrNull() }
    )

    /** onPrepared 不回调时的保底：只要还在这一页，控制条和播放键必须在 */
    private val ensureControls = Runnable {
        if (item?.isVideo != true) return@Runnable
        spinner.visibility = View.GONE
        syncChrome()
    }

    /**
     * 解码目标尺寸：跟屏幕同量级即可，超过 2048 只会白白吃掉内存
     * （单张 4000×3000 的 ARGB_8888 就要 48MB，多页并存容易 OOM）
     */
    private fun targetMaxDim(): Int {
        val dm = resources.displayMetrics
        val screenLong = max(dm.widthPixels, dm.heightPixels)
        // 只解到屏幕大小的话，双指放到 3 倍以上就全是放大的马赛克。
        // 这里按可用内存给上限：老机器 2048，主流机器 4096，配合降采样重试不会爆内存。
        val heapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        val cap = when {
            heapMb >= 384 -> 4096
            heapMb >= 256 -> 3072
            else -> 2048
        }
        return screenLong.coerceIn(1536, cap)
    }

    private fun setupVideo(media: MediaItem) {
        // 用 TextureView 版播放器，不用系统 VideoView：
        // · TextureView 走视图变换，双指放大才作用得到画面上；
        // · Surface 的生命周期可控，不会在没就绪时就开始播（「只有声音没画面」的元凶）；
        // · 错误码能拿到，出了问题能生成诊断报告，而不是只弹一句「无法播放此视频」。
        val vv = TextureVideoView(context)
        vv.aspectFit = true
        video = vv
        vv.visibility = View.INVISIBLE
        val lp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        lp.gravity = Gravity.CENTER
        addView(vv, 0, lp)
        // 视频控件的尺寸会随真实比例变化（onPrepared / onVideoSizeChanged），
        // 每次重新布局都把当前的缩放与平移再算一遍：
        // pivot 是按控件当前宽高算的，不重算就会停在旧尺寸上，画面随之偏移。
        vv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyVideoZoom() }
        // 这两个开关以前在设置里摆着，播放器却写死「不循环、不静音」
        vv.loop = com.luma.gallery.data.Settings.videoLoop(context)
        vv.muted = muted
        vv.setOnPreparedListener { mp ->
            // 竖屏视频的 videoWidth/Height 在部分机型上要等这个回调才准，
            // 直接用外面缓存的宽高会把竖屏按横屏的框去摆
            vv.setAspect(mp.videoWidth, mp.videoHeight)
            prepared = true
            spinner.visibility = View.GONE
            syncChrome()
            durText.text = formatDuration(vv.duration.toLong())
            posText.text = "0:00"
        }
        vv.setOnVideoSizeChangedListener { w, h -> vv.setAspect(w, h) }
        vv.setOnErrorListener { _, what, extra ->
            onVideoError(media, what, extra)
            true // 消费掉，别让系统再补一句「无法播放此视频」
        }
        vv.setOnCompletionListener {
            playing = false
            handler.removeCallbacks(ticker)
            updatePlayIcons()
            setPlayVisible(true)
            seekBar.progress = 0
        }
        // file:// 的条目（.nomedia 隐藏期间从磁盘补回来的）直接用文件路径，
        // 走 ContentResolver 解析 file:// 在个别机型上会打不开
        val path = media.uri.path
        if (media.uri.scheme == "file" && path != null) vv.setVideoPath(path)
        else vv.setVideoURI(media.uri)
        // 注意：不注册点击播放，只有按钮才能触发播放/暂停
    }

    /**
     * 播放失败：把现场留下来，别再只给一句「无法播放此视频」。
     *
     * 同样是黑屏，原因可能是文件读不到、编码不支持、文件损坏、解码超时，
     * 这四种的处理办法完全不同，不看错误码根本没法判断。
     *
     * 注意：MediaPlayer 在解不动的文件上会**反复**回调 onError（自己重试、
     * 循环播放、Surface 重建都会再来一次）。以前每来一次就弹一个诊断框，
     * 结果屏幕上叠了十几层对话框，主线程光顾着生成报告，整机卡死。
     * 这里按「每条媒体只弹一次」去重。
     */
    private var errorReportFor: Long = 0L

    /** 是否已经改用过磁盘路径重试（避免同一个文件来回重试） */
    private var triedFilePath = false

    private fun onVideoError(media: MediaItem, what: Int, extra: Int) {
        playing = false
        prepared = false
        handler.removeCallbacks(ticker)
        spinner.visibility = View.GONE
        runCatching { video?.pause() }
        video?.visibility = View.INVISIBLE
        zoom.alpha = 1f
        if (zoom.drawable == null) zoom.setImageResource(R.drawable.ic_video)
        updatePlayIcons()
        setPlayVisible(true)
        setBarVisible(false)

        /*
         * 第一层修复：媒体库地址打不开时，改用磁盘上的真实路径再播一次。
         *
         * what=0 / extra=0 说明连 setDataSource 都没成功——这不是「编码不支持」，
         * 而是那个 content:// 指向的行已经不存在（id 被系统重排、条目是从索引里
         * 重建出来的等等）。文件往往还好好躺在原处，换成绝对路径就能播。
         * 这一步对用户是无感的，不弹任何东西。
         */
        if (!triedFilePath && media.uri.scheme != "file") {
            val abs = ThumbLoader.absolutePathOf(media)
            if (abs != null) {
                triedFilePath = true
                spinner.visibility = View.VISIBLE
                runCatching { video?.release() }
                video?.visibility = View.VISIBLE
                video?.setVideoPath(abs)
                return
            }
        }

        // 同一条视频只报一次；换页时会在 bind() 里把 errorReportFor 清掉
        if (errorReportFor == media.id) return
        errorReportFor = media.id

        val act = context as? Activity ?: return
        /*
         * 报告要读文件头（MediaExtractor），碰到大文件 / 坏存储可能耗上几百毫秒。
         * 以前这是在主线程同步做的，用户看到的就是「一点弹出，整机卡住」，
         * 严重时直接把系统拖死。现在挪到后台线程，算完再弹。
         */
        val appCtx = context.applicationContext
        Thread({
            val body = runCatching { VideoDiagnostics.report(appCtx, media, what, extra) }
                .getOrElse { "读取诊断信息失败：" + (it.message ?: it.javaClass.simpleName) }
            handler.post {
                if (act.isFinishing || act.isDestroyed) return@post
                if (item?.id != media.id) return@post
                Sheets.showReport(act, "这个视频播不了", body, "用系统播放器打开") {
                    openWithSystemPlayer(media)
                }
            }
        }, "luma-video-report").start()
    }

    /** 交给系统/第三方播放器试一次：它们自带解码器，能播就说明是 Luma 这条管线的问题 */
    private fun openWithSystemPlayer(media: MediaItem) {
        val mime = media.mime.ifBlank { if (media.isVideo) "video/*" else "image/*" }
        // 真实文件优先：很多播放器不认 content://，只认文件地址
        val abs = ThumbLoader.absolutePathOf(media)
        val targets = ArrayList<Uri>()
        if (abs != null) {
            runCatching {
                targets.add(
                    androidx.core.content.FileProvider.getUriForFile(
                        context, "${context.packageName}.fileprovider", java.io.File(abs)
                    )
                )
            }
            runCatching { targets.add(Uri.fromFile(java.io.File(abs))) }
        }
        if (media.uri.scheme != "file") targets.add(media.uri) else {
            media.uri.path?.let { runCatching { targets.add(Uri.fromFile(java.io.File(it))) } }
        }

        var opened = false
        for (u in targets) {
            // 先按真实类型，再放宽到 */*（有的播放器只注册了通配），逐个真启动
            for (m in arrayOf(mime, "video/*", "*/*")) {
                val i = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(u, m)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val ok = runCatching { context.startActivity(i) }.isSuccess
                if (ok) {
                    opened = true
                    break
                }
            }
            if (opened) break
        }
        if (opened) return
        if (abs == null) {
            toastLike("这台设备没有能打开它的应用，而且这个文件在磁盘上已经找不到了")
        } else {
            copyToClipboard(abs)
            toastLike("没有可用的播放器，文件路径已复制")
        }
    }

    private fun copyToClipboard(text: String) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("路径", text))
        }
    }

    private fun updatePlayIcons() {
        ctrlPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        ctrlPlay.contentDescription = if (playing) "暂停" else "播放"
        playIcon.setImageResource(R.drawable.ic_play)
        playButton.contentDescription = "播放"
    }

    /** 喇叭图标跟着静音状态变：静音时压暗，读屏读「取消静音」 */
    private fun applyMuteIcon() {
        if (!::muteIcon.isInitialized) return
        muteIcon.alpha = if (muted) 0.34f else 1f
        muteIcon.contentDescription = if (muted) "取消静音" else "静音"
    }

    fun play() {
        val vv = video ?: return
        if (!playing) {
            try {
                // 先让 SurfaceView 就位再开播，画面第一帧出来时缩略图刚好淡完
                vv.visibility = View.VISIBLE
                vv.start()
                playing = true
                // 开播这一刻视频控件才是「可见 + 比例正确」的，
                // 把当前变换重新套一遍，缩略图淡出时画面严格重合
                applyVideoZoom()
                setPlayVisible(false)
                zoom.animate().alpha(0f).setDuration(200).start()
                updatePlayIcons()
                handler.removeCallbacks(ticker)
                handler.post(ticker)
            } catch (_: Throwable) {
            }
        }
    }

    fun pause() {
        // 动图停在后台还在一帧帧解码，既耗电又会让下一次翻页更慢
        GifPlayer.stop(zoom.drawable)
        val vv = video ?: return
        if (playing) {
            runCatching { vv.pause() }
            playing = false
            setPlayVisible(true)
            updatePlayIcons()
            handler.removeCallbacks(ticker)
            // 还没真正播到第一帧就暂停（起始位置）→ 退回缩略图，别留个黑屏
            if (vv.currentPosition <= 0) {
                // 退回封面就回到「不能缩放」的状态，顺带把放大收回去，
                // 否则会留下一张被放大、又没法再调的缩略图
                resetVideoZoom()
                vv.visibility = View.INVISIBLE
                zoom.animate().alpha(1f).setDuration(160).start()
            }
        }
    }

    /** 重新成为当前页 / 从后台回来：动图继续播，视频保持原来的「等用户点播放」 */
    fun resume() {
        if (item?.isGif == true) GifPlayer.start(zoom.drawable)
    }

    private fun togglePlay() {
        if (video == null) return
        if (playing) pause() else play()
    }

    private fun updateProgress() {
        val vv = video ?: return
        if (!prepared) return
        val duration = vv.duration
        if (duration > 0) {
            seekBar.max = duration
            if (!seeking) {
                seekBar.progress = vv.currentPosition
                posText.text = formatDuration(vv.currentPosition.toLong())
                durText.text = formatDuration(duration.toLong())
            }
        }
    }

    fun preload(next: MediaItem?) {
        if (next == null) return
        ThumbLoader.requestFull(next, targetMaxDim()) { }
    }

    private fun releaseVideo() {
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(ensureControls)
        runCatching {
            video?.pause()
            video?.release()
            (video?.parent as? ViewGroup)?.removeView(video)
        }
        video = null
        playing = false
        prepared = false
        zoom.alpha = 1f
        zoom.visibility = View.VISIBLE
        resetVideoZoom()
        updatePlayIcons()
    }

    fun release() {
        releaseVideo()
        item = null
        GifPlayer.stop(zoom.drawable)
        zoom.setImageDrawable(null)
    }

    // ---------------------------------------------------------- 上下滑动手势

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // 锁定期间整页接管事件：不缩放、不调亮度音量、不翻页、不双击
        if (locked) return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                gestureMode = 0
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                gestureMode = 0
                // 视频页没有子 View 会消费事件，双指缩放必须由页面自己接管
                if (item?.isVideo == true) return true
            }

            MotionEvent.ACTION_MOVE -> {
                // 双指 = 缩放，不拦；放大状态下的单指拖动 = 平移图片，也不拦
                if (ev.pointerCount > 1 || isZoomed) return false
                // 亮度/音量手势只属于视频页，看图时不要抢走图片的触摸事件
                if (item?.isVideo != true) return super.onInterceptTouchEvent(ev)
                if (gestureMode == 0) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.4f) {
                        beginGesture(if (downX < width / 2f) 1 else 2)
                        return true
                    }
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    /**
     * 视频页禁用了图片缩放，没有子 View 消费事件，手势全部在这里处理：
     * 上下滑 = 亮度/音量，轻点 = 显隐上下栏，左右滑交给 ViewPager2 翻页。
     */
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (locked) {
            // 锁住时只保留「轻点把锁请出来」，其它一概不响应
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tapDownX = ev.x
                    tapDownY = ev.y
                    tapDownTime = android.os.SystemClock.uptimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    val quickTap = abs(ev.x - tapDownX) < touchSlop &&
                        abs(ev.y - tapDownY) < touchSlop &&
                        android.os.SystemClock.uptimeMillis() - tapDownTime < 320
                    if (quickTap) onTap?.invoke()
                }
            }
            return true
        }
        if (item?.isVideo == true) videoScale.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                gestureMode = 0
                swipeHorizontal = false
                panStartX = videoPanX
                panStartY = videoPanY
                tapDownX = ev.x
                tapDownY = ev.y
                tapDownTime = android.os.SystemClock.uptimeMillis()
            }

            MotionEvent.ACTION_POINTER_DOWN -> gestureMode = 0

            MotionEvent.ACTION_MOVE -> {
                if (videoScale.isInProgress) return true
                // 视频放大后：单指拖动 = 平移画面，不再触发亮度/音量或翻页
                if (item?.isVideo == true && videoZoom > 1.01f && ev.pointerCount == 1) {
                    videoPanX = panStartX + (ev.x - downX)
                    videoPanY = panStartY + (ev.y - downY)
                    clampVideoPan()
                    applyVideoZoom()
                    return true
                }
                if (gestureMode == 0 && ev.pointerCount == 1) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (!swipeHorizontal && abs(dx) > touchSlop * 1.6f && abs(dx) > abs(dy) * 1.3f) {
                        swipeHorizontal = true
                    }
                    if (item?.isVideo == true &&
                        !swipeHorizontal && abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.4f
                    ) {
                        beginGesture(if (downX < width / 2f) 1 else 2)
                    }
                }
                if (gestureMode != 0) applyGesture(ev.y)
            }

            MotionEvent.ACTION_UP -> {
                if (gestureMode != 0) {
                    endGesture()
                } else if (swipeHorizontal && abs(ev.x - downX) > dpf(48f)) {
                    // 能走到这里说明翻页器没接管这次手势，自己翻
                    onSwipe?.invoke(if (ev.x < downX) 1 else -1)
                } else {
                    val quickTap = !swipeHorizontal &&
                        abs(ev.x - tapDownX) < touchSlop &&
                        abs(ev.y - tapDownY) < touchSlop &&
                        android.os.SystemClock.uptimeMillis() - tapDownTime < 320
                    if (quickTap) {
                        val now = android.os.SystemClock.uptimeMillis()
                        val isDouble = item?.isVideo == true && now - lastTapAt < 300 &&
                            abs(ev.x - lastTapX) < dpf(70f) && abs(ev.y - lastTapY) < dpf(70f)
                        if (isDouble) {
                            lastTapAt = 0L
                            handler.removeCallbacks(singleTapRunnable)
                            toggleVideoZoom(ev.x, ev.y)
                        } else {
                            lastTapAt = now
                            lastTapX = ev.x
                            lastTapY = ev.y
                            // 延迟一点再显隐上下栏，给双击留出判定时间
                            handler.removeCallbacks(singleTapRunnable)
                            handler.postDelayed(singleTapRunnable, 220)
                        }
                    }
                }
                gestureMode = 0
                swipeHorizontal = false
            }

            MotionEvent.ACTION_CANCEL -> {
                if (gestureMode != 0) endGesture()
                gestureMode = 0
                swipeHorizontal = false
            }
        }
        return true
    }

    // ---------------------------------------------------------- 视频缩放

    private fun zoomVideoAround(target: Float, fx: Float, fy: Float) {
        // 兜底：任何路径进来都不允许在「还没播」的封面上改缩放
        if (!videoZoomAllowed()) return
        val k = target / videoZoom
        if (abs(k - 1f) < 0.0001f) return
        val cx = width / 2f
        val cy = height / 2f
        videoPanX = fx - cx - (fx - cx - videoPanX) * k
        videoPanY = fy - cy - (fy - cy - videoPanY) * k
        videoZoom = target
        clampVideoPan()
        applyVideoZoom()
    }

    private fun clampVideoPan() {
        val vv = video
        val cw = if (vv != null && vv.width > 0) vv.width.toFloat() else width.toFloat()
        val ch = if (vv != null && vv.height > 0) vv.height.toFloat() else height.toFloat()
        val maxX = max(0f, (cw * videoZoom - width) / 2f)
        val maxY = max(0f, (ch * videoZoom - height) / 2f)
        videoPanX = videoPanX.coerceIn(-maxX, maxX)
        videoPanY = videoPanY.coerceIn(-maxY, maxY)
    }

    /** 缩略图与视频画面用同一套变换，保证放大后两者仍然完全重合 */
    private fun applyVideoZoom() {
        val z = zoom
        z.pivotX = z.width / 2f
        z.pivotY = z.height / 2f
        z.scaleX = videoZoom
        z.scaleY = videoZoom
        z.translationX = videoPanX
        z.translationY = videoPanY

        val vv = video
        if (vv != null) {
            vv.pivotX = vv.width / 2f
            vv.pivotY = vv.height / 2f
            vv.scaleX = videoZoom
            vv.scaleY = videoZoom
            vv.translationX = videoPanX
            vv.translationY = videoPanY
        }

        val zoomed = videoZoom > 1.01f
        if (zoomed != isZoomed) {
            isZoomed = zoomed
            onZoomChanged?.invoke(zoomed)
        }
    }

    private fun resetVideoZoom() {
        if (videoZoom == 1f && videoPanX == 0f && videoPanY == 0f) return
        videoZoom = 1f
        videoPanX = 0f
        videoPanY = 0f
        applyVideoZoom()
    }

    private fun toggleVideoZoom(fx: Float, fy: Float) {
        if (!videoZoomAllowed()) {
            hintZoomAfterPlay()
            return
        }
        if (videoZoom > 1.05f) animateVideoZoom(1f, fx, fy) else animateVideoZoom(2.5f, fx, fy)
    }

    private fun animateVideoZoom(target: Float, fx: Float, fy: Float) {
        val startZoom = videoZoom
        val startPanX = videoPanX
        val startPanY = videoPanY
        val cx = width / 2f
        val cy = height / 2f
        // 双击位置对应的画面坐标，放大后让它停在屏幕中心
        val qx = if (startZoom > 0f) (fx - cx - startPanX) / startZoom else 0f
        val qy = if (startZoom > 0f) (fy - cy - startPanY) / startZoom else 0f
        val endPanX = if (target <= 1.01f) 0f else -qx * target
        val endPanY = if (target <= 1.01f) 0f else -qy * target
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = 220
        anim.addUpdateListener { a ->
            val t = a.animatedValue as Float
            videoZoom = startZoom + (target - startZoom) * t
            videoPanX = startPanX + (endPanX - startPanX) * t
            videoPanY = startPanY + (endPanY - startPanY) * t
            clampVideoPan()
            applyVideoZoom()
        }
        anim.start()
    }

    private fun beginGesture(mode: Int) {
        // 亮度 / 音量只对视频生效，看图时不做任何事
        if (item?.isVideo != true) {
            gestureMode = 0
            return
        }
        gestureMode = mode
        parent?.requestDisallowInterceptTouchEvent(true)
        if (mode == 1) {
            val w = hostWindowProvider?.invoke() ?: (context as? Activity)?.window
            val current = w?.attributes?.screenBrightness ?: -1f
            startValue = if (current >= 0f) current else {
                runCatching {
                    android.provider.Settings.System.getInt(
                        context.contentResolver,
                        android.provider.Settings.System.SCREEN_BRIGHTNESS, 128
                    ) / 255f
                }.getOrDefault(0.5f)
            }
            hudIcon.setImageResource(R.drawable.ic_brightness)
            showHud("亮度", startValue)
        } else {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am == null) {
                gestureMode = 0
                return
            }
            startVolumeIndex = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            startValue = if (maxV > 0) startVolumeIndex.toFloat() / maxV else 0f
            hudIcon.setImageResource(R.drawable.ic_volume)
            showHud("音量", startValue)
        }
    }

    private fun applyGesture(currentY: Float) {
        if (gestureMode == 0) return
        val span = max(height.toFloat() * 0.7f, 1f)
        val delta = (downY - currentY) / span
        val value = (startValue + delta).coerceIn(0f, 1f)
        if (gestureMode == 1) {
            val w = hostWindowProvider?.invoke() ?: (context as? Activity)?.window
            val attrs = w?.attributes ?: return
            attrs.screenBrightness = value.coerceAtLeast(0.02f)
            w.attributes = attrs
            showHud("亮度", value)
        } else {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val index = Math.round(value * maxV)
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0) }
            showHud("音量", if (maxV > 0) index.toFloat() / maxV else 0f)
        }
    }

    private fun endGesture() {
        gestureMode = 0
        hud.removeCallbacks(hideHud)
        hud.postDelayed(hideHud, 520)
    }

    private val hideHud = Runnable {
        hud.animate()
            .alpha(0f)
            .scaleX(0.94f)
            .scaleY(0.94f)
            .setDuration(170)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction { hud.visibility = View.GONE }
            .start()
    }

    /**
     * 显示亮度/音量提示：首次出现做一个「淡入 + 轻微放大」的入场动画，
     * 之后只更新数值和进度条，避免拖动时反复重放动画导致发抖。
     */
    private fun showHud(label: String, value: Float) {
        val v = value.coerceIn(0f, 1f)
        hudText.text = "$label ${(v * 100).roundToInt()}%"
        hud.removeCallbacks(hideHud)

        if (hud.visibility != View.VISIBLE) {
            hud.visibility = View.VISIBLE
            hud.alpha = 0f
            hud.scaleX = 0.88f
            hud.scaleY = 0.88f
            hud.translationY = dpf(10f).toFloat()
            hud.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(160)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
                .start()
        }

        hudTrack.post {
            val w = (hudTrack.width * v).toInt().coerceIn(0, hudTrack.width)
            val lp = hudFill.layoutParams
            if (lp.width != w) {
                lp.width = w
                hudFill.layoutParams = lp
            }
        }
    }

    private fun toastLike(msg: String) {
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
}
