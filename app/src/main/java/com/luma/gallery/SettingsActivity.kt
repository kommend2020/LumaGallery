package com.luma.gallery

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.lifecycle.lifecycleScope
import com.luma.gallery.data.BrokenMedia
import com.luma.gallery.data.LumaStore
import com.luma.gallery.data.Settings
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.Sheets
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView
import kotlinx.coroutines.launch

/**
 * 设置页。
 * 所有项都改 SharedPreferences，主界面回到前台时会接收同步（主题变了就重建）。
 */
class SettingsActivity : GalleryActivity() {

    private lateinit var content: LinearLayout
    private lateinit var statusSpacer: View
    private var vaultSig = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    private fun buildUi() {
        val root = LinearLayout(this)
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
        back.background = rippleBg(Color.TRANSPARENT, dpf(21f), Palette.PRESS)
        back.setPadding(dpf(11f), dpf(11f), dpf(11f), dpf(11f))
        head.addView(back, LinearLayout.LayoutParams(dpf(42f), dpf(42f)))
        back.setOnClickListener { finish() }

        val title = textView("设置", 21f, Palette.TEXT, true)
        val tlp = LinearLayout.LayoutParams(0, -2, 1f)
        tlp.leftMargin = dpf(4f)
        head.addView(title, tlp)
        root.addView(head, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(0, 0, 0, dpf(28f))
        scroll.addView(content, FrameLayout.LayoutParams(-1, -2))
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        installInsets(root) { _, bottom ->
            content.setPadding(0, 0, 0, dpf(28f) + bottom)
        }

        fill()
    }

    private fun fill() {
        content.removeAllViews()
        vaultSig = vaultSignature()

        // ---------------- 外观 ----------------
        content.addView(sectionTitle("外观"))
        val look = card()
        addRow(
            look, "主题", "深色、浅色，或跟随手机的夜间模式",
            Settings.themeLabel(Settings.theme(this))
        ) { pickTheme() }
        content.addView(look)

        // ---------------- 启动 ----------------
        content.addView(sectionTitle("启动"))
        val start = card()
        /*
         * 以前这里是「启动时打开」+「回到上次的相册 / 文件夹」两行：
         * 前者里已经有一项「上次停留的界面」，后者又用一句开关承诺同一件事，
         * 而且那个开关其实没有接到任何逻辑上。现在只留一行下拉，
         * 选「上次停留的界面」就是回到上次的位置。
         */
        addRow(
            start, "启动时打开", "每次进入 Luma 时先看到的界面",
            Settings.startTabLabel(this, Settings.startTab(this))
        ) { pickStartTab() }
        divider(start)
        addToggle(
            start, "启动时刷新媒体库",
            "新拍的照片、刚存下的视频会立刻出现", Settings.autoRefresh(this)
        ) { Settings.setAutoRefresh(this, it) }
        content.addView(start)

        // ---------------- 浏览 ----------------
        content.addView(sectionTitle("浏览"))
        val browse = card()
        addRow(
            browse, "默认网格列数", "进入应用时的排列密度，进入后可双指调整",
            "${Settings.gridSpan(this)} 列"
        ) { pickGridSpan() }
        divider(browse)
        addRow(
            browse, "默认排序", "右上角排序按钮里也可以临时改",
            Settings.sortLabel(Settings.defaultSort(this))
        ) { pickSort() }
        divider(browse)
        addToggle(
            browse, "隐藏时间分组",
            "所有照片视频连续排布，不按日期分段", Settings.hideTimeGroup(this)
        ) {
            Settings.setHideTimeGroup(this, it)
            rebuild()
        }
        divider(browse)
        addRow(
            browse, "相册页每行", "相册卡片一行显示几个",
            "${Settings.albumSpan(this)} 个"
        ) { pickAlbumSpan() }
        content.addView(browse)

        // ---------------- 视频与看图 ----------------
        content.addView(sectionTitle("视频与看图"))
        val video = card()
        addToggle(
            video, "视频默认静音", "打开视频先静音，播放条上的喇叭可以随时开声音", Settings.videoMuted(this)
        ) { Settings.setVideoMuted(this, it) }
        divider(video)
        addToggle(
            video, "视频循环播放", "播放结束后自动从头再来", Settings.videoLoop(this)
        ) { Settings.setVideoLoop(this, it) }
        divider(video)
        addToggle(
            video, "看图时屏幕常亮", "查看照片视频时不自动息屏", Settings.keepScreenOn(this)
        ) { Settings.setKeepScreenOn(this, it) }
        divider(video)
        addRow(
            video, "图片编辑后保存方式",
            "图片编辑完怎么写回相册；视频编辑始终导出为新文件",
            Settings.savePolicyLabel(Settings.savePolicy(this))
        ) { pickSavePolicy() }
        divider(video)
        addToggle(
            video, "隐藏打不开的照片和视频",
            "播不了、解不出图的条目直接从列表里去掉，关掉开关又会回来",
            Settings.hideBroken(this)
        ) { on ->
            BrokenMedia.setEnabled(this, on)
            // 先把可见列表的缓存作废并重画（打开时立刻见效，关掉时立刻恢复），
            // 再让后台把「元数据可疑」的那些真读一遍，读得通的会被放回列表。
            repo.refreshBrokenFilter()
            BrokenMedia.verifySoon(this, repo.items)
        }
        content.addView(video)

        // ---------------- 隐私 ----------------
        content.addView(sectionTitle("隐私"))
        val privacy = card()
        addRow(
            privacy, "私密文件夹密码",
            if (repo.vaultConfigured()) "修改进入私密文件夹的数字密码" else "还没有设置密码",
            if (repo.vaultConfigured()) "已开启" else "去设置"
        ) { openVaultAuth() }
        divider(privacy)
        /*
         * 诱饵密码以前只在「私密文件夹 → 更多」里才能设，设置页里根本找不到，
         * 于是很多人以为这个功能没了。它其实是独立于真实密码的第二个密码：
         * 输它进去看到的是一间空相册，用来应付「解锁一下我看看」的场合。
         */
        addRow(
            privacy, "诱饵密码",
            "输这个密码会进另一个空相册，用来应付不想给看的人",
            when {
                repo.vault.decoyConfigured -> "已设置"
                repo.vaultConfigured() -> "未设置"
                else -> "先设真实密码"
            }
        ) { openDecoyAuth() }
        content.addView(privacy)

        // ---------------- 存储与维护 ----------------
        content.addView(sectionTitle("存储与维护"))
        val tools = card()
        addRow(tools, "重新扫描媒体库", "重新读取手机里的照片和视频", "") {
            lifecycleScope.launch {
                toast("正在扫描…")
                repo.refresh()
                toast("已更新：${repo.items.size} 项")
            }
        }
        divider(tools)
        addRow(tools, "清理缩略图缓存", "释放空间，下次浏览会重新建立", ThumbLoader.diskSizeText(this)) {
            ThumbLoader.clearDisk()
            toast("缩略图缓存已清理")
            rebuild()
        }
        divider(tools)
        addRow(tools, "清理相似项缓存", "释放空间，下次检查相似项会重新比对", "") {
            LumaStore.clearHashes(this)
            toast("相似项缓存已清理")
        }
        divider(tools)
        addRow(tools, "查看崩溃日志", "保留最近 5 次，点开看完整堆栈", "") {
            CrashLogger.showList(this)
        }
        content.addView(tools)

        // ---------------- 关于 ----------------
        content.addView(sectionTitle("关于"))
        val about = card()
        val info = LinearLayout(this)
        info.orientation = LinearLayout.VERTICAL
        info.gravity = Gravity.CENTER_HORIZONTAL
        info.setPadding(dpf(20f), dpf(22f), dpf(20f), dpf(20f))
        about.addView(info, LinearLayout.LayoutParams(-1, -2))

        val appName = textView("Luma 相册", 16.5f, Palette.TEXT, true)
        appName.gravity = Gravity.CENTER
        info.addView(appName)

        val tagline = textView("把手机里的照片和视频，整理成属于自己的相册。", 12.5f, Palette.TEXT_DIM)
        tagline.gravity = Gravity.CENTER
        tagline.setPadding(0, dpf(7f), 0, 0)
        info.addView(tagline)

        val version = textView("版本 ${versionName()}", 11.5f, Palette.TEXT_FAINT)
        version.gravity = Gravity.CENTER
        version.setPadding(0, dpf(14f), 0, 0)
        info.addView(version)

        content.addView(about)
    }

    private fun rebuild() = fill()

    // ---------------------------------------------------------------- 各项

    private fun pickTheme() {
        val options = listOf("跟随系统", "深色", "浅色")
        Sheets.showOptions(this, "外观主题", options, Settings.theme(this)) { index ->
            if (index == Settings.theme(this)) return@showOptions
            Settings.setTheme(this, index)
            Palette.apply(Settings.isDark(this))
            applyThemeToWindow()
            recreate()
        }
    }

    private fun pickStartTab() {
        val options = listOf("全部", "照片", "视频", "相册", "上次停留的界面")
        Sheets.showOptions(this, "启动时打开", options, Settings.startTab(this)) { index ->
            Settings.setStartTab(this, index)
            rebuild()
        }
    }

    private fun pickGridSpan() {
        val options = (2..6).map { "$it 列" }
        Sheets.showOptions(this, "默认网格列数", options, Settings.gridSpan(this) - 2) { index ->
            Settings.setGridSpan(this, index + 2)
            rebuild()
        }
    }

    private fun pickAlbumSpan() {
        // 只列常用的四档；捏合可以拉到 6 列，那个数字也在同一个设置里记着
        val options = (2..5).map { "$it 个" }
        Sheets.showOptions(this, "相册页每行", options, (Settings.albumSpan(this) - 2).coerceIn(0, options.size - 1)) { index ->
            Settings.setAlbumSpan(this, index + 2)
            rebuild()
        }
    }

    private fun pickSavePolicy() {
        val options = listOf("另存新副本（原图不动）", "覆盖原图", "每次保存时询问")
        Sheets.showOptions(this, "编辑后保存方式", options, Settings.savePolicy(this)) { index ->
            Settings.setSavePolicy(this, index)
            rebuild()
        }
    }

    private fun pickSort() {
        val options = listOf(
            "按时间（新→旧）", "按时间（旧→新）",
            "按文件大小（大→小）", "按文件夹结构（逐层浏览）",
            "按名称（A→Z）"
        )
        Sheets.showOptions(this, "默认排序", options, Settings.defaultSort(this)) { index ->
            Settings.setDefaultSort(this, index)
            rebuild()
        }
    }

    private fun openVaultAuth() {
        val mode = if (repo.vaultConfigured()) VaultAuthActivity.MODE_CHANGE
        else VaultAuthActivity.MODE_SETUP
        startActivity(
            Intent(this, VaultAuthActivity::class.java)
                .putExtra(VaultAuthActivity.EXTRA_MODE, mode)
        )
    }

    /**
     * 诱饵密码。
     *
     * 设 / 改都要先验证真实密码（密码页的 decoy 模式会先问真密码），
     * 已设置时给一个「关闭」出口——关掉之后诱饵里的内容会并回真身，不会丢。
     */
    private fun openDecoyAuth() {
        if (!repo.vaultConfigured()) {
            toast("请先设置私密文件夹密码")
            return
        }
        if (!repo.vault.decoyConfigured) {
            launchDecoyAuth()
            return
        }
        Sheets.showOptions(this, "诱饵密码", listOf("修改诱饵密码", "关闭诱饵密码"), -1) { index ->
            if (index == 0) {
                launchDecoyAuth()
            } else {
                Sheets.showConfirm(
                    this, "关闭诱饵密码？",
                    "关闭后输错密码不会再进入假相册。诱饵里放过的内容会并回私密文件夹，不会丢。",
                    "关闭", danger = true
                ) {
                    repo.setDecoyPin("")
                    toast("诱饵密码已关闭")
                    fill()
                }
            }
        }
    }

    private fun launchDecoyAuth() {
        startActivity(
            Intent(this, VaultAuthActivity::class.java)
                .putExtra(VaultAuthActivity.EXTRA_MODE, VaultAuthActivity.MODE_DECOY)
        )
    }

    override fun onResume() {
        super.onResume()
        // 密码页回来之后刷新一次：设完诱饵密码，这一行要立刻从「未设置」变「已设置」
        repo.reloadVault()
        if (!::content.isInitialized) return
        // 只有私密状态真的变了才重建整页：否则从任何页面退回来滚动位置都会被重置
        if (vaultSig != vaultSignature()) fill()
    }

    private fun vaultSignature(): String =
        "${repo.vault.configured}/${repo.vault.decoyConfigured}/${repo.vault.biometric}"

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.5"
    } catch (_: Throwable) {
        "1.5"
    }

