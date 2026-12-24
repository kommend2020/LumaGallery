package com.luma.gallery.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.luma.gallery.model.MediaItem

/**
 * 分享到微信 / QQ / 相册等任意应用。
 *
 * 直接分享 MediaStore 的 content:// 地址，不复制文件、不经过 FileProvider；
 * 另外必须挂 ClipData，否则部分接收方（微信比较挑）拿不到读权限。
 */
object MediaShare {

    /** 被 .nomedia 隐藏的条目只有 file:// 地址，分享前换成 FileProvider 的 content:// */
    private fun shareableUri(ctx: Context, item: MediaItem): Uri {
        val uri = item.uri
        if (uri.scheme != "file") return uri
        val path = uri.path ?: return uri
        return try {
            androidx.core.content.FileProvider.getUriForFile(
                ctx, "${ctx.packageName}.fileprovider", java.io.File(path)
            )
        } catch (t: Throwable) {
            uri
        }
    }

    fun share(ctx: Context, items: List<MediaItem>) {
        if (items.isEmpty()) return
        if (items.size == 1) {
            val item = items[0]
            val uri = shareableUri(ctx, item)
            val type = item.mime.takeIf { it.isNotBlank() }
                ?: if (item.isVideo) "video/*" else "image/*"
            val intent = Intent(Intent.ACTION_SEND)
                .setType(type)
                .putExtra(Intent.EXTRA_STREAM, uri)
            send(ctx, intent, listOf(uri), "分享到")
            return
        }
        val uris = items.map { shareableUri(ctx, it) }
        val anyVideo = items.any { it.isVideo }
        val anyImage = items.any { !it.isVideo }
        val type = when {
            anyVideo && !anyImage -> "video/*"
            anyImage && !anyVideo -> "image/*"
            else -> "*/*"
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType(type)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
        send(ctx, intent, uris, "分享 ${uris.size} 项")
    }

    /** 分享刚保存出来的新文件（已经写进媒体库，直接给 uri） */
    fun shareUri(ctx: Context, uri: Uri, isVideo: Boolean) {
        val intent = Intent(Intent.ACTION_SEND)
            .setType(if (isVideo) "video/*" else "image/*")
            .putExtra(Intent.EXTRA_STREAM, uri)
        send(ctx, intent, listOf(uri), "分享到")
    }

    private fun send(ctx: Context, intent: Intent, uris: List<Uri>, title: String) {
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        var clip: ClipData? = null
        for (u in uris) {
            val item = ClipData.Item(u)
            if (clip == null) {
                clip = ClipData("luma", arrayOf("text/uri-list"), item)
            } else {
                clip.addItem(item)
            }
        }
        intent.clipData = clip
        try {
            ctx.startActivity(Intent.createChooser(intent, title))
        } catch (t: Throwable) {
            Toast.makeText(ctx, "没有可以接收分享的应用", Toast.LENGTH_SHORT).show()
        }
    }
}
