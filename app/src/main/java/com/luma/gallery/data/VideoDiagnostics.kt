package com.luma.gallery.data

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import com.luma.gallery.model.MediaItem
import com.luma.gallery.ui.ThumbLoader
import java.util.Locale

/**
 * 视频播放失败时的现场取证。
 *
 * 为什么要做这个：系统 VideoView 出错时只会弹一句「无法播放此视频」，
 * 错误码被它自己吞掉了。同样是黑屏，可能是四种完全不同的原因：
 * · 文件读不到（媒体库索引失效 / 文件被移走）；
 * · 容器或编码不被系统解码器支持（HEVC 10bit、AV1、Dolby Vision 这些）；
 * · 文件本身损坏；
 * · 解码器初始化超时。
 * 不把这些区分开，只能靠用户来回描述，根本没法修。
 *
 * 这里不依赖播放器，直接用 MediaExtractor 读轨道信息——即使播放失败也能读出来。
 */
object VideoDiagnostics {

    data class Probe(
        val container: String = "",
        val videoMime: String = "",
        val audioMime: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val bitrate: Int = 0,
        val trackCount: Int = 0,
        val note: String = "",
        /** 实际读成功的是哪一路：媒体库条目 / 文件路径 / 打不开 */
        val source: String = "",
        val failure: String = ""
    ) {
        val videoCodec: String get() = pretty(videoMime)
        val audioCodec: String get() = pretty(audioMime)
    }

    private fun pretty(mime: String): String = when {
        mime.isBlank() -> "无"
        mime == "video/avc" -> "H.264 (AVC)"
        mime == "video/hevc" -> "H.265 (HEVC)"
        mime == "video/av01" -> "AV1"
        mime == "video/x-vnd.on2.vp9" -> "VP9"
        mime == "video/x-vnd.on2.vp8" -> "VP8"
        mime == "video/mp4v-es" -> "MPEG-4"
        mime == "audio/mp4a-latm" -> "AAC"
        mime == "audio/opus" -> "Opus"
        mime == "audio/ac3" -> "AC-3"
        mime == "audio/eac3" -> "E-AC-3"
        mime == "audio/flac" -> "FLAC"
        mime == "audio/vorbis" -> "Vorbis"
        else -> mime
    }

    /** 读轨道信息。哪怕文件已经播不了，这一步通常还能成功。 */
    fun probe(ctx: Context, item: MediaItem): Probe {
        /*
         * 两路数据源都要试。
         *
         * 只试 content:// 是不够的：MediaStore 的 id 被系统重新分配、条目是从索引
         * 里重建出来的（id 是算出来的负数）时，这个 uri 指向的是一条不存在的行——
         * 要么直接抛异常，要么能打开但读出 0 条轨道。这两种表现都会让人误判成
         * 「文件坏了 / 编码不支持」，其实文件好好躺在硬盘上。
         * 所以 content:// 拿不到轨道时，再按 path + name 找到真实文件读一次。
         */
        val contentProbe = probeFrom(ctx, item, usePath = false)
        if (contentProbe.trackCount > 0) return contentProbe
        val fileProbe = probeFrom(ctx, item, usePath = true)
        if (fileProbe.trackCount > 0) {
            return fileProbe.copy(note = "媒体库地址读不出轨道，改用文件路径才读到")
        }
        // 两边都读不到轨道：优先报「连容器都打不开」的那一份，信息更有用
        return if (contentProbe.note.isNotBlank()) contentProbe else fileProbe
    }

