package com.luma.gallery.model

import android.net.Uri
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class MediaItem(
    val id: Long,
    val uri: Uri,
    val isVideo: Boolean,
    val bucketId: Long,
    val bucketName: String,
    val name: String,
    val dateTaken: Long,
    val dateAdded: Long,
    val dateModified: Long,
    val size: Long,
    val width: Int,
    val height: Int,
    val duration: Long,
    val mime: String,
    val path: String
) {
    val sortTime: Long get() = if (dateTaken > 0) dateTaken else dateAdded
    /**
     * 动图。
     *
     * 只看 mime 不够：私密里从磁盘补回来的条目、以及个别机型上被改过扩展名的文件
     * mime 会是空的，所以再按文件名兜一层。
     */
    val isGif: Boolean
        get() = !isVideo && (
            mime.equals("image/gif", true) ||
                name.endsWith(".gif", true)
            )
    val resolution: String
        get() = if (width > 0 && height > 0) "$width × $height" else "未知"
    val sizeText: String get() = formatSize(size)
    val durationText: String get() = formatDuration(duration)
    val savedTimeText: String get() = formatDate(dateAdded)
    val takenTimeText: String get() = formatDate(if (dateTaken > 0) dateTaken else dateAdded)
}

fun formatSize(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

fun formatDuration(ms: Long): String {
    if (ms <= 0) return ""
    val total = TimeUnit.MILLISECONDS.toSeconds(ms)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%d:%02d", m, s)
}

fun formatDate(ms: Long): String {
    if (ms <= 0) return "未知"
    return dateFmt.get()!!.format(Date(ms))
}

/**
 * 月份标签用的格式化器。
 *
 * `SimpleDateFormat` 构造一次要解析 pattern、查 locale 数据，成本是真正格式化一次的
 * 十倍以上。以前每条媒体都 new 一个，列表几千条时光是这一步就要几百毫秒——
 * 下拉刷新时主线程卡住的那一下，主要就是它。
 * 这里按线程缓存实例（SimpleDateFormat 不是线程安全的），再叠一层「天 → 文案」的
 * 结果缓存：排序后同一个分组的条目是连续的，整屏几千条其实只有十几个月份。
 */
private val dateFmt = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
}

private val dayFmt = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue() = SimpleDateFormat("yyyy年M月", Locale.getDefault())
}

private val dayLabelCache = java.util.concurrent.ConcurrentHashMap<Long, String>(64)

fun formatDayLabel(ms: Long): String {
    val key = ms / 86_400_000L
    dayLabelCache[key]?.let { return it }
    val text = dayFmt.get()!!.format(Date(ms))
    if (dayLabelCache.size > 1024) dayLabelCache.clear()
    dayLabelCache[key] = text
    return text
}
