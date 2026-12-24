package com.luma.gallery.data

import android.content.Context

/**
 * 一次性功能提示。
 *
 * 只用来讲「普通相册没有、Luma 自己才有」的东西（明信片、按路径搜索、文件夹从哪来），
 * 双击缩放、长按多选这类到处都一样的操作不弹。
 *
 * 每个 key 只在第一次触发时弹一次，之后永远不再出现；用户换手机、清数据才会重来。
 */
object Tips {

    private const val FILE = "luma_tips"

    /** 第一次打开照片：长按可以做明信片 */
    const val POSTCARD = "postcard"

    /** 第一次进搜索页：怎么按路径找目录 */
    const val SEARCH_PATH = "search_path"

    /** 第一次看相册页的文件夹：文件夹是怎么来的 */
    const val FOLDER = "folder"

    fun shouldShow(ctx: Context, key: String): Boolean =
        !sp(ctx).getBoolean(key, false)

    fun mark(ctx: Context, key: String) {
        sp(ctx).edit().putBoolean(key, true).apply()
    }

    private fun sp(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
