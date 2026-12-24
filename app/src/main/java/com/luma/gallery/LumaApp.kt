package com.luma.gallery

import android.app.Application
import android.content.ComponentCallbacks2
import com.luma.gallery.data.MediaRepository
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.ZoomableImageView

class LumaApp : Application() {

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        ThumbLoader.init(this)
        MediaRepository.get(this)
    }

    /**
     * 系统内存吃紧时，把「纯缓存」的东西全部让出去。
     *
     * 这是应用唯一能对整机稳定性做的贡献：底图缓存、缩略图缓存、分块细节层
     * 都不算数据，丢了随时能重解；但如果攥着不放，低内存时系统会开始杀进程、
     * 反复 GC，用户感受到的就是「手机卡死」。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level == ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                // 后台且内存告急：连缩略图一起清
                ThumbLoader.trimMemory(clearThumbs = true)
                ZoomableImageView.dropAllTiles()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                // 还在前台但已经很紧：先丢全尺寸图，缩略图留着（界面不能变空）
                ThumbLoader.trimMemory(clearThumbs = false)
                ZoomableImageView.dropAllTiles()
            }
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                // 切到后台：大图缓存没意义了
                ThumbLoader.trimMemory(clearThumbs = false)
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        ThumbLoader.trimMemory(clearThumbs = true)
        ZoomableImageView.dropAllTiles()
    }
}
