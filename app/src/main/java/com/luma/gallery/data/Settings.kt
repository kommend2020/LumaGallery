package com.luma.gallery.data

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration

/**
 * 全局偏好设置。
 *
 * 只放"应用级、跨页面"的开关：外观、启动行为、浏览默认值。
 * 每次读取都读 SharedPreferences，量很小（十几次），不做缓存，
 * 避免多进程（后台扫描 Service）与前台读写不一致。
 */
object Settings {

    private const val FILE = "luma_settings"

    // 外观
    const val THEME_SYSTEM = 0
    const val THEME_DARK = 1
    const val THEME_LIGHT = 2

    // 启动首页
    const val START_ALL = 0
    const val START_PHOTOS = 1
    const val START_VIDEOS = 2
    const val START_ALBUMS = 3
    const val START_LAST = 4

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ---------------- 外观 ----------------

    fun theme(ctx: Context): Int = sp(ctx).getInt("theme", THEME_SYSTEM)

    fun setTheme(ctx: Context, value: Int) = sp(ctx).edit().putInt("theme", value).apply()

    /** 当前应该用深色还是浅色。跟随系统时读系统夜间模式。 */
    fun isDark(ctx: Context): Boolean = when (theme(ctx)) {
        THEME_DARK -> true
        THEME_LIGHT -> false
        else -> {
            val uiMode = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            uiMode == Configuration.UI_MODE_NIGHT_YES
        }
    }

    // ---------------- 启动行为 ----------------

    fun startTab(ctx: Context): Int = sp(ctx).getInt("start_tab", START_LAST)

    fun setStartTab(ctx: Context, value: Int) = sp(ctx).edit().putInt("start_tab", value).apply()

    /** 「上次停留的界面」时记录的 tab 序号 */
    fun lastTab(ctx: Context): Int = sp(ctx).getInt("last_tab", 0)

    fun setLastTab(ctx: Context, value: Int) = sp(ctx).edit().putInt("last_tab", value).apply()

    /**
     * 「上次停留的界面」记录的位置：文件夹 id / 相册 key。
     *
     * 以前「启动时打开」里选「上次停留的界面」其实只还原了 tab，
     * 另外还摆着一个「回到上次的相册 / 文件夹」开关去承诺这件事——
     * 两个选项说的是同一件事，那个开关却根本没接上。现在合成一处：
     * 选了「上次停留的界面」就真的回到上次那个文件夹 / 相册。
     */
    fun lastFolderId(ctx: Context): Long = sp(ctx).getLong("last_folder", 0L)

    fun setLastFolderId(ctx: Context, value: Long) =
        sp(ctx).edit().putLong("last_folder", value).apply()

    fun lastAlbumKey(ctx: Context): String = sp(ctx).getString("last_album", "").orEmpty()

    fun setLastAlbumKey(ctx: Context, value: String) =
        sp(ctx).edit().putString("last_album", value).apply()

    /** 启动时自动重新读一遍媒体库 */
    fun autoRefresh(ctx: Context): Boolean = sp(ctx).getBoolean("auto_refresh", true)

    fun setAutoRefresh(ctx: Context, on: Boolean) =
        sp(ctx).edit().putBoolean("auto_refresh", on).apply()

    // ---------------- 浏览默认值 ----------------

    fun gridSpan(ctx: Context): Int = sp(ctx).getInt("grid_span", 3).coerceIn(2, 6)

    fun setGridSpan(ctx: Context, value: Int) =
        sp(ctx).edit().putInt("grid_span", value.coerceIn(2, 6)).apply()

    fun defaultSort(ctx: Context): Int = sp(ctx).getInt("default_sort", 0).coerceIn(0, 4)

    fun setDefaultSort(ctx: Context, value: Int) =
        sp(ctx).edit().putInt("default_sort", value.coerceIn(0, 4)).apply()

    /**
     * 相册页每行的相册个数。
     *
     * 上限放到 6：双指缩放能拉到 6 列，如果这里只认到 3，捏合之后写回设置会被
     * 截断，刷新一次就弹回默认值。设置页只列 2~4 档，剩下的由捏合使用。
     */
    fun albumSpan(ctx: Context): Int = sp(ctx).getInt("album_span", 2).coerceIn(2, 6)

