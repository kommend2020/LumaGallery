package com.luma.gallery.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.luma.gallery.model.MediaItem
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把编辑后的成品写回相册。
 *
 * - 默认「另存副本」：写进原图所在目录，文件名加后缀，原图一个字节都不动
 * - 可选「覆盖原图」：尽量就地覆盖，系统不允许时（Android 10+ 对别的应用创建的媒体
 *   有写保护）返回 false，由界面提示用户改存副本
 * - 视频统一先导出到 cacheDir，再 publish 进媒体库，最后删掉临时文件
 *
 * 写入失败时不再「静默返回 null」：所有候选目录都会试一遍，
 * 每一步的真实异常都记在 [lastError] 里，界面可以原样告诉用户。
 */
object MediaExport {

    /** 最近一次写入失败的原因（按目录列出），成功时为 null */
    @Volatile
    var lastError: String? = null
        private set

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /** 原文件所在目录（相对存储根，带结尾斜杠）。老系统拿不到就退回 DCIM/Luma。 */
    private fun relativeDirOf(item: MediaItem): String {
        var rel = item.path.trim().trimEnd('/')
        if (rel.startsWith("/")) {
            // 有些机型把绝对路径写进了 RELATIVE_PATH，这里裁掉存储根
            @Suppress("DEPRECATION")
            val root = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
            if (rel.length > root.length && rel.startsWith(root, ignoreCase = true)) {
                rel = rel.substring(root.length).trimStart('/')
            } else {
                rel = ""
            }
        }
        if (rel.isEmpty()) return "DCIM/Luma/"
        // 去掉可能残留的 Android/data 之类不可写目录，交给后面的候选兜底
        return "$rel/"
    }

