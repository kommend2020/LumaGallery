package com.luma.gallery.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.luma.gallery.model.MediaItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class UserAlbum(
    val id: Long,
    var name: String,
    var coverId: Long,
    val createdAt: Long,
    val mediaIds: MutableSet<Long> = LinkedHashSet(),
    /** 所属文件夹，0 表示根目录 */
    var folderId: Long = 0L
)

/** 文件夹：可以放在别的文件夹里（parentId 指向父文件夹，0 为根） */
data class AlbumFolder(
    val id: Long,
    var name: String,
    var parentId: Long,
    val createdAt: Long,
    /**
     * 由「整合相册」自动生成时记下的真实目录（相对存储根，如 `A/B`）。
     * 空串 = 用户自己建的普通文件夹。
     *
     * 只作来源说明，不参与归属计算——相册的归属仍然是它自己的 folderId，
     * 所以解散时只要把这些 folderId 改回父级即可，手机里的文件一根汗毛都不动。
     */
    var sourcePath: String = ""
)

/**
 * 系统相册（MediaStore 里的 bucket，比如「相机」「截图」「WeiXin」）在 Luma 内的整理记录。
 *
 * 为什么只记一条而不是给每张照片打标签：
 * 一个 bucket 就是手机里的一个真实文件夹，成员是实时从媒体库算出来的。
 * 所以只要记住「bucket -> 应用内文件夹」这一条映射，之后新拍的照片会自动跟着归属，
 * 既不用写 N 条记录，也不会因为新增/删除单张照片而失配。
 * 这个记录纯粹存在 Luma 私有目录，**不会移动、重命名或修改手机里的任何文件**。
 */
data class BucketTag(
    /** 形如 bucket:123456，与相册页的 AlbumRef.key 一致 */
    val key: String,
    /** 应用内所属文件夹，0 = 根目录 */
    var folderId: Long = 0L,
    /** 应用内显示名；空串表示沿用系统的相册名 */
    var alias: String = "",
    /** 应用内自定义封面（媒体 id）；0 = 用相册里的第一张 */
    var coverId: Long = 0L,
    /**
     * 最后一次见到的系统相册名。目录暂时不可用（比如被 .nomedia 藏起来）时，
     * 相册仍然要留在列表里，这时候就拿这个名字顶上，不至于显示成「未命名」。
     */
    var lastKnownName: String = "",
    /**
     * 额外「加进这个系统相册」的照片/视频 id。
     *
     * 系统相册原本的成员是「谁的文件夹在这个目录里谁就属于它」，位置决定归属。
     * 但用户在 Luma 里看到一个系统相册，点「添加到相册」选中它时，
     * 不能为了加进去就去移动手机里的文件——所以这里补一层引用集合：
     * 真正的归属仍然是目录，额外的引用只让这张图**也出现在**这个相册里，
     * 文件一份都不多存。这样应用内新建的相册和系统相册在「能不能装东西」上就一致了。
     */
    var extraIds: MutableSet<Long> = LinkedHashSet()
)

/**
 * 启动时从磁盘读回来的那份索引，附带「写入它时媒体库的指纹」。
 *
 * 指纹一起存下来，下次启动就能先做一次只有两列的轻量查询：
 * 对得上说明手机里的照片没变过，整个媒体库一行都不用重扫。
 */
class IndexSnapshot(val items: List<MediaItem>, val sig: Long)

/**
 * 轻量持久化层：用 JSON 文件缓存媒体索引、用户相册、文件夹、感知哈希。
 * 目的：第二次启动时无需等待系统媒体库回传即可秒开。
 */
object LumaStore {

    private const val INDEX_FILE = "media_index.json"
    private const val INDEX_BIN = "media_index.bin"
    private const val ALBUM_FILE = "albums.json"
    private const val FOLDER_FILE = "folders.json"
    private const val BUCKET_FILE = "bucket_tags.json"
    private const val HASH_FILE = "hashes.json"

    /** 二进制索引的魔数与版本号：格式一变就让旧文件自然失效，走一次全量重建 */
    private const val BIN_MAGIC = 0x4C4D4131   // "LMA1"
    private const val BIN_VERSION = 1