    private fun probeFrom(ctx: Context, item: MediaItem, usePath: Boolean): Probe {
        val ex = MediaExtractor()
        try {
            val ok = runCatching {
                if (usePath) {
                    val abs = ThumbLoader.absolutePathOf(item) ?: return@runCatching false
                    ex.setDataSource(abs)
                } else if (item.uri.scheme == "file") {
                    val p = item.uri.path ?: return@runCatching false
                    ex.setDataSource(p)
                } else {
                    ex.setDataSource(ctx, item.uri, null)
                }
                true
            }.getOrDefault(false)
            if (!ok) {
                return Probe(
                    container = item.mime,
                    source = if (usePath) "文件路径" else "媒体库条目",
                    note = if (usePath) "文件路径也打不开（文件可能已不存在）"
                    else "连容器都打不开（媒体库地址失效或文件不存在）"
                )
            }

            var video = ""
            var audio = ""
            var w = 0
            var h = 0
            var br = 0
            for (i in 0 until ex.trackCount) {
                val f = runCatching { ex.getTrackFormat(i) }.getOrNull() ?: continue
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && video.isEmpty()) {
                    video = mime
                    w = f.getIntOr(MediaFormat.KEY_WIDTH, 0)
                    h = f.getIntOr(MediaFormat.KEY_HEIGHT, 0)
                    br = f.getIntOr(MediaFormat.KEY_BIT_RATE, 0)
                } else if (mime.startsWith("audio/") && audio.isEmpty()) {
                    audio = mime
                }
            }
            return Probe(
                container = item.mime,
                videoMime = video,
                audioMime = audio,
                width = if (w > 0) w else item.width,
                height = if (h > 0) h else item.height,
                bitrate = br,
                trackCount = ex.trackCount,
                source = if (usePath) "文件路径" else "媒体库条目",
                note = when {
                    ex.trackCount == 0 -> "容器能打开，但里面一条轨道都没有（文件是空的或只有外壳）"
                    video.isEmpty() -> "没有找到视频轨道（可能只有音频）"
                    else -> ""
                }
            )
        } catch (t: Throwable) {
            return Probe(note = "读取轨道信息失败：" + (t.message ?: t.javaClass.simpleName))
        } finally {
            runCatching { ex.release() }
        }
    }

    private fun MediaFormat.getIntOr(key: String, fallback: Int): Int =
        runCatching { if (containsKey(key)) getInteger(key) else fallback }.getOrDefault(fallback)

    /** 错误码 → 人话 */
    fun explain(what: Int, extra: Int): String = when {
        // what=0/extra=0 不是系统给的错误码，是「数据源根本没打开」时我们自己造的那一份
        what == 0 && extra == 0 ->
            "播放器连数据源都没打开（媒体库地址失效，文件本身多半还在）"
        what == MediaPlayer.MEDIA_ERROR_UNSUPPORTED || extra == MediaPlayer.MEDIA_ERROR_UNSUPPORTED ->
            "系统自带的解码器不支持这个文件的编码"
        what == MediaPlayer.MEDIA_ERROR_MALFORMED || extra == MediaPlayer.MEDIA_ERROR_MALFORMED ->
            "文件结构不完整或已损坏"
        extra == MediaPlayer.MEDIA_ERROR_IO ->
            "读不到文件内容（索引失效、文件被移动，或者存储暂时不可用）"
        extra == MediaPlayer.MEDIA_ERROR_TIMED_OUT ->
            "解码器初始化超时"
        what == MediaPlayer.MEDIA_ERROR_SERVER_DIED ->
            "系统媒体服务崩溃了一次"
        // MEDIA_ERROR_SYSTEM（0x80000000）是底层解码器初始化失败，系统自己也不知道细节
        extra == Int.MIN_VALUE ->
            "系统底层解码器初始化失败（多半是编码档次超出本机能力，或解码器已被占满）"
        else -> "播放器报了未知错误"
    }

    /** 播放失败时给用户看的一份说明：原因、这个文件的实际情况、可以怎么试 */

    fun report(ctx: Context, item: MediaItem, what: Int, extra: Int): String {
        val p = probe(ctx, item)
        val sb = StringBuilder()
        sb.append("这个文件播不了，原因大概率是下面某一条。\n\n")

        sb.append("【结论】\n")
        sb.append(explain(what, extra)).append("。\n")
        if (p.videoMime == "video/hevc" || p.videoMime == "video/av01") {
            sb.append("这类编码（").append(p.videoCodec).append("）经常只有部分机型支持，")
            sb.append("尤其是 10bit / HDR 版本；文件管理器能播，是因为它自带了解码器。\n")
        }
        if (p.note.isNotBlank()) sb.append(p.note).append("\n")

        sb.append("\n【文件】\n")
        sb.append("· 名称：").append(item.name).append("\n")
        sb.append("· 位置：").append(item.path.ifBlank { "（无路径信息）" }).append("\n")
        sb.append("· 磁盘上是否存在：")
            .append(if (ThumbLoader.absolutePathOf(item) != null) "在" else "找不到").append("\n")
        sb.append("· 大小：").append(item.sizeText).append("\n")
        sb.append("· 分辨率：").append(if (p.width > 0) "${p.width}×${p.height}" else item.resolution).append("\n")
        sb.append("· 时长：").append(item.durationText).append("\n")
        sb.append("· 容器：").append(p.container.ifBlank { item.mime }).append("\n")
        sb.append("· 视频编码：").append(p.videoCodec).append("\n")
        sb.append("· 音频编码：").append(p.audioCodec).append("\n")
        if (p.bitrate > 0) {
            sb.append("· 码率：").append(String.format(Locale.US, "%.1f Mbps", p.bitrate / 1_000_000f)).append("\n")
        }
        sb.append("· 轨道数：").append(p.trackCount).append("\n")
        sb.append("· 地址类型：").append(if (item.uri.scheme == "file") "本地文件" else "媒体库条目").append("\n")
        if (p.source.isNotBlank()) sb.append("· 实际读到的来源：").append(p.source).append("\n")

        sb.append("\n【可以先试试】\n")
        if (p.trackCount > 0) {
            sb.append("· 点下面的「用系统播放器打开」——如果它能播，说明是 Luma 这边的问题；\n")
            sb.append("· 如果它也播不了，基本就是这个编码本机不支持，文件本身是好的。")
        } else {
            sb.append("· 这个文件连轨道都读不出来，多半不是编码问题，先别折腾播放器；\n")
            sb.append("· 在文件管理器里确认一下这个文件还在不在、能不能被别的应用打开。")
        }
        return sb.toString()
    }
}
