package com.luma.gallery.data

import android.content.Context
import com.luma.gallery.model.MediaItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 最后一次「相似项」扫描结果的落盘。
 *
 * 以前结果只放在内存里（[DuplicateSession]），杀进程就没了，于是每次重开应用
 * 点主界面那个按钮都得重新扫一遍——整库几千张，扫一次几十秒。
 *
 * 这里只存「组 key + 成员 id」，不存整条媒体信息：
 * - 文件被删了：读回来时在媒体库里查不到这个 id，自动从组里剔掉，
 *   不会出现「点删除却删到别的文件」；
 * - 文件改了名字 / 换了目录：id 还在，读回来仍是最新的路径与大小；
 * - 只保留最后一次：同一个文件每次覆盖写，扫出空结果就把文件删掉，
 *   不会在应用私有目录里越攒越多。
 *
 * 只写本机应用私有目录，不联网。
 */
object DuplicateStore {

    private const val FILE = "duplicates.json"
    private const val VERSION = 1

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    fun save(ctx: Context, groups: List<DuplicateGroup>) {
        try {
            val f = file(ctx)
            val real = groups.filter { it.items.size >= 2 }
            if (real.isEmpty()) {
                // 没有结果就不要留旧文件：留着只会在下次打开时显示一批已经处理完的组
                if (f.exists()) f.delete()
                return
            }
            val root = JSONObject()
            root.put("v", VERSION)
            root.put("at", System.currentTimeMillis())
            val arr = JSONArray()
            for (g in real) {
                val o = JSONObject()
                o.put("key", g.key)
                val ids = JSONArray()
                for (m in g.items) ids.put(m.id)
                o.put("ids", ids)
                arr.put(o)
            }
            root.put("groups", arr)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(root.toString())
            if (f.exists()) f.delete()
            tmp.renameTo(f)
        } catch (_: Throwable) {
        }
    }

    /**
     * 读回最后一次结果，并用当前媒体库把 id 还原成条目。
     * 媒体库里已经不存在的 id 直接丢掉——宁可这组少一张，也不能拿失效的 id 去删文件。
     */
    fun load(ctx: Context, repo: MediaRepository): List<DuplicateGroup> {
        val f = file(ctx)
        if (!f.exists() || f.length() == 0L) return emptyList()
        // 媒体库还没读出来就返回空，但**不能删文件**：
        // 这时候所有 id 都查不到，会被误判成「这些文件都已经被删了」
        if (repo.items.isEmpty()) return emptyList()
        return try {
            val arr = JSONObject(f.readText()).optJSONArray("groups") ?: return emptyList()
            // 先把所有 id 收集起来，一次查完，避免逐条扫索引
            val raw = ArrayList<Pair<Long, LongArray>>(arr.length())
            val allIds = ArrayList<Long>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val idsArr = o.optJSONArray("ids") ?: continue
                val ids = LongArray(idsArr.length()) { idsArr.optLong(it, 0L) }
                if (ids.size < 2) continue
                raw.add(o.optLong("key", 0L) to ids)
                allIds.addAll(ids.toList())
            }
            if (raw.isEmpty()) {
                f.delete()
                return emptyList()
            }
            val alive = repo.itemsByIds(allIds).associateBy { it.id }
            val seen = HashSet<Long>()
            val out = ArrayList<DuplicateGroup>(raw.size)
            for ((key, ids) in raw) {
                val items = ArrayList<MediaItem>(ids.size)
                for (id in ids) {
                    if (!seen.add(id)) continue
                    items.add(alive[id] ?: continue)
                }
                if (items.size >= 2) {
                    out.add(DuplicateGroup(if (key != 0L) key else items[0].id, items))
                }
            }
            // 有组因为文件被删而不成立了：顺手把文件重写一遍，不留下没用的数据
            if (out.size != arr.length()) save(ctx, out)
            if (out.isEmpty()) {
                f.delete()
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }
}
