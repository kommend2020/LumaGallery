package com.luma.gallery

import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.luma.gallery.data.MediaRepository
import com.luma.gallery.data.Settings
import com.luma.gallery.model.MediaItem
import com.luma.gallery.ui.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

open class GalleryActivity : AppCompatActivity() {

    protected val repo: MediaRepository by lazy { MediaRepository.get(this) }
    protected var insetTop = 0
    protected var insetBottom = 0

    private var pendingDelete: List<MediaItem> = emptyList()
    /** Android 10 走二次确认之前，已经删成功的那部分 */
    private var pendingExtraDeleted: List<Long> = emptyList()
    private var pendingCallback: ((Int) -> Unit)? = null

    companion object {
        const val REQ_DELETE = 9001
        const val REQ_PERM = 9002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 主题必须在任何视图创建之前定好：所有界面都是代码构建、直接读 Palette
        Settings.migrateLegacy(this)
        Palette.apply(Settings.isDark(this))
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyThemeToWindow()
    }

    /** 把深浅色同步到窗口背景、状态栏与导航栏图标 */
    protected fun applyThemeToWindow() {
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Palette.BG))
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = Palette.BG
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !Palette.dark
        controller.isAppearanceLightNavigationBars = !Palette.dark
    }

    /** 设置里改了主题后，界面需要在回到前台时重建一次 */
    protected fun syncTheme(onChanged: () -> Unit = {}) {
        val want = Settings.isDark(this)
        if (want != Palette.dark) {
            Palette.apply(want)
            onChanged()
            recreate()
        }
    }

    protected fun installInsets(root: View, onChange: (Int, Int) -> Unit = { _, _ -> }) {
        root.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom
            if (top != insetTop || bottom != insetBottom) {
                insetTop = top
                insetBottom = bottom
                onChange(top, bottom)
            }
            insets
        }
        root.requestApplyInsets()
    }

    protected fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * 删除媒体。Android 11+ 走系统级删除确认（MediaStore.createDeleteRequest），
     * 低版本直接删除。只有真正删除文件，相册里的引用会同步清理。
     */
    protected fun deleteMedia(items: List<MediaItem>, onDone: (Int) -> Unit) {
        if (items.isEmpty()) {
            onDone(0)
            return
        }
        // 被 .nomedia 隐藏的文件已经不在媒体库里了，系统删除请求用不了，直接删文件
        if (items.any { it.uri.scheme == "file" }) {
            val hidden = items.filter { it.uri.scheme == "file" }
            val rest = items.filter { it.uri.scheme != "file" }
            var doneIds = ArrayList<Long>()
            for (m in hidden) {
                val path = m.uri.path ?: continue
                if (runCatching { java.io.File(path).delete() }.getOrDefault(false)) {
                    doneIds.add(m.id)
                }
            }
            val okCount = doneIds.size
            if (doneIds.isNotEmpty()) {
                // 真隐藏的文件删了，私有库清单里那条记录也要跟着消失
                com.luma.gallery.data.RealVault.forget(this, doneIds)
                repo.onMediaDeleted(doneIds)
            }
            if (rest.isEmpty()) {
                onDone(okCount)
                return
            }
            deleteMedia(rest) { n -> onDone(n + okCount) }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pendingDelete = items
            pendingCallback = onDone
            try {
                val pi: IntentSender = MediaStore.createDeleteRequest(
                    contentResolver, items.map { it.uri }
                ).intentSender
                startIntentSenderForResult(pi, REQ_DELETE, null, 0, 0, 0)
            } catch (t: Throwable) {
                pendingDelete = emptyList()
                pendingCallback = null
                toast("无法发起删除：${t.message}")
                onDone(0)
            }
        } else {
            Thread {
                val okIds = ArrayList<Long>()
                var sender: IntentSender? = null
                var remaining: List<MediaItem> = emptyList()
                for ((index, item) in items.withIndex()) {
                    try {
                        val n = contentResolver.delete(item.uri, null, null)
                        if (n > 0) okIds.add(item.id)
                    } catch (t: Throwable) {
                        // Android 10 的局部存储：需要用户二次确认
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            t is android.app.RecoverableSecurityException
                        ) {
                            sender = t.userAction.actionIntent.intentSender
                            remaining = items.subList(index, items.size)
                            break
                        }
                    }
                }
                val pendingSender = sender
                runOnUiThread {
                    if (pendingSender != null) {
                        pendingDelete = remaining
                        // 二次确认之前的那些已经真删了，不能丢：否则列表里会残留
                        // 点开就报错的条目，计数也比实际删掉的少
                        pendingExtraDeleted = okIds
                        pendingCallback = onDone
                        try {
                            startIntentSenderForResult(pendingSender, REQ_DELETE, null, 0, 0, 0)
                        } catch (_: Throwable) {
                            pendingDelete = emptyList()
                            pendingExtraDeleted = emptyList()
                            pendingCallback = null
                            if (okIds.isNotEmpty()) repo.onMediaDeleted(okIds)
                            onDone(okIds.size)
                        }
                    } else {
                        if (okIds.isNotEmpty()) repo.onMediaDeleted(okIds)
                        onDone(okIds.size)
                    }
                }
            }.start()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DELETE) {
            val already = pendingExtraDeleted
            val ids = already + pendingDelete.map { it.id }
            val cb = pendingCallback
            pendingDelete = emptyList()
            pendingExtraDeleted = emptyList()
            pendingCallback = null
            if (resultCode == RESULT_OK) {
                if (ids.isNotEmpty()) repo.onMediaDeleted(ids)
                cb?.invoke(ids.size)
            } else {
                // 用户取消了二次确认：之前那部分还是删掉了，索引照样要同步
                if (already.isNotEmpty()) repo.onMediaDeleted(already)
                cb?.invoke(already.size)
            }
        }
    }

    protected fun hasPermission(): Boolean = com.luma.gallery.data.hasMediaPermission(this)

    protected fun requestMediaPermission() {
        val perms = com.luma.gallery.data.mediaPermissions()
        val missing = perms.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERM)
    }

    protected fun uriOf(item: MediaItem): Uri = item.uri

    protected suspend fun scanQuietly(): Int = withContext(Dispatchers.IO) { repo.refresh() }
}