    private fun file(ctx: Context, name: String) = File(ctx.filesDir, name)

    private fun writeAtomic(ctx: Context, name: String, content: String) {
        val f = file(ctx, name)
        val tmp = File(f.parentFile, "$name.tmp")
        tmp.writeText(content)
        if (f.exists()) f.delete()
        tmp.renameTo(f)
    }

    // ---------------- 媒体索引 ----------------

    /**
     * 缓存里的 uri **必须**保留原来的 scheme。
     *
     * 以前这里一律用 `ContentUris.withAppendedId` 重建 content://，于是
     * 「媒体库里已经不存在、靠读磁盘补回来的」条目（私密文件夹里的全部内容
     * 都是这种）下次启动就变成了一个指向不存在行的 content://：
     * 缩略图读不出来、宽度高度为 0 又被「隐藏打不开的媒体」判成坏图藏起来，
     * 于是「刚打开只剩一小部分，刷新/修复一下才慢慢多起来」。
     * 现在多存一位 `file` 标记，读回来直接用 File uri。
     */
    fun loadIndex(ctx: Context): List<MediaItem> {
        val f = file(ctx, INDEX_FILE)
        if (!f.exists() || f.length() == 0L) return emptyList()
        return try {
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<MediaItem>(arr.length())
            for (i in 0 until arr.length()) {
                val a = arr.optJSONArray(i) ?: continue
                if (a.length() < 13) continue
                val id = a.getLong(0)
                val isVideo = a.getInt(1) == 1
                val name = a.getString(4)
                val path = if (a.length() > 13) a.getString(13) else ""
                val baseUri: Uri = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val markedFile = a.length() > 14 && a.getInt(14) == 1
                // 旧格式没有标记位：宽高为空的条目多半就是读盘补回来的，文件还在就按文件读
                val looksDisk = !markedFile && a.length() <= 14 && path.isNotBlank()
                val diskFile = if (markedFile || looksDisk) fileOf(path, name) else null
                val uri = diskFile?.let { Uri.fromFile(it) }
                    ?: ContentUris.withAppendedId(baseUri, id)
                out.add(
                    MediaItem(
                        id = id,
                        uri = uri,
                        isVideo = isVideo,
                        bucketId = a.getLong(2),
                        bucketName = a.getString(3),
                        name = name,
                        dateTaken = a.getLong(5),
                        dateAdded = a.getLong(6),
                        dateModified = a.getLong(7),
                        size = a.getLong(8),
                        width = a.getInt(9),
                        height = a.getInt(10),
                        duration = a.getLong(11),
                        mime = a.getString(12),
                        path = path
                    )
                )
            }
            out
        } catch (t: Throwable) {
            emptyList()
        }
    }

    /** 由「相对目录 + 文件名」还原磁盘上的文件（不存在就返回 null） */
    @Suppress("DEPRECATION")
    private fun fileOf(rel: String, name: String): File? {
        if (name.isBlank()) return null
        val p = rel.trim()
        if (p.isBlank()) return null
        val root = android.os.Environment.getExternalStorageDirectory().absolutePath
        val abs = if (p.startsWith("/")) p.trimEnd('/') else "$root/${p.trimEnd('/')}"
        val direct = File(abs, name)
        if (direct.isFile && direct.length() > 0) return direct
        val alt = File(root, p.trimEnd('/') + "/" + name)
        if (alt.isFile && alt.length() > 0) return alt
        return null
    }

    fun saveIndex(ctx: Context, items: List<MediaItem>) {
        try {
            val root = JSONObject()
            root.put("v", 1)
            val arr = JSONArray()
            for (m in items) {
                val a = JSONArray()
                a.put(m.id)
                a.put(if (m.isVideo) 1 else 0)
                a.put(m.bucketId)
                a.put(m.bucketName)
                a.put(m.name)
                a.put(m.dateTaken)
                a.put(m.dateAdded)
                a.put(m.dateModified)
                a.put(m.size)
                a.put(m.width)
                a.put(m.height)
                a.put(m.duration)
                a.put(m.mime)
                a.put(m.path)
                // 第 14 位：这条是从磁盘读的（file://）还是媒体库的（content://）。
                // 不存这一位，重启后私密内容会退化成一堆打不开的 content:// 地址
                a.put(if (m.uri.scheme == "file") 1 else 0)
                arr.put(a)
            }
            root.put("items", arr)
            writeAtomic(ctx, INDEX_FILE, root.toString())
        } catch (_: Throwable) {
        }
    }

