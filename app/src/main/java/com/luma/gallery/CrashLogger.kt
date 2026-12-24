package com.luma.gallery

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.util.Log
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃现场记录。
 *
 * 以前只留一份 `last_crash.txt`，而且**每次启动都弹窗**：系统被拖死过一次之后，
 * 之后每次打开相册都先糊一脸堆栈，还容易和「上一次没看完的旧记录」混在一起。
 *
 * 现在改成一份小列表（最多 [MAX_ENTRIES] 条，新的在前），不再主动弹窗，
 * 全部收在「设置 → 查看崩溃日志」里，需要时再翻。
 * 记录本身仍然是同步写：未捕获异常发生时进程马上就要被系统干掉，
 * 异步写多半来不及。
 */
object CrashLogger {

    private const val FILE_NAME = "crashes.json"
    /** 老版本的单个文件，升级后第一次读取时并进列表 */
    private const val LEGACY_FILE = "last_crash.txt"
    private const val MAX_ENTRIES = 5
    private const val TAG = "LumaCrash"

    /** 一条记录：时间、线程/入口、是不是真闪退、完整堆栈文本 */
    class Entry(
        val time: Long,
        val where: String,
        val fatal: Boolean,
        val trace: String
    ) {
        fun title(): String {
            val t = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(time))
            val kind = if (fatal) "闪退" else "错误"
            val who = where.ifBlank { "-" }
            return "$t · $kind · $who"
        }
    }

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // 先落盘再交给系统，顺序反了就没机会写了
            runCatching { record(app, t?.name ?: "-", e, fatal = true) }
            previous?.uncaughtException(t, e)
        }
    }

    @JvmOverloads
    fun record(ctx: Context, threadName: String, e: Throwable, fatal: Boolean = false) {
        val text = buildString {
            append("时间: ")
            append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            append('\n')
            append("机型: ").append(android.os.Build.MANUFACTURER).append(' ')
            append(android.os.Build.MODEL)
            append(" / Android ").append(android.os.Build.VERSION.RELEASE)
            append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")\n")
            append("线程: ").append(threadName).append('\n')
            if (!fatal) append("类型: 已捕获（应用没有退出）\n")
            append('\n')
            append(Log.getStackTraceString(e))
        }
        Log.e(TAG, text)
        val entry = Entry(System.currentTimeMillis(), threadName, fatal, text)
        val all = ArrayList<Entry>(MAX_ENTRIES + 1)
        all.add(entry)
        all.addAll(readAll(ctx))
        writeAll(ctx, all.take(MAX_ENTRIES))
    }

    /** 全部记录，新的在前 */
    fun readAll(ctx: Context): List<Entry> {
        val out = ArrayList<Entry>(MAX_ENTRIES)
        runCatching {
            val f = File(ctx.filesDir, FILE_NAME)
            if (!f.exists() || f.length() == 0L) return@runCatching
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Entry(
                        time = o.optLong("time", 0L),
                        where = o.optString("where", ""),
                        fatal = o.optBoolean("fatal", true),
                        trace = o.optString("trace", "")
                    )
                )
            }
        }
        if (out.isNotEmpty()) return out

        // 升级兼容：老版本留了 last_crash.txt，转成一条记录（不带时间就用文件时间）
        val legacy = File(ctx.filesDir, LEGACY_FILE)
        if (legacy.exists() && legacy.length() > 0L) {
            val body = runCatching { legacy.readText() }.getOrNull()
            if (!body.isNullOrBlank()) {
                val e = Entry(legacy.lastModified(), "旧记录", true, body)
                runCatching { legacy.delete() }
                writeAll(ctx, listOf(e))
                out.add(e)
            }
        }
        return out
    }

    /** 最新一条的完整文本（保留给旧调用点） */
    fun read(ctx: Context): String? = readAll(ctx).firstOrNull()?.trace

    fun clear(ctx: Context) {
        runCatching { File(ctx.filesDir, FILE_NAME).delete() }
        runCatching { File(ctx.filesDir, LEGACY_FILE).delete() }
    }

    private fun writeAll(ctx: Context, list: List<Entry>) {
        runCatching {
            val arr = JSONArray()
            for (e in list) {
                arr.put(
                    JSONObject().apply {
                        put("time", e.time)
                        put("where", e.where)
                        put("fatal", e.fatal)
                        put("trace", e.trace)
                    }
                )
            }
            File(ctx.filesDir, FILE_NAME).writeText(arr.toString())
        }
    }

    /** 「查看崩溃日志」入口：先列最近几次，点开再看完整堆栈 */
    fun showList(ctx: Context, title: String = "崩溃日志") {
        val list = readAll(ctx)
        if (list.isEmpty()) {
            Toast.makeText(ctx, "没有崩溃记录", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { it.title() }.toTypedArray()
        runCatching {
            AlertDialog.Builder(ctx)
                .setTitle(title)
                .setItems(labels) { _, which ->
                    list.getOrNull(which)?.let { showTrace(ctx, it.trace, it.title()) }
                }
                .setPositiveButton("清空") { _, _ -> confirmClear(ctx) }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    private fun confirmClear(ctx: Context) {
        runCatching {
            AlertDialog.Builder(ctx)
                .setTitle("清空崩溃日志？")
                .setMessage("清空后无法恢复。")
                .setPositiveButton("清空") { _, _ ->
                    clear(ctx)
                    Toast.makeText(ctx, "已清空", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /**
     * 导出成 .txt 并调起系统分享。
     *
     * 堆栈动辄几百行，让人在对话框里选中复制经常选不全；导出成文件后
     * 发微信、发邮件、传到电脑都只要一步，反馈问题也更容易带上现场。
     */
    fun share(ctx: Context, trace: String, title: String = "崩溃日志") {
        runCatching {
            val f = File(ctx.cacheDir, "luma-crash-${System.currentTimeMillis()}.txt")
            f.writeText(trace)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx, "${ctx.packageName}.fileprovider", f
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Luma 相册 · $title")
                putExtra(Intent.EXTRA_TEXT, "Luma 相册 · $title")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(
                Intent.createChooser(send, "导出崩溃日志")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure {
            Toast.makeText(ctx, "导出失败，可以先点复制", Toast.LENGTH_SHORT).show()
        }
    }

    /** 直接把堆栈显示出来，用户截图/复制即可反馈 */
    fun showTrace(ctx: Context, trace: String, title: String = "崩溃详情") {
        val tv = TextView(ctx).apply {
            text = trace
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFECECF2.toInt())
            setTextIsSelectable(true)
            setPadding(34, 30, 34, 30)
        }
        val scroll = ScrollView(ctx).apply {
            setBackgroundColor(0xFF14141A.toInt())
            addView(tv, ViewGroup.LayoutParams(-1, -2))
        }
        runCatching {
            AlertDialog.Builder(ctx)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("复制") { d, _ ->
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("luma-crash", trace))
                    }
                    d.dismiss()
                }
                .setNeutralButton("导出") { _, _ -> share(ctx, trace, title) }
                .setNegativeButton("关闭") { d, _ -> d.dismiss() }
                .create()
                .also { d ->
                    // 看完不再删记录：日志要留在设置里，方便下次再看
                    d.show()
                }
        }
    }
}

/** 便捷：任意异常转成可读文本 */
fun Throwable.traceText(): String = Log.getStackTraceString(this)
