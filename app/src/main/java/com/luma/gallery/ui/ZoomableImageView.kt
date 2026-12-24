package com.luma.gallery.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.HandlerThread
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.appcompat.widget.AppCompatImageView
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 支持双指缩放 / 双击放大 / 单指拖动 / 边界回弹的图片控件。
 * 放大状态会通过 [onZoomStateChanged] 通知外部（用于锁定 ViewPager 翻页）。
 *
 * ## 超清预览（分块解码）
 *
 * 一张 8000×6000 的照片有 4800 万像素，整张解出来要 190MB，所以底图一定是降采样的。
 * 用户放大时看到的其实是被拉大的底图 —— 这就是「放到最大也是糊的」。
 *
 * 这里的做法是**按视口分块重解**：
 *
 * 1. 底图只负责「全貌」，任何时刻都能看到整张图，缩放拖动时不会白屏；
 * 2. 放大到超过底图像素（1 屏幕像素 > 1 底图像素）时，把当前可见区域切成
 *    若干 512×512 的小块，逐块用 [BitmapRegionDecoder] 从**原图**解出来；
 * 3. 每块的采样倍数是按「当前缩放」现算的 —— 保证解出来的块刚好是 1:1 屏幕像素，
 *    既不会糊，也不会把 4096×4096 这种巨型 bitmap 一次性塞进内存；
 * 4. 块按原图坐标缓存（LRU + 内存预算），拖动时**已经解好的块跟着画面走**，
 *    只有新露出来的区域才需要补解，所以连续拖动是平滑的，不是一块块闪；
 * 5. 缩放跨越整倍时采样倍数会变（1→2→4），旧采样下的块不会立刻丢弃，
 *    而是当垫底先画着，新的细块盖上去，视觉上没有「突然变糊再变清」。
 *
 * 内存占用只跟屏幕大小有关（一屏大约 12~20 块），跟图片有几千万像素无关。
 */
/**
 * 全局只有一个解码线程。
 *
 * 以前每个 ZoomableImageView 自己起一条 HandlerThread，浏览页开开关关几次之后
 * 就攒下一堆空转的线程（每条还带着一个 BitmapRegionDecoder 的原生内存）。
 * 同一时刻只有一页在解码，共享一条线程完全够用，而且顺序解码天然不会互相抢 IO。
 */
private object TileWorker {
    private var thread: HandlerThread? = null

    val handler: Handler
        get() {
            val t = thread ?: synchronized(this) {
                thread ?: HandlerThread("luma-tile").apply { start() }.also { thread = it }
            }
            return Handler(t.looper)
        }
}

