package com.luma.gallery.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 明信片备注。
 *
 * 一个小到不需要数据库的东西：一张图一条备注 + 样式 + 字号 + 字体。
 * 存在 filesDir/postcards.json 里，按媒体 id 索引（id 在 MediaStore 里是稳定的，
 * 重装应用之前不会变；真变了也只是这一条备注失联，不会影响别的东西）。
 */
class Postcard(
    var text: String = "",
    var style: Int = 0,
    var fontSize: Float = 15f,
    var font: Int = 0,
    /** 备注写在哪一面：0 正面、1 背面、2 两面都写 */
    var side: Int = 2
) {
    val hasText: Boolean get() = text.isNotBlank()
}

object PostcardStore {

    private val map = HashMap<Long, Postcard>()
    private var loaded = false

    /** 每次改动 +1，界面拿它判断要不要刷新角标 */
    var version: Int = 0
        private set

    private fun file(ctx: Context): File = File(ctx.applicationContext.filesDir, "postcards.json")

    private fun ensure(ctx: Context) {
        if (loaded) return
        loaded = true
        val f = file(ctx)
        if (!f.exists()) return
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optLong("id", 0L)
                if (id == 0L) continue
                map[id] = Postcard(
                    text = o.optString("text", ""),
                    style = o.optInt("style", 0),
                    fontSize = o.optDouble("size", 15.0).toFloat(),
                    font = migrateFont(o.optInt("font", 0), o.optInt("fv", 0)),
                    side = o.optInt("side", 2)
                )
            }
        }
    }

    /**
     * 字体编号的迁移。
     *
     * 字体表改过两回：
     * · fv 0（没有这个字段）：默认 / 衬线 / 等宽
     * · fv 1：宋 / 疏宋 / 粗宋 / 黑 / 疏黑 / 粗黑
     * · fv 2：宋体 / 黑体 / 毛笔 / 行书 / 圆体 / 硬笔
     *
     * 旧编号一律折算到「骨架最接近」的那一档：疏排和加粗都退回同族的常规体。
     */
    private fun migrateFont(font: Int, fv: Int): Int {
        if (fv >= 2) return font
        return if (fv == 0) {
            when (font) {
                2 -> 1   // 等宽 → 黑体
                else -> 0
            }
        } else {
            when (font) {
                3, 4, 5 -> 1  // 黑 / 疏黑 / 粗黑 → 黑体
                else -> 0
            }
        }
    }

    fun get(ctx: Context, id: Long): Postcard? {
        ensure(ctx)
        return map[id]
    }

    /** 有没有可展示的备注（角标只看这个） */
    fun has(ctx: Context, id: Long): Boolean = get(ctx, id)?.hasText == true

    fun put(ctx: Context, id: Long, card: Postcard) {
        ensure(ctx)
        // 备注清空后条目也要留着：样式、字号、字体还得记住，
        // 否则「移除备注」之后卡片会莫名其妙变回默认样式
        map[id] = card
        version++
        persist(ctx)
    }

    private fun persist(ctx: Context) {
        runCatching {
            val arr = JSONArray()
            for ((id, c) in map) {
                val o = JSONObject()
                o.put("id", id)
                o.put("text", c.text)
                o.put("style", c.style)
                o.put("size", c.fontSize.toDouble())
                o.put("font", c.font)
                o.put("side", c.side)
                o.put("fv", 2)
                arr.put(o)
            }
            file(ctx).writeText(arr.toString())
        }
    }
}