    // ---------------------------------------------------------------- 视觉组件

    private fun sectionTitle(text: String): View {
        val tv = textView(text, 12.5f, Palette.TEXT_FAINT, true)
        tv.letterSpacing = 0.06f
        tv.setPadding(dpf(26f), dpf(20f), dpf(20f), dpf(8f))
        return tv
    }

    private fun card(): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = roundedDrawable(Palette.SURFACE, dpf(16f), dpf(1f), Palette.STROKE)
        c.clipToOutline = true
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(dpf(14f), 0, dpf(14f), 0)
        c.layoutParams = lp
        return c
    }

    private fun divider(card: LinearLayout) {
        val line = View(this)
        line.setBackgroundColor(Palette.DIVIDER)
        val lp = LinearLayout.LayoutParams(-1, dpf(0.8f))
        lp.leftMargin = dpf(16f)
        lp.rightMargin = dpf(16f)
        card.addView(line, lp)
    }

    private fun rowShell(card: LinearLayout, title: String, subtitle: String?): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dpf(16f), dpf(13f), dpf(16f), dpf(13f))
        row.background = rippleBg(Color.TRANSPARENT, 0, Palette.PRESS)
        card.addView(row, LinearLayout.LayoutParams(-1, -2))

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.addView(textView(title, 15f, Palette.TEXT))
        if (!subtitle.isNullOrBlank()) {
            val sub = textView(subtitle, 11.5f, Palette.TEXT_FAINT)
            sub.setPadding(0, dpf(3f), 0, 0)
            col.addView(sub)
        }
        val clp = LinearLayout.LayoutParams(0, -2, 1f)
        clp.rightMargin = dpf(10f)
        row.addView(col, clp)
        return row
    }

    private fun addRow(
        card: LinearLayout,
        title: String,
        subtitle: String?,
        value: String,
        onClick: () -> Unit
    ) {
        val row = rowShell(card, title, subtitle)
        if (value.isNotBlank()) {
            row.addView(textView(value, 13.5f, Palette.TEXT_DIM))
        }
        val chevron = iconView(R.drawable.ic_chevron_right, 13f, Palette.TEXT_FAINT)
        val lp = LinearLayout.LayoutParams(dpf(18f), dpf(18f))
        lp.leftMargin = dpf(4f)
        row.addView(chevron, lp)
        row.setOnClickListener { onClick() }
    }

    private fun addToggle(
        card: LinearLayout,
        title: String,
        subtitle: String?,
        on: Boolean,
        onChange: (Boolean) -> Unit
    ) {
        val row = rowShell(card, title, subtitle)
        row.addView(togglePill(on), LinearLayout.LayoutParams(dpf(38f), dpf(21f)))
        row.setOnClickListener {
            onChange(!on)
            // 开关不重建整个页面（会闪），只重绘这一行的状态
            row.removeViewAt(row.childCount - 1)
            row.addView(togglePill(!on), LinearLayout.LayoutParams(dpf(38f), dpf(21f)))
            // 避免连续点击时闭包里的 on 还是旧值
            row.setOnClickListener { refreshRow(row, title, subtitle, !on, onChange) }
        }
    }

    private fun refreshRow(
        row: LinearLayout,
        title: String,
        subtitle: String?,
        on: Boolean,
        onChange: (Boolean) -> Unit
    ) {
        val next = !on
        onChange(next)
        row.removeViewAt(row.childCount - 1)
        row.addView(togglePill(next), LinearLayout.LayoutParams(dpf(38f), dpf(21f)))
        row.setOnClickListener { refreshRow(row, title, subtitle, next, onChange) }
    }

    private fun togglePill(on: Boolean): FrameLayout {
        val pill = FrameLayout(this)
        pill.background = roundedDrawable(
            if (on) Palette.ACCENT else Palette.PILL, dpf(99f)
        )
        val knob = View(this)
        knob.background = roundedDrawable(Color.WHITE, dpf(99f))
        val lp = FrameLayout.LayoutParams(dpf(17f), dpf(17f))
        lp.leftMargin = dpf(if (on) 18f else 2f)
        lp.topMargin = dpf(2f)
        pill.addView(knob, lp)
        return pill
    }
}