    private fun baseName(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    private fun extOf(name: String, fallback: String): String {
        val dot = name.lastIndexOf('.')
        if (dot in 0 until name.length - 1) {
            val e = name.substring(dot + 1).lowercase(Locale.US)
            if (e in setOf("jpg", "jpeg", "png", "webp", "heic", "heif")) return e
        }
        return fallback
    }

    fun newImageName(item: MediaItem, tag: String): String {
        val ext = extOf(item.name, "jpg")
        return "${baseName(item.name)}_${tag}_${stamp()}.$ext"
    }

    fun newVideoName(item: MediaItem, tag: String): String {
        val ext = extOf(item.name, "mp4").let { if (it in setOf("mp4", "mkv", "webm")) it else "mp4" }
        return "${baseName(item.name)}_${tag}_${stamp()}.$ext"
    }

    /** 另存一份图片副本，返回新媒体库里这条记录的 uri */
    fun saveImageCopy(ctx: Context, src: MediaItem, bitmap: Bitmap, tag: String = "编辑"): Uri? {
        lastError = null
        val name = newImageName(src, tag)
        val mime = when (extOf(name, "jpg")) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        val quality = if (mime == "image/png") 100 else 95
        val errors = ArrayList<String>()
        for (dir in candidateDirs(src, false)) {
            val err = StringBuilder()
            val uri = insert(
                ctx = ctx,
                isVideo = false,
                relativePath = dir,
                displayName = name,
                mime = mime,
                errorOut = err
            ) { out -> bitmap.compress(compressOf(mime), quality, out) }
            if (uri != null) return uri
            errors.add("$dir：${err.ifBlank { "系统拒绝写入" }}")
        }
        lastError = errors.joinToString("\n")
        return null
    }

    private fun compressOf(mime: String) = when (mime) {
        "image/png" -> Bitmap.CompressFormat.PNG
        "image/webp" -> Bitmap.CompressFormat.WEBP
        else -> Bitmap.CompressFormat.JPEG
    }

    /** 就地覆盖原图；成功返回 true */
    fun overwriteImage(ctx: Context, src: MediaItem, bitmap: Bitmap): Boolean {
        return try {
            val mime = src.mime.ifBlank { "image/jpeg" }
            ctx.contentResolver.openOutputStream(src.uri, "wt")?.use { out ->
                bitmap.compress(compressOf(mime), 95, out)
                out.flush()
            } ?: return false
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** 优先写回原目录，不行就依次退到 DCIM/Luma、Movies/Luma */
    private fun candidateDirs(src: MediaItem, video: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        val origin = relativeDirOf(src)
        if (origin.isNotBlank()) out.add(origin)
        out.add("DCIM/Luma/")
        if (video) out.add("Movies/Luma/") else out.add("Pictures/Luma/")
        return out.toList()
    }

    /**
     * 把导出的视频文件收进媒体库；成功后删掉临时文件。
     * [forceFallbackDir] = true 时跳过原目录，直接写 Luma 自己的目录（重试用）。
     */
    fun publishVideo(
        ctx: Context,
        src: MediaItem,
        temp: File,
        tag: String = "剪辑",
        forceFallbackDir: Boolean = false
    ): Uri? {
        lastError = null
        if (!temp.exists()) {
            lastError = "找不到转码后的临时文件"
            return null
        }
        if (temp.length() <= 0L) {
            lastError = "转码输出是空文件"
            return null
        }
        val name = newVideoName(src, tag)
        val mime = if (name.endsWith(".webm")) "video/webm" else "video/mp4"
        val dirs = if (forceFallbackDir) {
            listOf("DCIM/Luma/", "Movies/Luma/")
        } else {
            candidateDirs(src, true)
        }
        val errors = ArrayList<String>()
        for (dir in dirs.distinct()) {
            val err = StringBuilder()
            val uri = insert(
                ctx = ctx,
                isVideo = true,
                relativePath = dir,
                displayName = name,
                mime = mime,
                errorOut = err
            ) { out -> temp.inputStream().use { it.copyTo(out) } }
            if (uri != null) {
                temp.delete()
                return uri
            }
            errors.add("$dir → ${err.ifBlank { "系统拒绝写入" }}")
        }
        lastError = errors.joinToString("\n")
        return null
    }

    private fun normalizeDir(dir: String): String {
        val d = dir.trim().trimStart('/').trimEnd('/')
        return if (d.isEmpty()) "" else "$d/"
    }

    private fun insert(
        ctx: Context,
        isVideo: Boolean,
        relativePath: String,
        displayName: String,
        mime: String,
        errorOut: StringBuilder? = null,
        writer: (OutputStream) -> Unit
    ): Uri? {
        val resolver = ctx.contentResolver
        val dir = normalizeDir(relativePath)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collections = ArrayList<Uri>(2)
            collections.add(
                if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            )
            collections.add(
                if (isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            )
            var lastException: Throwable? = null
            for (collection in collections) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    if (dir.isNotEmpty()) put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = try {
                    resolver.insert(collection, values)
                } catch (t: Throwable) {
                    lastException = t
                    null
                }
                if (uri == null) continue
                return try {
                    resolver.openOutputStream(uri)?.use { out ->
                        writer(out)
                        out.flush()
                    } ?: throw IllegalStateException("openOutputStream 返回 null")
                    val done = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(uri, done, null, null)
                    uri
                } catch (t: Throwable) {
                    lastException = t
                    runCatching { resolver.delete(uri, null, null) }
                    null
                }
            }
            errorOut?.append(describe(lastException))
            return null
        }

        // Android 9 及以下：直接写文件 + 通知媒体扫描
        return try {
            @Suppress("DEPRECATION")
            val root = Environment.getExternalStorageDirectory()
            val target = File(File(root, dir), displayName)
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            FileOutputStream(target).use { out ->
                writer(out)
                out.flush()
            }
            MediaScannerConnection.scanFile(
                ctx, arrayOf(target.absolutePath), arrayOf(mime), null
            )
            Uri.fromFile(target)
        } catch (t: Throwable) {
            errorOut?.append(describe(t))
            null
        }
    }

    private fun describe(t: Throwable?): String {
        if (t == null) return "系统没有返回可写入的地址"
        val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return "${t.javaClass.simpleName}: $msg"
    }
}