    // ---------------- 媒体索引（二进制版，启动走的就是这一条） ----------------

    /**
     * 二进制索引。
     *
     * 为什么不用 JSON：一万多条媒体写成 JSON 是四五 MB 的字符串，`org.json` 解析要
     * 一个字段一个字段地建对象、建字符串，冷启动时这段在主路径上要花一秒以上——
     * 用户看到的就是「打开应用先转一会儿」。二进制是定长读写 + 一次 UTF-8 解码，
     * 同样的数据几十毫秒就读完，并且**不做任何 stat**：文件在不在，等真正要读图时再说。
     *
     * 返回 null 表示没有可用缓存（第一次启动 / 升级后的旧格式 / 文件损坏），
     * 调用方退回 JSON 或全量扫描。
     */
    fun loadIndexBin(ctx: Context): IndexSnapshot? {
        val f = file(ctx, INDEX_BIN)
        if (!f.exists() || f.length() < 24) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(f), 1 shl 16)).use { input ->
                if (input.readInt() != BIN_MAGIC) return null
                if (input.readInt() != BIN_VERSION) return null
                val sig = input.readLong()
                val count = input.readInt()
                if (count < 0 || count > 500_000) return null
                val out = ArrayList<MediaItem>(count)
                for (i in 0 until count) {
                    val id = input.readLong()
                    val flags = input.readInt()
                    val bucketId = input.readLong()
                    val bucketName = input.readStr()
                    val name = input.readStr()
                    val dateTaken = input.readLong()
                    val dateAdded = input.readLong()
                    val dateModified = input.readLong()
                    val size = input.readLong()
                    val width = input.readInt()
                    val height = input.readInt()
                    val duration = input.readLong()
                    val mime = input.readStr()
                    val path = input.readStr()
                    val isVideo = flags and 1 != 0
                    val fromDisk = flags and 2 != 0
                    val uri: Uri = run {
                        val base = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        val disk = if (fromDisk) filePathOf(path, name) else null
                        // 磁盘条目拼不出路径时不要丢这一条：退回 content:// 地址，
                        // 相册和私密里的引用照样还在，只是这张图会走「打不开」那条兜底
                        if (disk != null) Uri.fromFile(disk)
                        else ContentUris.withAppendedId(base, id)
                    }
                    out.add(
                        MediaItem(
                            id = id,
                            uri = uri,
                            isVideo = isVideo,
                            bucketId = bucketId,
                            bucketName = bucketName,
                            name = name,
                            dateTaken = dateTaken,
                            dateAdded = dateAdded,
                            dateModified = dateModified,
                            size = size,
                            width = width,
                            height = height,
                            duration = duration,
                            mime = mime,
                            path = path
                        )
                    )
                }
                IndexSnapshot(out, sig)
            }
        } catch (t: Throwable) {
            null
        }
    }

    fun saveIndexBin(ctx: Context, items: List<MediaItem>, sig: Long) {
        try {
            val f = file(ctx, INDEX_BIN)
            val tmp = File(f.parentFile, "$INDEX_BIN.tmp")
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 1 shl 16)).use { o ->
                o.writeInt(BIN_MAGIC)
                o.writeInt(BIN_VERSION)
                o.writeLong(sig)
                o.writeInt(items.size)
                for (m in items) {
                    o.writeLong(m.id)
                    var flags = 0
                    if (m.isVideo) flags = flags or 1
                    if (m.uri.scheme == "file") flags = flags or 2
                    o.writeInt(flags)
                    o.writeLong(m.bucketId)
                    o.writeStr(m.bucketName)
                    o.writeStr(m.name)
                    o.writeLong(m.dateTaken)
                    o.writeLong(m.dateAdded)
                    o.writeLong(m.dateModified)
                    o.writeLong(m.size)
                    o.writeInt(m.width)
                    o.writeInt(m.height)
                    o.writeLong(m.duration)
                    o.writeStr(m.mime)
                    o.writeStr(m.path)
                }
            }
            if (f.exists()) f.delete()
            if (!tmp.renameTo(f)) return
            // 二进制写成功之后旧的 JSON 索引就没有用了：留着只会占几 MB，
            // 而且下次读到的是一份过期的数据（删掉的文件还在里面）
            file(ctx, INDEX_FILE).delete()
        } catch (_: Throwable) {
            // 磁盘满 / 权限异常：缓存写不进去就算了，下次启动退化成全量扫描
        }
    }

    private fun DataOutputStream.writeStr(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        writeInt(b.size)
        if (b.isNotEmpty()) write(b)
    }

    private fun DataInputStream.readStr(): String {
        val n = readInt()
        if (n <= 0) return ""
        if (n > 1 shl 16) throw IllegalStateException("bad string")
        val b = ByteArray(n)
        readFully(b)
        return String(b, Charsets.UTF_8)
    }

    /**
     * 由「相对目录 + 文件名」拼出文件对象，**不判断存在性**。
     *
     * 老版本这里每个条目要做两次 `isFile`：私密里挂几千条时，光是这些系统调用
     * 就要几百毫秒。文件早就不在的条目会在读缩略图 / 打开大图时自然失败，
     * 那时候再把它标成坏图，代价比启动时全量 stat 一遍低得多。
     */
    private fun filePathOf(rel: String, name: String): File? {
        if (name.isBlank()) return null
        val p = rel.trim()
        if (p.isBlank()) return null
        val root = Environment.getExternalStorageDirectory().absolutePath
        val abs = if (p.startsWith("/")) p.trimEnd('/') else "$root/${p.trimEnd('/')}"
        return File(abs, name)
    }

    // ---------------- 用户相册 ----------------

    fun loadAlbums(ctx: Context): MutableList<UserAlbum> {
        val f = file(ctx, ALBUM_FILE)
        if (!f.exists()) return mutableListOf()
        return try {
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("albums") ?: return mutableListOf()
            val out = ArrayList<UserAlbum>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val album = UserAlbum(
                    id = o.optLong("id", 0),
                    name = o.optString("name", "相册"),
                    coverId = o.optLong("cover", 0),
                    createdAt = o.optLong("created", 0),
                    folderId = o.optLong("folder", 0)
                )
                val ids = o.optJSONArray("ids")
                if (ids != null) for (k in 0 until ids.length()) album.mediaIds.add(ids.getLong(k))
                out.add(album)
            }
            out
        } catch (_: Throwable) {
            mutableListOf()
        }
    }

    fun saveAlbums(ctx: Context, albums: List<UserAlbum>) {
        try {
            val root = JSONObject()
            val arr = JSONArray()
            for (album in albums) {
                val o = JSONObject()
                o.put("id", album.id)
                o.put("name", album.name)
                o.put("cover", album.coverId)
                o.put("created", album.createdAt)
                o.put("folder", album.folderId)
                val ids = JSONArray()
                for (mid in album.mediaIds) ids.put(mid)
                o.put("ids", ids)
                arr.put(o)
            }
            root.put("albums", arr)
            writeAtomic(ctx, ALBUM_FILE, root.toString())
        } catch (_: Throwable) {
        }
    }

    // ---------------- 文件夹 ----------------

    fun loadFolders(ctx: Context): MutableList<AlbumFolder> {
        val f = file(ctx, FOLDER_FILE)
        if (!f.exists() || f.length() == 0L) return mutableListOf()
        return try {
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("folders") ?: return mutableListOf()
            val out = ArrayList<AlbumFolder>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    AlbumFolder(
                        id = o.optLong("id", 0),
                        name = o.optString("name", "文件夹"),
                        parentId = o.optLong("parent", 0),
                        createdAt = o.optLong("created", 0),
                        sourcePath = o.optString("src", "")
                    )
                )
            }
            out
        } catch (_: Throwable) {
            mutableListOf()
        }
    }

    fun saveFolders(ctx: Context, folders: List<AlbumFolder>) {
        try {
            val root = JSONObject()
            val arr = JSONArray()
            for (folder in folders) {
                val o = JSONObject()
                o.put("id", folder.id)
                o.put("name", folder.name)
                o.put("parent", folder.parentId)
                o.put("created", folder.createdAt)
                if (folder.sourcePath.isNotBlank()) o.put("src", folder.sourcePath)
                arr.put(o)
            }
            root.put("folders", arr)
            writeAtomic(ctx, FOLDER_FILE, root.toString())
        } catch (_: Throwable) {
        }
    }

    // ---------------- 系统相册的应用内归档 ----------------

    fun loadBucketTags(ctx: Context): MutableList<BucketTag> {
        val f = file(ctx, BUCKET_FILE)
        if (!f.exists() || f.length() == 0L) return mutableListOf()
        return try {
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("tags") ?: return mutableListOf()
            val out = ArrayList<BucketTag>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("key", "")
                if (key.isBlank()) continue
                val extra = LinkedHashSet<Long>()
                o.optJSONArray("extra")?.let { arr2 ->
                    for (k in 0 until arr2.length()) extra.add(arr2.optLong(k))
                }
                out.add(
                    BucketTag(
                        key = key,
                        folderId = o.optLong("folder", 0),
                        alias = o.optString("alias", ""),
                        coverId = o.optLong("cover", 0),
                        lastKnownName = o.optString("name", ""),
                        extraIds = extra
                    )
                )
            }
            out
        } catch (_: Throwable) {
            mutableListOf()
        }
    }

    fun saveBucketTags(ctx: Context, tags: List<BucketTag>) {
        try {
            val root = JSONObject()
            val arr = JSONArray()
            for (tag in tags) {
                // 没有实际信息的记录不用落盘
                if (tag.folderId == 0L && tag.alias.isBlank() && tag.coverId == 0L &&
                    tag.lastKnownName.isBlank() && tag.extraIds.isEmpty()
                ) continue
                val o = JSONObject()
                o.put("key", tag.key)
                o.put("folder", tag.folderId)
                o.put("alias", tag.alias)
                o.put("cover", tag.coverId)
                if (tag.lastKnownName.isNotBlank()) o.put("name", tag.lastKnownName)
                if (tag.extraIds.isNotEmpty()) {
                    val ea = JSONArray()
                    tag.extraIds.forEach { ea.put(it) }
                    o.put("extra", ea)
                }
                arr.put(o)
            }
            root.put("tags", arr)
            writeAtomic(ctx, BUCKET_FILE, root.toString())
        } catch (_: Throwable) {
        }
    }

    // ---------------- 感知哈希 ----------------

    fun loadHashes(ctx: Context): HashMap<String, Long> {
        val map = HashMap<String, Long>()
        val f = file(ctx, HASH_FILE)
        if (!f.exists()) return map
        try {
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("h") ?: return map
            for (i in 0 until arr.length()) {
                val pair = arr.optJSONArray(i) ?: continue
                map[pair.getString(0)] = pair.getLong(1)
            }
        } catch (_: Throwable) {
        }
        return map
    }

    fun saveHashes(ctx: Context, map: Map<String, Long>) {
        try {
            val root = JSONObject()
            val arr = JSONArray()
            for ((k, v) in map) {
                val pair = JSONArray()
                pair.put(k)
                pair.put(v)
                arr.put(pair)
            }
            root.put("h", arr)
            writeAtomic(ctx, HASH_FILE, root.toString())
        } catch (_: Throwable) {
        }
    }

    /** 只清重复检测的指纹缓存，不动相册和文件夹 */
    fun clearHashes(ctx: Context) {
        file(ctx, HASH_FILE).delete()
    }

    fun clearAll(ctx: Context) {
        listOf(INDEX_FILE, INDEX_BIN, ALBUM_FILE, FOLDER_FILE, BUCKET_FILE, HASH_FILE).forEach {
            file(ctx, it).delete()
        }
    }
}
