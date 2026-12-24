package com.luma.gallery.data

import android.os.Environment
import java.io.File
import java.util.Locale

/**
 * 直接从磁盘找媒体文件，**完全不经过 MediaStore**。
 *
 * 为什么要它：`.nomedia` 隐藏、媒体库索引被清、扫描没跑完，这几种情况下
 * 媒体库都查不到东西，但文件好端端躺在磁盘上。只要按目录扫一遍，
 * 私密文件夹里的相册就能原地重建出来。
 */
object DiskIndex {

    private val imageExt = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif")
    private val videoExt = setOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")

    /** 文件数上限，避免极端情况下扫太久 */
    private const val MAX_FILES = 40000
    private const val MAX_DEPTH = 8

    /**
     * 一次扫描的结果。
     * - [byName]：目录名（小写）→ 该目录下的媒体文件
     * - [byPath]：绝对目录 → 该目录下的媒体文件
     * - [hiddenDirs]：含 `.nomedia` 的目录（隐藏没关干净的线索）
     * - [count]：扫到的媒体文件总数
     */
    class Scan(
        val byName: Map<String, List<File>>,
        val byPath: Map<String, List<File>>,
        val hiddenDirs: Set<String>,
        val count: Int
    )

    @Suppress("DEPRECATION")
    fun storageRoot(): File? = Environment.getExternalStorageDirectory()

    fun scan(): Scan {
        val root = storageRoot() ?: return Scan(emptyMap(), emptyMap(), emptySet(), 0)
        val byName = HashMap<String, MutableList<File>>()
        val byPath = LinkedHashMap<String, MutableList<File>>()
        val hidden = LinkedHashSet<String>()
        var count = 0

        val stack = ArrayDeque<Pair<File, Int>>()
        stack.addLast(root to 0)
        while (stack.isNotEmpty()) {
            val (dir, depth) = stack.removeLast()
            val children = try {
                dir.listFiles()
            } catch (_: Throwable) {
                null
            } ?: continue
            for (f in children) {
                if (f.isDirectory) {
                    val n = f.name
                    if (n.startsWith(".")) continue
                    // 应用私有目录、系统目录不参与
                    if (depth == 0 && (n.equals("Android", true) || n.equals("LOST.DIR", true))) continue
                    if (depth > MAX_DEPTH) continue
                    stack.addLast(f to depth + 1)
                    continue
                }
                if (f.name == ".nomedia") {
                    hidden.add(dir.absolutePath)
                    continue
                }
                if (f.name.startsWith(".")) continue
                val ext = f.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in imageExt && ext !in videoExt) continue
                if (count >= MAX_FILES) continue
                count++
                byName.getOrPut(dir.name.lowercase(Locale.ROOT)) { mutableListOf() }.add(f)
                byPath.getOrPut(dir.absolutePath) { mutableListOf() }.add(f)
            }
        }
        return Scan(byName, byPath, hidden, count)
    }

    fun isVideo(f: File): Boolean =
        f.name.substringAfterLast('.', "").lowercase(Locale.ROOT) in videoExt

    fun mimeOf(f: File): String {
        val ext = f.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (isVideo(f)) {
            return when (ext) {
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "3gp" -> "video/3gpp"
                "mov" -> "video/quicktime"
                else -> "video/mp4"
            }
        }
        return when (ext) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            else -> "image/jpeg"
        }
    }
}
