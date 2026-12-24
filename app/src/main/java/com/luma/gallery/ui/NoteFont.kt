package com.luma.gallery.ui

import android.content.Context
import android.graphics.Typeface

/**
 * 备注的一笔字。
 *
 * typeface 是字形，spacing 是字距（相对字号的比例）。
 */
class NoteFace(val typeface: Typeface, val spacing: Float = 0f)

/**
 * 备注能选的字体。
 *
 * 系统自带的字族里带中文字形的只有宋体和黑体两套，靠换字族凑不出花样——
 * 之前试过「宋 / 疏宋 / 粗宋 / 黑 / 疏黑 / 粗黑」，看起来全是同一种字。
 *
 * 所以往 assets 里放了四个真正不一样的中文手写体（都是 Google Fonts 的 OFL 字体）：
 * 马善政毛笔楷书、志莽行书、站酷快乐体、龙藏硬笔。加上系统的宋体和黑体一共六档，
 * 每一档的字形骨架都不同，不是加粗和字距的区别。
 */
object NoteFont {

    val labels = listOf("宋体", "黑体", "毛笔", "行书", "圆体", "硬笔")

    @Volatile
    private var faces: List<NoteFace>? = null

    @Synchronized
    fun of(ctx: Context, index: Int): NoteFace {
        val list = faces ?: build(ctx.applicationContext).also { faces = it }
        return list[index.coerceIn(0, list.size - 1)]
    }

    private fun build(app: Context): List<NoteFace> {
        val serif = Typeface.create("serif", Typeface.NORMAL)
        val sans = Typeface.create("sans-serif", Typeface.NORMAL)
        return listOf(
            NoteFace(serif),                                             // 0 宋体
            NoteFace(sans),                                              // 1 黑体
            NoteFace(asset(app, "fonts/mashanzheng.ttf", serif)),         // 2 毛笔
            NoteFace(asset(app, "fonts/zhimangxing.ttf", serif)),         // 3 行书
            NoteFace(asset(app, "fonts/zcoolkuaile.ttf", sans)),          // 4 圆体
            NoteFace(asset(app, "fonts/longcang.ttf", serif))             // 5 硬笔
        )
    }

    /** 字体文件万一没打进包，退回系统字，至少不会崩 */
    private fun asset(app: Context, path: String, fallback: Typeface): Typeface =
        runCatching { Typeface.createFromAsset(app.assets, path) }.getOrDefault(fallback)
}
