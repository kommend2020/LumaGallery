package com.luma.gallery.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.luma.gallery.model.MediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 重复项扫描的全局状态机。
 *
 * 扫描不再挂在界面上（以前用 Activity 的 lifecycleScope，一退出就没了），
 * 而是一个应用级的后台任务：通知栏、右上角圆环、进度弹窗读的都是同一份状态，
 * 界面随进随出都不影响扫描进度。
 */
object ScanManager {

    enum class Phase { IDLE, RUNNING, DONE, CANCELLED }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    @Volatile
    var done: Int = 0
        private set

    @Volatile
    var total: Int = 0
        private set

    @Volatile
    var result: List<DuplicateGroup> = emptyList()
        private set

    @Volatile
    var startedAt: Long = 0L
        private set

    val percent: Int
        get() = if (total <= 0) 0 else (done * 100 / total).coerceIn(0, 100)

    val isRunning: Boolean get() = phase == Phase.RUNNING

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    @Volatile
    private var cancelRequested = false

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun publish() {
        main.post { listeners.forEach { runCatching { it() } } }
    }

    fun start(ctx: Context, items: List<MediaItem>) {
        if (phase == Phase.RUNNING) return
        phase = Phase.RUNNING
        done = 0
        total = items.size
        result = emptyList()
        cancelRequested = false
        startedAt = System.currentTimeMillis()
        publish()

        val app = ctx.applicationContext
        val snapshot = items
        job = scope.launch {
            val groups = runCatching {
                DuplicateFinder(app).find(
                    source = snapshot,
                    onProgress = { d, t ->
                        done = d
                        total = t
                        publish()
                    },
                    isCancelled = { cancelRequested }
                )
            }.getOrDefault(emptyList())

            if (cancelRequested) {
                phase = Phase.CANCELLED
            } else {
                result = groups
                phase = Phase.DONE
            }
            publish()
        }
    }

    fun cancel() {
        job?.cancel()
        cancelRequested = true
        phase = Phase.CANCELLED
        publish()
    }

    /** 结果被消费（用户看过了）之后重置，避免重复弹窗 */
    fun consume() {
        if (phase == Phase.DONE || phase == Phase.CANCELLED) {
            phase = Phase.IDLE
            result = emptyList()
            done = 0
            total = 0
            publish()
        }
    }
}