class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: android.util.AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    /**
     * 原始图片的信息：拿来做区域解码。
     * [open] 每次返回一个新的输入流（content:// 与 file:// 都走这里）。
     */
    class RegionSource(
        val width: Int,
        val height: Int,
        val open: () -> InputStream?
    )

    var onZoomStateChanged: ((Boolean) -> Unit)? = null
    var onTap: (() -> Unit)? = null
    var onLongPress: (() -> Unit)? = null

    private val baseMatrix = Matrix()
    private val suppMatrix = Matrix()
    private val displayMatrix = Matrix()
    private val tmpValues = FloatArray(9)

    private var minScale = 1f
    private var midScale = 2.6f
    private var maxScale = 6f
    private var currentScale = 1f
    private var isZoomed = false

    /**
     * 「刚好把整张图铺满屏幕」那个倍数。
     *
     * [currentScale] 是矩阵里的**绝对**缩放（底图像素 → 屏幕像素），
     * 一张 4000px 的图铺满 1080 的屏幕时它是 0.27，而不是 1。
     * 上下限都相对它来算，才不会出现「大图一松手就被弹回去」。
     */
    private var baseScale = 1f

    // ---------------- 分块细节层 ----------------

    /** 普通图：一块解出来是 512×512 屏幕像素，原图上的一块 = 它 × 采样倍数 */
    private val gridTilePx = 512

    /**
     * 超清模式（超长 / 超宽 / 一亿像素以上）下，一块覆盖多少原图像素。
     *
     * 这种块的尺寸是按「一屏多大」现算的，所以「解一块」就等于「补满一屏」，
     * 换位置只需要解一次，而不是像 512 小方块那样一屏要解十来块、每块都重扫一遍。
     */
    private var cellW = 0
    private var cellH = 0
    private var cellReady = false
    private var cellMode = false
    private var superNotified = false

    /** 进入超清模式时通知一次（界面上弹一行「超清预览」） */
    var onSuperDetail: (() -> Unit)? = null

    private var regionSrc: RegionSource? = null

    /** 原图尺寸：以解码器自己报的为准，和解码时实际读到的像素严格一致 */
    @Volatile private var srcW = 0
    @Volatile private var srcH = 0

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    /**
     * 每块细节到达的时间，用来做很短的淡入。
     *
     * 分块解码是「先糊后清」：底图先铺上，块解好一块补一块。以前是硬切，
     * 一块清晰的区域突然从模糊底图上「跳」出来，边界像贴了一块补丁。
     * 给 110ms 的淡入之后，视觉上是「渐渐变清楚」，几乎看不出接缝。
     */
    private val tileShownAt = HashMap<Long, Long>()
    private val tileFadeMs = 110L

    /** key → 已解好的块。只在主线程读写 */
    private val tileCache = LinkedHashMap<Long, Bitmap>(0, 0.75f, true)
    private var tileBytes = 0L
    private val visibleTiles = HashSet<Long>()

    /** 当前这一屏用到的采样倍数（原图上 1 块 = tilePx * tileSample） */
    private var tileSample = 1

    /** 每次重新排解码就 +1，旧批次的结果直接丢掉 */
    @Volatile private var tileGen = 0
    /** 换图时 +1，解码器随之重建 */
    @Volatile private var srcToken = 0

    @Volatile private var pending: List<TileJob> = emptyList()

    /** 解码器只活在 worker 线程里，主线程不碰 */
    private var decoder: BitmapRegionDecoder? = null
    private var decoderStream: InputStream? = null
    private var decoderToken = -1

    private val worker: Handler get() = TileWorker.handler

    /** 是否处于「底图已经不够用」的状态：这时才画细节层 */
    private var detailActive = false

    private val tileBudget: Long = run {
        val heap = Runtime.getRuntime().maxMemory()
        // 细节层是「锦上添花」，不能和底图抢内存：给到堆的 1/10，上限 52MB
        (heap / 10).coerceIn(20L * 1024 * 1024, 52L * 1024 * 1024)
    }

    /** 一批最多解多少块：一张大图每解一块都要重扫一遍，批次太大等于把 CPU 按住不放 */
    private val maxJobsPerBatch = 8

    /** 超清模式单块最多多少像素：一块 ≈ 一屏，再大就该降采样了 */
    private val maxCellPx = 5_500_000f

    /** 超清模式块尺寸对齐到 256，缩放时尺寸不会跳来跳去、缓存也不会反复作废 */
    private val cellQuantum = 256

    /** 走到「只解可见区域」这条路：超长、超宽，或者一亿像素以上 */
    private fun isSuperImage(): Boolean {
        if (srcW <= 0 || srcH <= 0) return false
        val px = srcW.toLong() * srcH.toLong()
        if (px > 60_000_000L) return true
        return srcH.toFloat() / srcW >= 4f || srcW.toFloat() / srcH >= 4f
    }

    /**
     * 算出超清模式的块尺寸（只算一次）。
     *
     * 规则：短的那一边如果本来就不比视口大多少，就整幅当作一块（长图只用一列，
     * 横图只用一行），这样一屏只需要解一块；另一边按 450 万像素的预算截断。
     */
    private fun ensureCellSize(viewportW: Float, viewportH: Float) {
        if (cellReady || srcW <= 0 || srcH <= 0) return
        var cw = if (srcW <= viewportW * 2.4f) srcW.toFloat() else viewportW
        var ch = if (srcH <= viewportH * 2.4f) srcH.toFloat() else viewportH
        if (cw * ch > maxCellPx) {
            when {
                ch >= srcH -> cw = maxCellPx / ch
                cw >= srcW -> ch = maxCellPx / cw
                else -> {
                    val k = kotlin.math.sqrt(maxCellPx / (cw * ch))
                    cw *= k
                    ch *= k
                }
            }
        }
        // 向上对齐：宁可稍微大一点（多占几 MB），也不要差几十像素、
        // 结果一屏得解两块——每多解一块就多扫一遍整张图
        fun q(v: Float): Int {
            val n = kotlin.math.ceil(v / cellQuantum).toInt().coerceAtLeast(1)
            return n * cellQuantum
        }
        cellW = q(cw).coerceIn(cellQuantum, srcW)
        cellH = q(ch).coerceIn(cellQuantum, srcH)
        cellReady = true
    }

    private class TileJob(
        val key: Long,
        val token: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val dist: Int
    )

    private val scaleDetector: ScaleGestureDetector
    private val gestureDetector: GestureDetector

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
        scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                var factor = detector.scaleFactor
                val target = currentScale * factor
                if (target > maxScale) factor = maxScale / currentScale
                if (target < minScale * 0.85f) factor = minScale * 0.85f / currentScale
                suppMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                currentScale *= factor
                applyMatrix()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                if (currentScale < minScale) {
                    animateTo(minScale, width / 2f, height / 2f)
                } else if (currentScale > maxScale) {
                    animateTo(maxScale, width / 2f, height / 2f)
                }
                notifyZoomState()
            }
        })

        gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                parent?.requestDisallowInterceptTouchEvent(isZoomedNow(1.01f))
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap?.invoke()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                onLongPress?.invoke()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isZoomedNow(1.1f)) {
                    animateTo(minScale, e.x, e.y)
                } else {
                    // 优先直接跳到「原图 1:1」——这是能看到最多真实细节的倍数，
                    // 大图上比「铺满的 2.6 倍」清晰得多
                    animateTo(midScale.coerceAtMost(maxScale), e.x, e.y)
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (isZoomedNow(1.01f)) {
                    suppMatrix.postTranslate(-distanceX, -distanceY)
                    applyMatrix()
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
        })
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        clearTiles()
        post { updateBaseMatrix() }
    }

    /** 换图 / 换页时调用；传 null 表示这一页不需要区域解码 */
    fun setRegionSource(src: RegionSource?) {
        if (regionSrc === src) return
        regionSrc = src
        srcToken++
        tileGen++
        pending = emptyList()
        srcW = src?.width ?: 0
        srcH = src?.height ?: 0
        cellReady = false
        superNotified = false
        cellMode = false
        clearTiles()
        invalidate()
    }

    // ---------------- 细节层：分块解码 ----------------

    private fun clearTiles() {
        // 先让还在跑的那一批作废，否则它解完会把这些块又塞回缓存里，内存白清
        tileGen++
        pending = emptyList()
        tileCache.values.forEach { runCatching { if (!it.isRecycled) it.recycle() } }
        tileCache.clear()
        tileShownAt.clear()
        visibleTiles.clear()
        tileBytes = 0L
    }

    /**
     * 每块在原图上的边长。采样倍数 s 时，解出来是 [tilePx] 见方，
     * 屏幕上大概也是 [tilePx] 见方 —— 于是「一块 = 一屏的 1/12」，
     * 内存和放大倍数完全脱钩。
     */
    private fun effectiveSample(): Int {
        val d = drawable ?: return 1
        if (srcW <= 0 || d.intrinsicWidth <= 0) return 1
        val toBase = d.intrinsicWidth.toFloat() / srcW
        // 1 原图像素 → 多少屏幕像素
        val nat = currentScale * toBase
        if (nat <= 0f) return 1
        var s = 1
        while (nat * s < 0.72f && s < 8) s *= 2
        /*
         * 这里不再按整图尺寸兜底。
         *
         * 以前有一条「整图任何一边除以采样都不许超过 4096」的保险丝，本意是防止
         * 一次解出几百 MB。但它算的是**整张图**：一张 2048×60468 的长图整幅除到 16
         * 才达标，于是永远只能拿到 1/16 的细节——这正是长图放大后一片糊的直接原因。
         *
         * 真正决定内存的是「这一块解出来多大」：普通图一块 512×512（1MB），
         * 超清模式一块 ≈ 一屏（≤450 万像素）。整图有多大已经和单次分配无关了。
         */
        return s
    }

    private fun tileKey(sample: Int, xi: Int, yi: Int): Long {
        val s = Integer.numberOfTrailingZeros(sample).toLong() and 0xF
        return (s shl 56) or ((yi.toLong() and 0xFFFFFFFL) shl 28) or (xi.toLong() and 0xFFFFFFFL)
    }

    private fun keySample(key: Long): Int = 1 shl ((key ushr 56).toInt() and 0xF)
    private fun keyX(key: Long): Int = (key and 0xFFFFFFFL).toInt()
    private fun keyY(key: Long): Int = ((key ushr 28) and 0xFFFFFFFL).toInt()

    /** 按当前视口排一批待解的块：可见区域优先，外面再预取一圈 */
    private fun requestTiles() {
        val d = drawable ?: return
        if (regionSrc == null) return
        if (srcW <= 0 || srcH <= 0 || width <= 0 || height <= 0) return
        val dw = d.intrinsicWidth.toFloat()
        if (dw <= 0f || d.intrinsicHeight <= 0) return
        // 底图本身就是原图（没降过采样）→ 再怎么放大也不会多出细节，别白解
        if (dw >= srcW * 0.98f) return
        // 底图还比屏幕细的时候，底图本身就是最清楚的，没必要解块
        if (currentScale <= 1.02f) return

        val toBase = dw / srcW
        // 1 个原图像素 = 多少屏幕像素
        val nat = currentScale * toBase
        val superImg = isSuperImage()

        val edgeW: Int
        val edgeH: Int
        val sample: Int
        if (superImg) {
            /*
             * 超清模式：超长图（长截图 / 卷轴）、超宽图（清明上河图那一类）、
             * 以及一亿像素以上的大图都走这条。
             *
             * 它们的共同点是「整图缩到 4096 之后短边只剩一两百像素」，
             * 底图放大永远是糊的。这里不算整图，直接按**视口**切片，
             * 每片都用原图采样，所以一屏 = 一次解码，内存只跟屏幕有关。
             */
            if (nat < 0.45f) return
            // 按「1:1 时的一屏」切块：不管当前放大到多少，块的划分始终一致
            ensureCellSize(width.toFloat(), height.toFloat())
            edgeW = cellW
            edgeH = cellH
            sample = 1
            cellMode = true
        } else {
            sample = effectiveSample()
            edgeW = gridTilePx * sample
            edgeH = edgeW
            cellMode = false
        }
        tileSample = sample

        val inv = Matrix()
        if (!imageMatrix.invert(inv)) return
        val view = RectF(0f, 0f, width.toFloat(), height.toFloat())
        inv.mapRect(view)
        val l = view.left / toBase
        val t = view.top / toBase
        val r = view.right / toBase
        val b = view.bottom / toBase
        if (r - l < 8f || b - t < 8f) return

        val maxXi = (srcW - 1) / edgeW
        val maxYi = (srcH - 1) / edgeH
        // 预取一圈：朝拖动方向多解一点，松手前基本就填好了
        val x0 = ((l / edgeW).toInt() - 1).coerceAtLeast(0)
        val y0 = ((t / edgeH).toInt() - 1).coerceAtLeast(0)
        val x1 = ((r / edgeW).toInt() + 1).coerceAtMost(maxXi)
        val y1 = ((b / edgeH).toInt() + 1).coerceAtMost(maxYi)

        val cx = (l + r) / 2f
        val cy = (t + b) / 2f
        val jobs = ArrayList<TileJob>()
        val vis = HashSet<Long>()
        for (yi in y0..y1) {
            for (xi in x0..x1) {
                val tl = xi * edgeW
                val tt = yi * edgeH
                val tr = min(tl + edgeW, srcW)
                val tb = min(tt + edgeH, srcH)
                if (tr - tl < 8 || tb - tt < 8) continue
                val key = tileKey(sample, xi, yi)
                if (tl < r && tr > l && tt < b && tb > t) vis.add(key)
                if (tileCache.containsKey(key)) continue
                val dx = (tl + tr) / 2f - cx
                val dy = (tt + tb) / 2f - cy
                jobs.add(
                    TileJob(
                        key = key,
                        token = srcToken,
                        left = tl,
                        top = tt,
                        right = tr,
                        bottom = tb,
                        dist = (dx * dx + dy * dy).toInt()
                    )
                )
            }
        }
        visibleTiles.clear()
        visibleTiles.addAll(vis)
        if (jobs.isEmpty()) return
        jobs.sortBy { it.dist }
        // 超清模式的块很大，一批只解最靠中间的几块；1:1 时也别一口气排八块
        val batch = when {
            cellMode -> 3
            sample == 1 -> 4
            else -> maxJobsPerBatch
        }
        if (jobs.size > batch) {
            while (jobs.size > batch) jobs.removeAt(jobs.size - 1)
        }
        tileGen++
        pending = jobs
        worker.removeCallbacks(pump)
        worker.post(pump)
    }

    /** worker 线程：一块一块解，UI 线程只负责收结果 */
    private val pump = Runnable {
        val myGen = tileGen
        val myToken = srcToken
        val jobs = pending
        if (jobs.isEmpty()) return@Runnable
        val src = regionSrc ?: return@Runnable

        if (decoderToken != myToken) {
            runCatching { decoderStream?.close() }
            runCatching { decoder?.recycle() }
            decoder = null
            decoderStream = null
            decoderToken = myToken
        }
        if (decoder == null) {
            val open = runCatching {
                val ins = src.open() ?: return@runCatching null
                val dec = BitmapRegionDecoder.newInstance(ins, false)
                if (dec == null) runCatching { ins.close() }
                dec?.let { decoderStream = ins }
                dec
            }.getOrNull()
            decoder = open
            if (open == null) return@Runnable
            // 解码器自己报的尺寸才是「文件里真实的像素」，
            // MediaStore 的 WIDTH/HEIGHT 对某些带 EXIF 旋转的照片是反的
            if (open.width != srcW || open.height != srcH) {
                val w = open.width
                val h = open.height
                post {
                    if (srcToken == myToken && w > 0 && h > 0) {
                        srcW = w
                        srcH = h
                        cellReady = false
                        requestTiles()
                    }
                }
            }
        }
        val dec = decoder ?: return@Runnable

        for (job in jobs) {
            if (tileGen != myGen || srcToken != myToken) break
            val sample = keySample(job.key)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val rect = Rect(job.left, job.top, job.right, job.bottom)
            val bmp = runCatching { dec.decodeRegion(rect, opts) }.getOrNull()
            post { onTileReady(myToken, job, bmp) }
        }
    }

    private fun onTileReady(token: Int, job: TileJob, bmp: Bitmap?) {
        if (bmp == null) return
        if (token != srcToken) {
            runCatching { bmp.recycle() }
            return
        }
        val old = tileCache.put(job.key, bmp)
        if (old != null && old !== bmp && !old.isRecycled) {
            tileBytes -= old.byteCount.toLong()
            runCatching { old.recycle() }
        }
        tileBytes += bmp.byteCount.toLong()
        tileShownAt[job.key] = android.os.SystemClock.uptimeMillis()
        trimTiles()
        if (cellMode && !superNotified) {
            superNotified = true
            onSuperDetail?.invoke()
        }
        invalidate()
    }

    /** 超预算就丢最久没用的块，但屏幕上正在用的块一律不动 */
    private fun trimTiles() {
        if (tileBytes <= tileBudget) return
        val it = tileCache.entries.iterator()
        while (it.hasNext() && tileBytes > tileBudget) {
            val e = it.next()
            if (visibleTiles.contains(e.key)) continue
            val bmp = e.value
            tileBytes -= bmp.byteCount.toLong()
            runCatching { bmp.recycle() }
            it.remove()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!detailActive || tileCache.isEmpty()) return
        val d = drawable ?: return
        if (srcW <= 0 || d.intrinsicWidth <= 0) return

        // 原图坐标 → 底图坐标 → 屏幕坐标，和底图共用同一个 imageMatrix，
        // 所以拖动 / 缩放时两层永远严丝合缝
        val toBase = d.intrinsicWidth.toFloat() / srcW
        val m = Matrix(imageMatrix)
        val dst = RectF()
        val now = android.os.SystemClock.uptimeMillis()
        var animating = false
        for ((key, bmp) in tileCache) {
            val born = tileShownAt[key]
            if (born != null) {
                val t = ((now - born).toFloat() / tileFadeMs).coerceIn(0f, 1f)
                if (t < 1f) animating = true else tileShownAt.remove(key)
                tilePaint.alpha = (255 * t).toInt().coerceIn(0, 255)
            } else {
                tilePaint.alpha = 255
            }
            if (bmp.isRecycled || bmp.width == 0 || bmp.height == 0) continue
            val ew = if (cellMode) cellW else gridTilePx * keySample(key)
            val eh = if (cellMode) cellH else ew
            val l = keyX(key) * ew
            val t = keyY(key) * eh
            val r = min(l + ew, srcW)
            val b = min(t + eh, srcH)
            dst.set(l * toBase, t * toBase, r * toBase, b * toBase)
            m.mapRect(dst)
            if (dst.right < 0f || dst.left > width || dst.bottom < 0f || dst.top > height) continue
            // 邻块各扩 0.5px，盖住双线性过滤在接缝处留下的一像素亮线
            dst.inset(-0.5f, -0.5f)
            runCatching { canvas.drawBitmap(bmp, null, dst, tilePaint) }
        }
        tilePaint.alpha = 255
        if (animating) postInvalidateOnAnimation()
    }

    // ---------------- 缩放与手势 ----------------

    fun resetZoom(animated: Boolean = false) {
        if (animated) {
            animateTo(minScale, width / 2f, height / 2f)
        } else {
            suppMatrix.reset()
            currentScale = minScale
            applyMatrix()
            notifyZoomState()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 视口变了，超清模式的块尺寸要重算，旧块一起作废（否则会被按新尺寸画歪）
        cellReady = false
        clearTiles()
        updateBaseMatrix()
    }

    /** 原图 1 像素 = 1 屏幕像素时的绝对缩放 */
    private fun nativeScale(): Float {
        val d = drawable ?: return 0f
        if (srcW <= 0 || d.intrinsicWidth <= 0) return 0f
        val toBase = d.intrinsicWidth.toFloat() / srcW
        return if (toBase > 0f) 1f / toBase else 0f
    }

    private fun updateBaseMatrix() {
        val d = drawable ?: return
        val bw = d.intrinsicWidth.toFloat()
        val bh = d.intrinsicHeight.toFloat()
        if (bw <= 0f || bh <= 0f || width == 0 || height == 0) return

        // 底图从「小样」换成「大图」时（异步解码完成），不要把用户已经放大的倍数抹掉
        val prevOver = if (baseScale > 0f && currentScale > 0f) currentScale / baseScale else 1f

        val scale = min(width / bw, height / bh)
        baseMatrix.reset()
        baseMatrix.postScale(scale, scale)
        baseMatrix.postTranslate((width - bw * scale) / 2f, (height - bh * scale) / 2f)

        baseScale = if (scale > 0f) scale else 1f
        minScale = baseScale
        // 双击放大到什么倍数：至少能到「原图 1:1」，这样双击一下就看见真实细节；
        // 没有原图信息时（视频）退回铺满的 2.6 倍。
        // 注意这里不能再用「铺满 × N」封顶——超大图铺满的倍数很小，
        // 乘 8 可能还不到 1:1，双击就永远停在「底图被拉大」的糊状态。
        val nat = nativeScale()
        midScale = max(baseScale * 2.6f, nat)
        // 上限：允许一直放到「1 原图像素 = 4 屏幕像素」，同时给普通小图留足 16 倍手感
        maxScale = max(baseScale * 16f, if (nat > 0f) nat * 4f else 0f)

        suppMatrix.reset()
        currentScale = minScale
        if (prevOver > 1.02f) {
            val want = (baseScale * prevOver).coerceIn(minScale, maxScale)
            val k = want / minScale
            suppMatrix.postScale(k, k, width / 2f, height / 2f)
        }
        applyMatrix()
        notifyZoomState()
    }

    private fun applyMatrix() {
        displayMatrix.set(baseMatrix)
        displayMatrix.postConcat(suppMatrix)
        imageMatrix = displayMatrix
        displayMatrix.getValues(tmpValues)
        currentScale = tmpValues[Matrix.MSCALE_X]
        detailActive = currentScale > 1.02f
        scheduleTiles()
    }

    private val tileTask = Runnable { requestTiles() }

    /**
     * 矩阵一变就重排一次，但用 postDelayed 不断重置：
     * 手指还在动就一直不执行，停下来后只解一次「当时看到的那一屏」。
     * 已经解好的块不受影响，所以连续拖动时画面不会掉回底图。
     */
    private fun scheduleTiles() {
        if (regionSrc == null) return
        removeCallbacks(tileTask)
        postDelayed(tileTask, 90L)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isZoomedNow(1.01f)) parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isZoomedNow(1.01f)) settle()
                performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** 松手后把图片拉回边界内 */
    private fun settle() {
        displayMatrix.getValues(tmpValues)
        val transX = tmpValues[Matrix.MTRANS_X]
        val transY = tmpValues[Matrix.MTRANS_Y]
        val scaleX = tmpValues[Matrix.MSCALE_X]
        val scaleY = tmpValues[Matrix.MSCALE_Y]
        val dw = drawable?.intrinsicWidth?.toFloat() ?: return
        val dh = drawable?.intrinsicHeight?.toFloat() ?: return
        val w = dw * scaleX
        val h = dh * scaleY
        var dx = 0f
        var dy = 0f
        if (w <= width) dx = (width - w) / 2f - transX
        else {
            if (transX > 0) dx = -transX
            if (transX + w < width) dx = width - (transX + w)
        }
        if (h <= height) dy = (height - h) / 2f - transY
        else {
            if (transY > 0) dy = -transY
            if (transY + h < height) dy = height - (transY + h)
        }
        if (dx != 0f || dy != 0f) {
            suppMatrix.postTranslate(dx, dy)
            applyMatrix()
        }
    }

    /**
     * 以 [focusX]/[focusY] 为焦点把缩放动画做到 [targetScale]。
     *
     * 每帧只叠**增量**倍数（postScale 是累乘的），这样平移量自然保留下来。
     */
    private fun animateTo(targetScale: Float, focusX: Float, focusY: Float) {
        val start = currentScale
        if (start <= 0f || targetScale <= 0f) return
        val ratio = targetScale / start
        if (abs(ratio - 1f) < 0.001f) return
        val animator = ValueAnimator.ofFloat(0f, 1f)
        animator.duration = 240
        animator.interpolator = AccelerateDecelerateInterpolator()
        var applied = 1f
        animator.addUpdateListener { a ->
            val t = a.animatedValue as Float
            val want = 1f + (ratio - 1f) * t
            val step = if (applied > 0f) want / applied else 1f
            applied = want
            if (step > 0f && abs(step - 1f) > 0.0001f) {
                suppMatrix.postScale(step, step, focusX, focusY)
                applyMatrix()
            }
        }
        animator.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                settle()
                notifyZoomState()
                // 动画结束时立刻补一次，不等 90ms 防抖，看起来是「放大完就清晰」
                removeCallbacks(tileTask)
                post(tileTask)
            }
        })
        animator.start()
    }

    private fun notifyZoomState() {
        val zoomed = isZoomedNow(1.02f)
        if (zoomed != isZoomed) {
            isZoomed = zoomed
            onZoomStateChanged?.invoke(zoomed)
        }
        if (!zoomed) {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
    }

    fun currentZoom(): Float = currentScale

    /** 当前是否比「刚好铺满」放大了 [factor] 倍以上（用相对倍数，绝对值各图不同） */
    private fun isZoomedNow(factor: Float): Boolean =
        baseScale > 0f && currentScale > baseScale * factor

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        synchronized(live) { live.add(this) }
    }

    override fun onDetachedFromWindow() {
        synchronized(live) { live.remove(this) }
        // ViewPager2 会把页面回收再复用，所以这里不能把 worker 线程停掉，
        // 只把「这一页的活」清干净：队列清空、块回收、解码器交给 worker 自己关。
        removeCallbacks(tileTask)
        pending = emptyList()
        tileGen++
        srcToken++
        clearTiles()
        worker.removeCallbacks(pump)
        worker.post { closeDecoder() }
        super.onDetachedFromWindow()
    }

    /** 只在 worker 线程调用：解码器不能被主线程直接 recycle */
    private fun closeDecoder() {
        runCatching { decoderStream?.close() }
        runCatching { decoder?.recycle() }
        decoder = null
        decoderStream = null
        decoderToken = -1
    }

    companion object {
        /** 当前挂着的所有实例（弱引用，页面回收后自动消失） */
        private val live: MutableSet<ZoomableImageView> = java.util.Collections.newSetFromMap(
            java.util.WeakHashMap<ZoomableImageView, Boolean>()
        )

        /**
         * 内存告急时把每页的分块细节层都吐出来。
         * 只在主线程调用（onTrimMemory 本来就是主线程）。
         */
        fun dropAllTiles() {
            val snapshot = synchronized(live) { live.toList() }
            snapshot.forEach { runCatching { it.clearTiles() } }
        }
    }
}
