package com.luma.gallery.data

import com.luma.gallery.model.MediaItem

/**
 * 按文件夹结构浏览时的一级目录。
 *
 * 只描述「这一层有哪些文件夹」，真正的媒体仍然按需从仓库里取，
 * 不复制任何数据，也不改变手机里的目录结构。
 */
class DirRef(
    /** 相对路径，例如 "DCIM/Camera"；根目录为空串 */
    val path: String,
    /** 这一层显示的名字，例如 "Camera" */
    val name: String,
    /** 含所有子目录在内的项目数 */
    val countDeep: Int,
    /** 只算这个目录里的项目数 */
    val countDirect: Int,
    /** 用里面第一张图当封面 */
    val cover: MediaItem?
)