    fun setAlbumSpan(ctx: Context, value: Int) =
        sp(ctx).edit().putInt("album_span", value.coerceIn(2, 6)).apply()

    /** 私密文件夹里相册页每行几个：默认 3 列，捏合之后同样会记住 */
    fun vaultSpan(ctx: Context): Int = sp(ctx).getInt("vault_span", 3).coerceIn(2, 6)

    fun setVaultSpan(ctx: Context, value: Int) =
        sp(ctx).edit().putInt("vault_span", value.coerceIn(2, 6)).apply()

    fun hideTimeGroup(ctx: Context): Boolean = sp(ctx).getBoolean("hide_time_group", false)

    fun setHideTimeGroup(ctx: Context, on: Boolean) =
        sp(ctx).edit().putBoolean("hide_time_group", on).apply()

    /** 打开视频时是否默认静音（外放场景友好，也不会突然很大声） */
    fun videoMuted(ctx: Context): Boolean = sp(ctx).getBoolean("video_muted", false)

    fun setVideoMuted(ctx: Context, on: Boolean) =
        sp(ctx).edit().putBoolean("video_muted", on).apply()

    /** 视频播放结束后自动重播 */
    fun videoLoop(ctx: Context): Boolean = sp(ctx).getBoolean("video_loop", false)

    fun setVideoLoop(ctx: Context, on: Boolean) =
        sp(ctx).edit().putBoolean("video_loop", on).apply()

    /** 看图时屏幕保持常亮 */
    fun keepScreenOn(ctx: Context): Boolean = sp(ctx).getBoolean("keep_screen_on", true)

    fun setKeepScreenOn(ctx: Context, on: Boolean) =
        sp(ctx).edit().putBoolean("keep_screen_on", on).apply()

    /**
     * 隐藏「打不开的照片 / 播不了的视频」。
     *
     * 只影响列表是否显示，不动文件本身：关掉开关它们原样回来。
     */
    fun hideBroken(ctx: Context): Boolean = sp(ctx).getBoolean("hide_broken", false)

    fun setHideBroken(ctx: Context, on: Boolean) =
        sp(ctx).edit().putBoolean("hide_broken", on).apply()

    /** 首次打开应用时已经给过设置默认值（用于把老的 luma_ui 记录迁移过来） */
    fun migrateLegacy(ctx: Context) {
        val prefs = ctx.applicationContext.getSharedPreferences("luma_ui", Context.MODE_PRIVATE)
        if (!prefs.contains("hide_time_group")) return
        val target = sp(ctx)
        if (target.contains("hide_time_group")) return
        target.edit()
            .putBoolean("hide_time_group", prefs.getBoolean("hide_time_group", false))
            .apply()
    }

    fun themeLabel(value: Int): String = when (value) {
        THEME_DARK -> "深色"
        THEME_LIGHT -> "浅色"
        else -> "跟随系统"
    }

    fun startTabLabel(ctx: Context, value: Int): String = when (value) {
        START_ALL -> "全部"
        START_PHOTOS -> "照片"
        START_VIDEOS -> "视频"
        START_ALBUMS -> "相册"
        else -> "上次停留的界面"
    }

    fun sortLabel(value: Int): String = when (value) {
        1 -> "按时间（旧→新）"
        2 -> "按文件大小（大→小）"
        3 -> "按文件夹结构"
        4 -> "按名称"
        else -> "按时间（新→旧）"
    }

    // ---------------- 编辑保存策略 ----------------

    /** 编辑后默认另存一份副本，原图不动 */
    const val SAVE_COPY = 0
    /** 直接覆盖原图（会二次确认） */
    const val SAVE_OVERWRITE = 1
    /** 每次保存前都问一次 */
    const val SAVE_ASK = 2

    fun savePolicy(ctx: Context): Int = sp(ctx).getInt("save_policy", SAVE_COPY).coerceIn(0, 2)

    fun setSavePolicy(ctx: Context, value: Int) =
        sp(ctx).edit().putInt("save_policy", value.coerceIn(0, 2)).apply()

    fun savePolicyLabel(value: Int): String = when (value) {
        SAVE_OVERWRITE -> "覆盖原图"
        SAVE_ASK -> "每次询问"
        else -> "另存新副本"
    }
}
