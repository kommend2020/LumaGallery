package com.luma.gallery.data

import java.text.Collator
import java.util.Locale

/**
 * 名称排序：中文按拼音、数字按数值，就是资源管理器那种「自然顺序」。
 *
 * 之前媒体列表用的是 `Collator`，相册页压根没排过；而且单纯的 Collator 会把
 * 「第 10 张」排在「第 2 张」前面（逐字符比较）。这里把数字段单独提出来按数值比，
 * 其余文本段交给中文 Collator，两边就都符合直觉了。
 */
object NameOrder {

    private val collator: Collator =
        Collator.getInstance(Locale.CHINA).apply { strength = Collator.PRIMARY }

    fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isAsciiDigit() && cb.isAsciiDigit()) {
                // 数字段：先比位数（去掉前导零），位数相同再逐位比
                var si = i
                while (si < a.length && a[si].isAsciiDigit()) si++
                var sj = j
                while (sj < b.length && b[sj].isAsciiDigit()) sj++
                val na = a.substring(i, si).trimStart('0')
                val nb = b.substring(j, sj).trimStart('0')
                val cmp = when {
                    na.length != nb.length -> na.length - nb.length
                    else -> na.compareTo(nb)
                }
                if (cmp != 0) return if (cmp < 0) -1 else 1
                i = si
                j = sj
                continue
            }
            // 文本段：切到下一个数字之前，整段交给中文 Collator 比
            var si = i
            while (si < a.length && !a[si].isAsciiDigit()) si++
            var sj = j
            while (sj < b.length && !b[sj].isAsciiDigit()) sj++
            val c = collator.compare(a.substring(i, si), b.substring(j, sj))
            if (c != 0) return if (c < 0) -1 else 1
            i = si
            j = sj
        }
        if (i < a.length) return 1
        if (j < b.length) return -1
        return 0
    }

    val byName: Comparator<String> = Comparator { a, b -> compare(a, b) }

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
}
