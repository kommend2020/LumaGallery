package com.luma.gallery.data

import android.content.Context
import com.luma.gallery.model.MediaItem
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 媒体身份账本：**路径 → 当前 MediaStore id**。
 *
 * 为什么需要它：相册、文件夹、私密文件夹记的都是「媒体 id」。可是 MediaStore 的 id
 * 并不保证一辈子不变——被删掉重新扫描、清了媒体库缓存、`.nomedia` 隐藏后又恢复，
 * 同一个文件都可能拿到一个新 id。id 一变，所有引用就全部失配，
 * 表现就是「相册突然空了、文件夹少了几个、数量来回变」。
 *
 * 所以这里按「目录 + 文件名」记住每个文件最后一次见到的 id。
 * 每次刷新时比一比：同一个路径如果换了 id，就产出一条 旧→新 的映射，
 * 交给 [MediaRepository] 把相册、封面、私密文件夹里的旧 id 全改成新的。
 * 这样无论底层 id 怎么变，用户看到的东西都还在。
 */
object IdLedger {

    private const val FILE = "media_ids.json"

    @Volatile
    private var cache: MutableMap<String, Long>? = null

    /** 身份 key：相对目录 + 文件名，统一小写（手机存储不区分大小写） */
    fun keyOf(item: MediaItem): String {
        val dir = item.path.trim().trimEnd('/')
        val base = if (dir.isEmpty()) item.name else "$dir/${item.name}"
        return base.lowercase(Locale.ROOT)
    }

    @Synchronized
    fun load(ctx: Context): MutableMap<String, Long> {
        cache?.let { return it }
        val out = HashMap<String, Long>(256)
        val f = File(ctx.filesDir, FILE)
        if (f.exists() && f.length() > 0) {
            try {
                val root = JSONObject(f.readText())
                val ids = root.optJSONObject("ids")
                if (ids != null) {
                    val keys = ids.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        out[k] = ids.optLong(k, 0L)
                    }
                }
            } catch (_: Throwable) {
            }
        }
        cache = out
        return out
    }

    @Synchronized
    private fun persist(ctx: Context, map: Map<String, Long>) {
        try {
            val ids = JSONObject()
            for ((k, v) in map) ids.put(k, v)
            val root = JSONObject()
            root.put("v", 1)
            root.put("ids", ids)
            val f = File(ctx.filesDir, FILE)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(root.toString())
            if (f.exists()) f.delete()
            tmp.renameTo(f)
        } catch (_: Throwable) {
        }
    }

    /**
     * 用最新扫到的列表更新账本，返回「旧 id → 新 id」的映射。
     *
     * 只有同一个路径先后拿到不同 id 时才会产出映射，所以正常情况下是空表、零开销。
     * 负 id（`.nomedia` 目录里从磁盘补回来的条目）也记进去，
     * 这样它们以后被媒体库重新收录、拿到正 id 时同样能接上。
     */
    @Synchronized
    fun sync(ctx: Context, items: List<MediaItem>): Map<Long, Long> {
        val map = load(ctx)
        val remap = HashMap<Long, Long>()
        var dirty = false
        for (m in items) {
            if (m.id == 0L) continue
            val k = keyOf(m)
            val old = map[k]
            if (old == null) {
                map[k] = m.id
                dirty = true
            } else if (old != m.id) {
                // 同一个文件换了 id：把旧 id 上的引用迁到新 id 上
                if (!remap.containsKey(old)) remap[old] = m.id
                map[k] = m.id
                dirty = true
            }
        }
        if (dirty) persist(ctx, map)
        return remap
    }

    /** 清空账本（设置里「重建索引」时调用） */
    @Synchronized
    fun clear(ctx: Context) {
        cache = HashMap()
        File(ctx.filesDir, FILE).delete()
    }

    /** 账本里记录的文件数，仅用于诊断 */
    fun size(ctx: Context): Int = load(ctx).size
}
