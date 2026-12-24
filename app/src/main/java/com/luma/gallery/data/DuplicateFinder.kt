package com.luma.gallery.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Size
import com.luma.gallery.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class DuplicateGroup(
    val key: Long,
    val items: List<MediaItem>
) {
    val reclaimable: Long get() = items.drop(1).sumOf { it.size }
    val cover: MediaItem get() = items.first()
}

/**
 * 重复检测流水线（速度优先 + 准确度兜底）：
 *
 * 阶段① 元数据分桶（纯内存，几千张只要几十毫秒）
 *   - 图片：按「宽 × 高」分桶
 *   - 视频：按「宽 × 高 + 时长(秒)」分桶
 *   桶里只有一个文件的直接判定唯一，一个像素都不读。
 *
 * 阶段② 只对候选桶计算 64 位 dHash 指纹（4 线程并行）
 *   - 缩略图走 96px 系统缩略图接口，单张 5~10ms；复用相册网格已经生成的缩略图缓存
 *   - 视频只抽中间一帧，单条 40~120ms
 *   - 指纹按「id + 体积」落盘，第二次扫描直接命中，几乎 0 耗时
 *
 * 阶段③ 桶内两两比对
 *   - 体积、分辨率、时长全一致 → 直接判重（免哈希）
 *   - 否则看汉明距离：图片 ≤ 8、视频 ≤ 12；体积相差超过 25% 立即 break
 *
 * 阶段④ 并查集合并传递性重复（A≈B、B≈C ⇒ A/B/C 同组）
 */
class DuplicateFinder(private val ctx: Context) {

    suspend fun find(
        source: List<MediaItem>,
        onProgress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean
    ): List<DuplicateGroup> = coroutineScope {
        if (source.isEmpty()) return@coroutineScope emptyList()
        val total = source.size
        val done = AtomicInteger(0)
        val cached = LumaStore.loadHashes(ctx)
        val hashes = ConcurrentHashMap<Long, Long>()
        val fresh = ConcurrentHashMap<String, Long>()
        val semaphore = Semaphore(4)

        // ---------- 阶段①：元数据分桶，只留候选 ----------
        val photoBuckets = HashMap<String, MutableList<MediaItem>>()
        val videoBuckets = HashMap<String, MutableList<MediaItem>>()
        for (item in source) {
            if (item.isVideo) {
                videoBuckets.getOrPut(videoKey(item)) { mutableListOf() }.add(item)
            } else {
                photoBuckets.getOrPut(photoKey(item)) { mutableListOf() }.add(item)
            }
        }
        val candidates = ArrayList<MediaItem>()
        for (list in photoBuckets.values) {
            if (list.size > 1) candidates.addAll(list) else done.addAndGet(list.size)
        }
        for (list in videoBuckets.values) {
            if (list.size > 1) candidates.addAll(list) else done.addAndGet(list.size)
        }

        withContext(Dispatchers.Main) { onProgress(done.get(), total) }
        if (isCancelled()) return@coroutineScope emptyList()

        // ---------- 阶段②：只给候选算指纹 ----------
        val jobs = candidates.map { item ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    if (isCancelled()) return@withPermit
                    val cacheKey = "${item.id}:${item.size}"
                    var h: Long? = cached[cacheKey]
                    if (h == null) {
                        h = computeHash(item)
                        if (h != null) fresh[cacheKey] = h
                    }
                    if (h != null) hashes[item.id] = h
                    val d = done.incrementAndGet()
                    if (d % 8 == 0 || d == total) {
                        withContext(Dispatchers.Main) { onProgress(d, total) }
                    }
                }
            }
        }
        jobs.awaitAll()
        if (isCancelled()) return@coroutineScope emptyList()

        if (fresh.isNotEmpty()) {
            val merged = HashMap(cached)
            merged.putAll(fresh)
            LumaStore.saveHashes(ctx, merged)
        }

        // ---------- 阶段③④：比对 + 合并 ----------
        val groups = buildGroups(source, hashes)
        withContext(Dispatchers.Main) { onProgress(total, total) }
        groups
    }

    private fun photoKey(item: MediaItem): String = "P|${item.width}|${item.height}"

    private fun videoKey(item: MediaItem): String {
        val seconds = if (item.duration > 0) item.duration / 1000 else 0
        return "V|${item.width}|${item.height}|$seconds"
    }

    private fun buildGroups(source: List<MediaItem>, hashes: Map<Long, Long>): List<DuplicateGroup> {
        val uf = UnionFind()

        fun compareBucket(bucket: List<MediaItem>, maxDistance: Int) {
            if (bucket.size < 2) return
            val sorted = bucket.sortedBy { it.size }
            for (i in sorted.indices) {
                val a = sorted[i]
                for (j in i + 1 until sorted.size) {
                    val b = sorted[j]
                    if (a.size > 0 && b.size > a.size + a.size / 4 + 4096) break
                    val sameBytes = a.size == b.size && a.width == b.width &&
                        a.height == b.height && a.duration == b.duration
                    if (sameBytes) {
                        uf.union(a.id, b.id)
                        continue
                    }
                    val ha = hashes[a.id] ?: continue
                    val hb = hashes[b.id] ?: continue
                    if (java.lang.Long.bitCount(ha xor hb) <= maxDistance) uf.union(a.id, b.id)
                }
            }
        }

        source.filter { !it.isVideo }.groupBy { photoKey(it) }.values.forEach { compareBucket(it, 8) }
        source.filter { it.isVideo }.groupBy { videoKey(it) }.values.forEach { compareBucket(it, 12) }

        val map = HashMap<Long, MutableList<MediaItem>>()
        for (m in source) {
            val root = uf.find(m.id)
            if (root == -1L) continue
            map.getOrPut(root) { mutableListOf() }.add(m)
        }
        return map.values
            .filter { it.size > 1 }
            .map { list ->
                val sorted = list.sortedByDescending { it.size }
                DuplicateGroup(sorted.first().id, sorted)
            }
            .sortedByDescending { it.reclaimable }
    }

    private fun computeHash(item: MediaItem): Long? {
        var bmp: Bitmap? = null
        return try {
            bmp = if (item.isVideo) videoFrame(item) else smallBitmap(item)
            if (bmp == null || bmp.width < 2 || bmp.height < 2) null else dHash(bmp)
        } catch (_: Throwable) {
            null
        } finally {
            bmp?.recycle()
        }
    }

    private fun smallBitmap(item: MediaItem): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return ctx.contentResolver.loadThumbnail(item.uri, Size(96, 96), null)
        }
        val opts = BitmapFactory.Options()
        opts.inSampleSize = 8
        return ctx.contentResolver.openInputStream(item.uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        }
    }

    private fun videoFrame(item: MediaItem): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, item.uri)
            val timeUs = if (item.duration > 0) item.duration * 1000 / 2 else 1_000_000L
            mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.frameAtTime
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    /** 64 位差分哈希：9×8 灰度，比较左右相邻像素 */
    private fun dHash(bmp: Bitmap): Long {
        val small = Bitmap.createScaledBitmap(bmp, 9, 8, true)
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val l = luminance(small.getPixel(x, y))
                val r = luminance(small.getPixel(x + 1, y))
                if (l > r) hash = hash or (1L shl bit)
                bit++
            }
        }
        if (small != bmp) small.recycle()
        return hash
    }

    private fun luminance(c: Int): Int {
        return ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
    }

    private class UnionFind {
        private val parent = HashMap<Long, Long>()

        fun find(x: Long): Long {
            val p = parent[x] ?: run {
                parent[x] = x
                return x
            }
            if (p == x) return x
            val root = find(p)
            parent[x] = root
            return root
        }

        fun union(a: Long, b: Long) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }
    }
}
