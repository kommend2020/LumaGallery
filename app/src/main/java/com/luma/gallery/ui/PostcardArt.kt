package com.luma.gallery.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * 明信片的四种版式。
 *
 * 之前四套只是同一张纸换颜色，看起来是同一样东西。现在每套有自己的结构：
 * · 经典白：直角、双道印刷细线、背面中缝分栏
 * · 暗夜：顶部星空带、月相环邮戳、细线微光
 * · 拍立得：零线框、下沿超宽下巴、背面压印圆章
 * · 牛皮纸：纸纤维、四角胶带、吊牌贴纸、毛齿邮票
 *
 * 所有版面上都不出现写死的文字——印刷字样、品牌名、邮票上的 STAMP 全部去掉了，
 * 卡面上唯一的文字就是用户自己写的备注。
 */
enum class PcLayout { CLASSIC, NIGHT, INSTANT, KRAFT }

class PcStyle(
    val name: String,
    val layout: PcLayout,
    val paper: Int,
    val frame: Int,
    val ink: Int,
    val soft: Int,
    val mat: Int,
    /** 卡片宽高比（宽 / 高）。明信片取 100×140，拍立得取真实相纸的 88×107 */
    val aspect: Float,
    /** 卡片圆角（dp）。真拍立得是直角，一点圆角都没有 */
    val corner: Float,
    /** 照片是否裁切铺满照片区。真拍立得的照片是正方形，所以直接裁 */
    val cropPhoto: Boolean = false
) {
    companion object {
        val ALL = listOf(
            PcStyle("经典白", PcLayout.CLASSIC, 0xFFFBF8F1.toInt(), 0xFFE3DACA.toInt(), 0xFF3A362E.toInt(), 0xFFA69C8A.toInt(), 0xFFFFFFFF.toInt(), 100f / 140f, 2.5f),
            PcStyle("暗夜", PcLayout.NIGHT, 0xFF16161C.toInt(), 0xFF33333F.toInt(), 0xFFE8E5DD.toInt(), 0xFF565665.toInt(), 0xFF212129.toInt(), 100f / 140f, 10f),
            PcStyle("拍立得", PcLayout.INSTANT, 0xFFFDFAF2.toInt(), 0xFFE8DDC7.toInt(), 0xFF3E3A31.toInt(), 0xFFB3A78F.toInt(), 0xFFFFFFFF.toInt(), 88f / 107f, 0f, true),
            PcStyle("牛皮纸", PcLayout.KRAFT, 0xFFD9C3A3.toInt(), 0xFFB0976D.toInt(), 0xFF3F3120.toInt(), 0xFF8E7549.toInt(), 0xFFE9D9C0.toInt(), 100f / 140f, 2.5f)
        )
    }
}

/**
 * 明信片的 Canvas 绘制。
 *
 * 只画「纸」和「印上去的东西」，照片是外面那个 ImageView，备注文字在这里画。
 */
class PostcardArt(ctx: Context) {

    private val density = ctx.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var kraftShader: BitmapShader? = null
    private val path = Path()

    private fun dp(v: Float): Float = v * density

    /** 备注文字区域的上下边界，Activity 用它决定备注能写多少 */
    fun noteTop(s: PcStyle, h: Float): Float = when (s.layout) {
        PcLayout.CLASSIC -> h * 0.248f
        PcLayout.NIGHT -> h * 0.352f
        PcLayout.INSTANT -> h * 0.802f
        PcLayout.KRAFT -> h * 0.30f
    }

    fun noteBottom(s: PcStyle, h: Float): Float = when (s.layout) {
        PcLayout.CLASSIC -> h * 0.845f
        PcLayout.NIGHT -> h * 0.855f
        PcLayout.INSTANT -> h * 0.966f
        PcLayout.KRAFT -> h * 0.80f
    }

    /** 照片区（相对卡片的比例），Activity 拿它去摆 photoFrame */
    fun photoBox(s: PcStyle, w: Float, h: Float): RectF {
        val l: Float
        val t: Float
        val r: Float
        val b: Float
        when (s.layout) {
            PcLayout.CLASSIC -> { l = .120f; t = .086f; r = .120f; b = .229f }
            PcLayout.NIGHT -> { l = .073f; t = .248f; r = .073f; b = .171f }
            // 真实拍立得：88×107 的相纸，照片 79×79 正方形，左右各留 4.5，
            // 上留 4.5，下面那条下巴留 23.5
            PcLayout.INSTANT -> { l = .0511f; t = .0421f; r = .0511f; b = .2196f }
            PcLayout.KRAFT -> { l = .087f; t = .067f; r = .087f; b = .248f }
        }
        return RectF(l * w, t * h, w - r * w, h - b * h)
    }

    /** 备注最多能放几行 */
    fun maxNoteLines(s: PcStyle, w: Float, h: Float, sizePx: Float): Int {
        val lineH = max(sizePx * 1.82f, dp(22f))
        val usable = noteBottom(s, h) - noteTop(s, h)
        return max(1, (usable / lineH).toInt())
    }

    // ------------------------------------------------------------ 正面

    /**
     * @param photo 照片在卡片里的实际矩形。照片按比例内接后不一定铺满照片区，
     *              胶带、压痕这些「贴上去的东西」必须跟着它走，否则会错位。
     */
    fun drawFront(
        c: Canvas, s: PcStyle, w: Float, h: Float,
        note: String, sizePx: Float, face: NoteFace, photo: RectF? = null
    ) {
        if (w <= 0f || h <= 0f) return
        when (s.layout) {
            PcLayout.CLASSIC -> frontClassic(c, s, w, h, note, sizePx, face)
            PcLayout.NIGHT -> frontNight(c, s, w, h, note, sizePx, face)
            PcLayout.INSTANT -> frontInstant(c, s, w, h, note, sizePx, face, photo)
            PcLayout.KRAFT -> frontKraft(c, s, w, h, note, sizePx, face)
        }
    }

    private fun frontClassic(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace) {
        paperBase(c, w, h, false)
        // 双道印刷细线
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(1.1f), 1.5f)
        p.color = a(s.soft, .55f)
        val r1 = dp(13f)
        c.drawRoundRect(r1, r1, w - r1, h - r1, dp(2f), dp(2f), p)
        p.strokeWidth = max(dp(.9f), 1f)
        p.color = a(s.soft, .26f)
        val r2 = dp(17f)
        c.drawRoundRect(r2, r2, w - r2, h - r2, dp(2f), dp(2f), p)

        // 左下角的印刷三角标记
        val bx = dp(26f)
        val by = h - dp(26f)
        val t1 = dp(9f)
        path.reset()
        path.moveTo(bx, by); path.lineTo(bx, by - t1); path.lineTo(bx + t1, by); path.close()
        p.style = Paint.Style.FILL
        p.color = a(s.soft, .8f)
        c.drawPath(path, p)
        val t2 = dp(5f)
        path.reset()
        path.moveTo(bx + dp(12f), by); path.lineTo(bx + dp(12f), by - t2); path.lineTo(bx + dp(12f) + t2, by); path.close()
        p.color = a(s.soft, .5f)
        c.drawPath(path, p)

        drawNoteText(c, note, s.ink, .9f, dp(26f), h - dp(96f), w - dp(26f), h - dp(30f), sizePx * .88f, face, Layout.Alignment.ALIGN_CENTER, 1.5f)
    }

    private fun frontNight(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace) {
        paperBase(c, w, h, true)
        val skyH = h * .248f
        drawStars(c, w, skyH)
        // 月牙
        val mr = dp(13f)
        val mx = w - dp(44f)
        val my = dp(44f)
        path.reset()
        path.addCircle(mx, my, mr, Path.Direction.CW)
        val cut = Path()
        cut.addCircle(mx + mr * .62f, my - mr * .30f, mr * .92f, Path.Direction.CW)
        path.op(cut, Path.Op.DIFFERENCE)
        p.style = Paint.Style.FILL
        p.color = 0x14DCE6FF
        c.drawCircle(mx, my, mr * 1.9f, p)
        p.color = 0xFFEFE8D2.toInt()
        c.drawPath(path, p)

        // 照片上沿原来有一道冷光线，横在星空和照片之间太扎眼，去掉了

        drawNoteText(c, note, 0xFFD7E1F5.toInt(), .62f, dp(26f), h - dp(78f), w - dp(26f), h - dp(28f), sizePx * .9f, face, Layout.Alignment.ALIGN_CENTER, 1.6f)
    }

    private fun frontInstant(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace, photo: RectF?) {
        paperBase(c, w, h, false)

        /*
         * 相纸的压痕。
         *
         * 真拍立得的照片是压进相纸里的，照片四周有一圈很细的凹槽：上沿一道暗、
         * 下沿一道亮。没有这道痕，照片看着就是「贴上去的」，不是「冲印出来的」。
         */
        val b = photo ?: photoBox(s, w, h)
        if (b.width() > 0f) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = max(dp(1.1f), 1f)
            p.color = a(0xFF000000.toInt(), .055f)
            rect.set(b.left - dp(1.8f), b.top - dp(1.8f), b.right + dp(1.8f), b.bottom + dp(1.8f))
            c.drawRect(rect, p)
            p.color = 0xD9FFFFFF.toInt()
            rect.set(b.left - dp(2.8f), b.top - dp(2.8f), b.right + dp(2.8f), b.bottom + dp(2.8f))
            c.drawRect(rect, p)
        }

        // 下方那条宽下巴，写字
        c.save()
        c.rotate(-1.2f, w / 2f, h * .885f)
        drawNoteText(
            c, note, s.ink, .95f,
            dp(24f), h * .808f, w - dp(24f), h * .966f,
            max(sizePx * 1.1f, dp(15f)), face,
            Layout.Alignment.ALIGN_CENTER, 1.66f
        )
        c.restore()
    }

    private fun frontKraft(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace) {
        paperTexture(c, w, h)
        // 胶带要压在照片上面，所以不在这里画，交给 drawTapes（单独一层 View）
        c.save()
        c.rotate(-1.2f, w / 2f, h * .88f)
        drawNoteText(
            c, note, 0xFF3E3120.toInt(), .95f,
            dp(30f), h * .79f, w - dp(30f), h - dp(24f),
            max(sizePx * 1.1f, dp(15f)), face,
            Layout.Alignment.ALIGN_CENTER, 1.6f
        )
        c.restore()
    }

    // ------------------------------------------------------------ 背面

    fun drawBack(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace) {
        if (w <= 0f || h <= 0f) return
        when (s.layout) {
            PcLayout.CLASSIC -> backClassic(c, s, w, h, note, sizePx, face)
            PcLayout.NIGHT -> backNight(c, s, w, h, note, sizePx, face)
            PcLayout.INSTANT -> backInstant(c, s, w, h, note, sizePx, face)
            PcLayout.KRAFT -> backKraft(c, s, w, h, note, sizePx, face)
        }
    }

    private fun backClassic(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace) {
        paperBase(c, w, h, false)
        framePair(c, s, w, h, .55f, .26f)

        // 中缝：把版面一分为二，右半是地址栏
        val mid = w * .463f
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(
            0f, h * .152f, 0f, h * .877f,
            intArrayOf(a(s.soft, 0f), a(s.soft, .55f), a(s.soft, .55f), a(s.soft, 0f)),
            floatArrayOf(0f, .12f, .88f, 1f), Shader.TileMode.CLAMP
        )
        c.drawRect(mid, h * .152f, mid + max(dp(1f), 1f), h * .877f, p)
        p.shader = null

        // 顶部装饰：双横线夹一枚菱形（代替原来那行 POST CARD）
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(.9f), 1f)
        p.color = a(s.soft, .7f)
        val ly = h * .088f
        c.drawLine(w * .10f, ly, w * .36f, ly, p)
        c.drawLine(w * .565f, ly, w * .90f, ly, p)
        diamond(c, mid, ly, dp(3.2f), s.paper, a(s.soft, .9f))
        p.color = a(s.soft, .38f)
        val ly2 = h * .112f
        c.drawLine(w * .17f, ly2, w * .34f, ly2, p)
        c.drawLine(w * .585f, ly2, w * .83f, ly2, p)

        // 左栏留言横线
        p.color = a(s.soft, .42f)
        p.strokeWidth = max(dp(.9f), 1f)
        val leftL = w * .082f
        val leftR = mid - dp(20f)
        var y = h * .248f
        while (y < h * .60f) {
            c.drawLine(leftL, y, leftR, y, p)
            y += h * .082f
        }

        // 右栏地址横线
        val rightL = mid + dp(22f)
        val rightR = w * .855f
        y = h * .585f
        while (y < h * .78f) {
            c.drawLine(rightL, y, rightR, y, p)
            y += h * .086f
        }

        stamp(c, s, w - dp(22f) - dp(52f), dp(22f), dp(52f), dp(64f), dashed = true, tone = a(s.ink, .38f))
        postmarkRing(c, s, w - dp(78f) - dp(24f), dp(44f), dp(24f), a(s.ink, .30f), wave = false, innerTick = true)

        drawNoteText(
            c, note, s.ink, .95f, leftL, h * .248f, leftR, h * .80f,
            sizePx, face, Layout.Alignment.ALIGN_NORMAL, 0f, h * .082f, h * .248f
        )
    }

    private fun backNight(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace) {
        paperBase(c, w, h, true)
        framePair(c, s, w, h, .16f, .07f)

        // 顶部一条发光线 + 菱形
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(.9f), 1f)
        p.color = 0x40A8C2FF
        val ly = h * .095f
        c.drawLine(w * .12f, ly, w * .40f, ly, p)
        c.drawLine(w * .60f, ly, w * .88f, ly, p)
        diamond(c, w / 2f, ly, dp(3.4f), s.paper, 0x80C8DAFF.toInt())

        p.color = a(0xFF8FA8E0.toInt(), .22f)
        var y = h * .352f
        val l = w * .113f
        val r = w * .887f
        while (y < h * .87f) {
            c.drawLine(l, y, r, y, p)
            y += h * .0905f
        }

        stamp(c, s, w - dp(22f) - dp(52f), dp(22f), dp(52f), dp(64f), dashed = false, tone = 0x6BA0C8FF.toInt(), glow = true)
        moonRing(c, w - dp(78f) - dp(30f), dp(96f), dp(30f))

        drawNoteText(
            c, note, 0xFFDDE6FA.toInt(), .92f, l, h * .352f, r, h * .86f,
            sizePx, face, Layout.Alignment.ALIGN_NORMAL, 0f, h * .0905f, h * .352f
        )
    }

    private fun backInstant(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace) {
        paperBase(c, w, h, false)
        // 相纸背：中间一枚压印圆环，没有别的印刷
        val cx = w / 2f
        val cy = h * .31f
        val r = w * .275f
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(1f), 1f)
        p.color = a(0xFF000000.toInt(), .07f)
        c.drawCircle(cx, cy, r, p)
        // 压印的立体感：上沿一道白，下沿一道灰
        p.color = 0xE6FFFFFF.toInt()
        rect.set(cx - r + dp(2f), cy - r, cx + r - dp(2f), cy + r)
        c.drawArc(rect, 186f, 168f, false, p)
        p.color = a(0xFF000000.toInt(), .05f)
        c.drawArc(rect, 6f, 168f, false, p)

        p.color = a(0xFF000000.toInt(), .06f)
        c.drawCircle(cx, cy, r * .80f, p)
        // 一圈极细刻度，让压印不只是一个空圆
        p.color = a(0xFF000000.toInt(), .05f)
        p.strokeWidth = max(dp(.8f), .9f)
        var i = 0
        while (i < 16) {
            val ang = (i * 22.5f) * PI.toFloat() / 180f
            val x1 = cx + cos(ang) * r * .58f
            val y1 = cy + sin(ang) * r * .58f
            val x2 = cx + cos(ang) * r * .72f
            val y2 = cy + sin(ang) * r * .72f
            c.drawLine(x1, y1, x2, y2, p)
            i++
        }

        c.save()
        c.rotate(-.8f, cx, h * .74f)
        drawNoteText(
            c, note, s.ink, .95f,
            dp(26f), h * .808f, w - dp(26f), h * .966f,
            max(sizePx * 1.05f, dp(15f)), face,
            Layout.Alignment.ALIGN_CENTER, 1.72f
        )
        c.restore()
    }

    private fun backKraft(c: Canvas, s: PcStyle, w: Float, h: Float, note: String, sizePx: Float, face: NoteFace) {
        paperTexture(c, w, h)
        // 右上：毛齿邮票 + 一小段胶带
        val sw = dp(56f)
        val sh = dp(68f)
        val sx = w - dp(26f) - sw
        val sy = dp(24f)
        c.save()
        c.rotate(4f, sx + sw / 2f, sy + sh / 2f)
        val sp = perforated(sx, sy, sx + sw, sy + sh, dp(5f))
        p.style = Paint.Style.FILL
        // 投影：同形状往右下挪一点，垫一层暗色
        p.color = 0x40000000
        c.save()
        c.translate(dp(1.5f), dp(2.5f))
        c.drawPath(sp, p)
        c.restore()
        p.color = 0xFFFBF5E7.toInt()
        c.drawPath(sp, p)
        // 邮票里的极简山形
        p.color = a(0xFF7A5636.toInt(), .42f)
        path.reset()
        path.moveTo(sx + dp(12f), sy + sh - dp(26f))
        path.lineTo(sx + dp(23f), sy + dp(20f))
        path.lineTo(sx + dp(32f), sy + dp(34f))
        path.lineTo(sx + dp(40f), sy + dp(24f))
        path.lineTo(sx + sw - dp(11f), sy + sh - dp(26f))
        path.close()
        c.drawPath(path, p)
        c.restore()

        // 左上：绳圈 + 垂下的绳
        rope(c, s, w, h)

        // 中央：白色吊牌贴纸，备注写在上面
        val lx = w * .147f
        val rx = w - w * .147f
        val ly = h * .30f
        val lh = min(h * .50f, h * .80f - ly)
        c.save()
        c.rotate(.9f, (lx + rx) / 2f, ly + lh / 2f)
        p.style = Paint.Style.FILL
        rect.set(lx, ly, rx, ly + lh)
        p.color = 0x33000000
        c.save()
        c.translate(0f, dp(3f))
        c.drawRoundRect(rect, dp(2f), dp(2f), p)
        c.restore()
        p.color = 0xFFFCF8EE.toInt()
        c.drawRoundRect(rect, dp(2f), dp(2f), p)
        // 吊牌穿孔
        p.color = 0xFFD9C3A3.toInt()
        c.drawCircle((lx + rx) / 2f, ly + dp(9f), dp(3.4f), p)
        c.restore()

        drawNoteText(c, note, 0xFF3C3222.toInt(), .95f, lx + dp(16f), ly + dp(20f), rx - dp(16f), ly + lh - dp(14f), sizePx, face, Layout.Alignment.ALIGN_NORMAL, 1.8f, dp(21f))

        // 右下：褪色圆戳（纯图形，没有字）
        postmarkRing(c, s, w - dp(52f), h - dp(50f), dp(24f), 0x8C95583A.toInt(), wave = false, innerTick = true)
    }

    // ------------------------------------------------------------ 零件

    /**
     * 纸的底子：极细的颗粒 + 一层斜向的环境光。
     *
     * 之前纸面是一块纯色，转到侧面时像一张塑料片。加这两层之后，就算完全平着看，
     * 也能感觉到这是一张有纤维、有厚薄的纸——颗粒只在侧光下显形，不会脏。
     */
    private fun paperBase(c: Canvas, w: Float, h: Float, dark: Boolean) {
        p.style = Paint.Style.FILL
        p.shader = BitmapShader(
            if (dark) grainDark else grainLight,
            Shader.TileMode.REPEAT, Shader.TileMode.REPEAT
        )
        p.color = 0xFFFFFFFF.toInt()
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null

        // 左上微亮、右下微暗，像被一盏灯斜照着
        p.shader = LinearGradient(
            0f, 0f, w * .95f, h,
            intArrayOf(
                if (dark) 0x14FFFFFF else 0x18FFFFFF,
                if (dark) 0x00FFFFFF else 0x06FFFFFF,
                if (dark) 0x26000000 else 0x0E6B5A3E
            ),
            floatArrayOf(0f, .46f, 1f), Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null
    }

    /**
     * 牛皮纸的胶带。
     *
     * 胶带是贴在照片四个角上的，一半压照片、一半落在纸上，所以必须画在照片上面，
     * 不能跟纸面一起画（那样会被照片盖掉）。Activity 里单独放了一层 View 专门画它。
     * 照片整体转了 -2°，胶带跟着转，不然角就对不上。
     */
    fun drawTapes(c: Canvas, s: PcStyle, w: Float, h: Float, photo: RectF?) {
        if (s.layout != PcLayout.KRAFT) return
        val b = photo ?: photoBox(s, w, h)
        if (b.width() <= 0f || b.height() <= 0f) return
        val tw = dp(50f)
        val th = dp(16f)
        val cx = b.centerX()
        val cy = b.centerY()
        c.save()
        c.rotate(-2f, cx, cy)
        /*
         * 胶带贴在照片的四个角上，长边和那个角的对角线垂直。
         *
         * 这样胶带是横着跨过角尖的：一半落在照片外面（牛皮纸上），一半压在照片角上，
         * 角尖正好卡在胶带中间，像把照片的角塞进了胶带底下。
         * 四个角的对角线方向不同，所以两条用 +45°、两条用 -45°，才各自垂直。
         */
        tape(c, b.left, b.top, 135f, tw, th)
        tape(c, b.right, b.top, 45f, tw, th)
        tape(c, b.left, b.bottom, 45f, tw, th)
        tape(c, b.right, b.bottom, 135f, tw, th)
        c.restore()
    }

    /**
     * 牛皮纸的底纹。
     *
     * 之前那版纤维太密，远看像木板的纹路。这里只留稀稀的几十根短纤维和
     * 极淡的杂点，纸的质感靠颜色和胶带、标签、绳子这些实物撑起来。
     */
    private fun paperTexture(c: Canvas, w: Float, h: Float) {
        val sh = kraftShader ?: BitmapShader(kraftTex, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            .also { kraftShader = it }
        p.shader = sh
        p.style = Paint.Style.FILL
        p.color = 0xFFFFFFFF.toInt()
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null

        // 大块的柔和明暗，让纸看起来不匀
        val tone = Paint(Paint.ANTI_ALIAS_FLAG)
        tone.shader = RadialGradient(
            w * .24f, h * .12f, w * .92f,
            intArrayOf(0x38FFF6E2, 0x00FFF6E2), null, Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, tone)
        tone.shader = RadialGradient(
            w * .80f, h * .86f, w * .95f,
            intArrayOf(0x1A7A5834, 0x007A5834), null, Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, tone)
    }

    private fun framePair(c: Canvas, s: PcStyle, w: Float, h: Float, outer: Float, inner: Float) {
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(1.1f), 1.5f)
        p.color = a(s.soft, outer)
        val r1 = dp(12f)
        c.drawRoundRect(r1, r1, w - r1, h - r1, dp(2.5f), dp(2.5f), p)
        p.strokeWidth = max(dp(.9f), 1f)
        p.color = a(s.soft, inner)
        val r2 = dp(16f)
        c.drawRoundRect(r2, r2, w - r2, h - r2, dp(2f), dp(2f), p)
    }

    private fun diamond(c: Canvas, cx: Float, cy: Float, r: Float, fill: Int, stroke: Int) {
        path.reset()
        path.moveTo(cx, cy - r); path.lineTo(cx + r, cy); path.lineTo(cx, cy + r); path.lineTo(cx - r, cy)
        path.close()
        p.style = Paint.Style.FILL
        p.color = fill
        c.drawPath(path, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(.8f), 1f)
        p.color = stroke
        c.drawPath(path, p)
    }

    private fun stamp(
        c: Canvas, s: PcStyle, x: Float, y: Float, w: Float, h: Float,
        dashed: Boolean, tone: Int, glow: Boolean = false
    ) {
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(1.1f), 1.2f)
        p.color = tone
        p.pathEffect = if (dashed) DashPathEffect(floatArrayOf(dp(3f), dp(2.6f)), 0f) else null
        rect.set(x, y, x + w, y + h)
        if (glow) {
            // 发光：外面套一圈更淡的描边
            p.color = 0x2270A0FF
            p.strokeWidth = max(dp(4.5f), 4f)
            c.drawRoundRect(rect, dp(2f), dp(2f), p)
            p.strokeWidth = max(dp(1.1f), 1.2f)
            p.color = tone
        }
        c.drawRoundRect(rect, dp(2f), dp(2f), p)
        p.pathEffect = null

        // 邮票里的小图案：几颗星点，不写字
        p.style = Paint.Style.FILL
        p.color = a(tone, .55f)
        val dots = floatArrayOf(.30f, .30f, .58f, .24f, .45f, .48f, .70f, .40f, .38f, .62f, .62f, .58f)
        var i = 0
        while (i < dots.size) {
            c.drawCircle(x + w * dots[i], y + h * dots[i + 1], max(dp(1.1f), 1.1f), p)
            i += 2
        }
    }

    /** 邮戳：双圆环 + 可选的横向波纹，全图形，没有字 */
    private fun postmarkRing(
        c: Canvas, s: PcStyle, cx: Float, cy: Float, r: Float,
        tone: Int, wave: Boolean, innerTick: Boolean = false
    ) {
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(.9f), 1f)
        p.color = tone
        c.drawCircle(cx, cy, r, p)
        p.color = a(tone, .55f)
        c.drawCircle(cx, cy, r * .82f, p)

        if (innerTick) {
            // 内圈一圈刻度，像日期戳的齿
            var i = 0
            while (i < 12) {
                val ang = i * 30f * PI.toFloat() / 180f
                val x1 = cx + cos(ang) * r * .60f
                val y1 = cy + sin(ang) * r * .60f
                val x2 = cx + cos(ang) * r * .76f
                val y2 = cy + sin(ang) * r * .76f
                c.drawLine(x1, y1, x2, y2, p)
                i++
            }
        }

        if (wave) {
            // 邮戳右侧的波纹（盖在邮票方向）
            p.strokeWidth = max(dp(.8f), .9f)
            p.color = a(tone, .7f)
            var k = 0
            while (k < 3) {
                val yy = cy - r * .46f + k * r * .46f
                c.drawLine(cx + r * 1.02f, yy, cx + r * 1.52f, yy, p)
                k++
            }
        }
    }

    /** 月相环：8 个明暗渐变的圆围成一圈，纯图形 */
    private fun moonRing(c: Canvas, cx: Float, cy: Float, r: Float) {
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(.8f), .9f)
        p.color = 0x33A0BCFF
        p.pathEffect = DashPathEffect(floatArrayOf(dp(2f), dp(3f)), 0f)
        c.drawCircle(cx, cy, r, p)
        p.pathEffect = null

        p.style = Paint.Style.FILL
        var i = 0
        while (i < 8) {
            val ang = (i * 45f - 90f) * PI.toFloat() / 180f
            val x = cx + cos(ang) * r * .80f
            val y = cy + sin(ang) * r * .80f
            val lit = .96f - (i / 7f) * .82f
            p.color = a(0xFFCFDDFF.toInt(), lit)
            c.drawCircle(x, y, dp(4.2f), p)
            i++
        }
        // 中心一个空心圆，替代原来的 LUMA 字样
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(dp(.8f), .9f)
        p.color = 0x66AFC8F5
        c.drawCircle(cx, cy, dp(6f), p)
    }

    /** 星空：固定种子的星点，尺寸变了位置也跟着缩放 */
    private fun drawStars(c: Canvas, w: Float, h: Float) {
        p.style = Paint.Style.FILL
        for (st in STARS) {
            p.color = a(0xFFEAF1FF.toInt(), st.third * .85f)
            c.drawCircle(st.first * w, st.second * h, max(dp(st.third * 1.1f), .8f), p)
        }
    }

    /**
     * 一条半透明胶带。
     *
     * 用的是很淡的米色，alpha 只有 0x74，能透过它看见底下照片的颜色——真胶带就是这样。
     * 中间一道更亮的横向反光做出「有光泽的塑料膜」，上下各一道毛边表示被撕开的边。
     */
    private fun tape(c: Canvas, cx: Float, cy: Float, angle: Float, tw: Float, th: Float) {
        c.save()
        c.rotate(angle, cx, cy)
        val l = cx - tw / 2f
        val r = cx + tw / 2f
        val t = cy - th / 2f
        val b = cy + th / 2f

        p.style = Paint.Style.FILL
        p.color = 0x86F7EEDA.toInt()
        rect.set(l, t, r, b)
        c.drawRect(rect, p)

        // 中间那道反光
        p.color = 0x3CFFFFFF
        c.drawRect(l, t + th * .20f, r, t + th * .44f, p)
        // 上下毛边
        p.color = 0x5CFFFFFF
        c.drawRect(l, t, r, t + max(dp(.9f), .9f), p)
        p.color = 0x1F7A5836
        c.drawRect(l, b - max(dp(.9f), .9f), r, b, p)
        // 两端剪断的暗边
        p.color = 0x24FFFFFF
        c.drawRect(l, t, l + max(dp(.9f), .9f), b, p)
        c.drawRect(r - max(dp(.9f), .9f), t, r, b, p)
        c.restore()
    }

    /** 麻绳：一个斜纹圆环 + 一段垂下来的绳身 */
    private fun rope(c: Canvas, s: PcStyle, w: Float, h: Float) {
        val cx = dp(34f)
        val cy = dp(38f)
        val r = dp(13f)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(3.4f)
        p.color = 0xFFA8834F.toInt()
        c.drawCircle(cx, cy, r, p)
        p.strokeWidth = dp(1.4f)
        p.color = 0x66F0DCB8
        c.drawCircle(cx, cy, r + dp(1.2f), p)

        c.save()
        c.rotate(22f, cx, cy + r)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(2.6f)
        p.color = 0xFFA8834F.toInt()
        c.drawLine(cx, cy + r, cx, cy + r + dp(70f), p)
        // 绳身的斜纹：用短线段压一层深色
        p.strokeWidth = dp(1.1f)
        p.color = 0x558A6A41
        var y = cy + r + dp(2f)
        while (y < cy + r + dp(70f)) {
            c.drawLine(cx - dp(1.4f), y, cx + dp(1.4f), y + dp(2.6f), p)
            y += dp(4.2f)
        }
        c.restore()
    }

    /** 毛齿邮票的轮廓：矩形挖掉四边一排半圆 */
    private fun perforated(l: Float, t: Float, r: Float, b: Float, tooth: Float): Path {
        val base = Path()
        base.addRect(l, t, r, b, Path.Direction.CW)
        val holes = Path()
        var x = l + tooth * 1.6f
        while (x < r - tooth) {
            holes.addCircle(x, t, tooth * .62f, Path.Direction.CW)
            holes.addCircle(x, b, tooth * .62f, Path.Direction.CW)
            x += tooth * 2f
        }
        var y = t + tooth * 1.6f
        while (y < b - tooth) {
            holes.addCircle(l, y, tooth * .62f, Path.Direction.CW)
            holes.addCircle(r, y, tooth * .62f, Path.Direction.CW)
            y += tooth * 2f
        }
        base.op(holes, Path.Op.DIFFERENCE)
        return base
    }

    // ------------------------------------------------------------ 文字

    /**
     * 画备注。空备注什么都不画——卡面上不留任何写死的提示语。
     */
    private fun drawNoteText(
        c: Canvas, note: String, color: Int, alphaF: Float,
        left: Float, top: Float, right: Float, bottom: Float,
        sizePx: Float, face: NoteFace, align: Layout.Alignment,
        lineMul: Float, minLine: Float = 0f, baselineAt: Float = Float.NaN
    ) {
        val text = note.trim()
        if (text.isEmpty()) return
        val areaW = right - left
        if (areaW <= dp(20f) || bottom <= top + dp(10f)) return

        tp.typeface = face.typeface
        tp.textSize = sizePx
        tp.color = a(color, alphaF)
        tp.letterSpacing = face.spacing
        tp.textAlign = Paint.Align.LEFT
        val fm = tp.fontMetrics
        val lineH = max(sizePx * lineMul, minLine)

        val layout = StaticLayout.Builder.obtain(text, 0, text.length, tp, areaW.toInt())
            .setAlignment(align)
            .setIncludePad(false)
            .setLineSpacing(lineH - (fm.descent - fm.ascent), 1f)
            .build()

        // 有横线的版式要让第一行基线正好压在第一条线上，否则字会被线穿过
        val y = if (baselineAt.isNaN()) top else baselineAt - layout.getLineBaseline(0) - fm.descent - dp(3f)
        c.save()
        c.clipRect(left, minOf(top, y), right, bottom)
        c.translate(left, y)
        layout.draw(c)
        c.restore()
    }


    private fun a(color: Int, f: Float): Int {
        val al = ((color ushr 24) * f).toInt().coerceIn(0, 255)
        return (al shl 24) or (color and 0xFFFFFF)
    }

    companion object {

        /** 白纸的颗粒：极淡的灰点，侧着看才显形 */
        private val grainLight: Bitmap by lazy { grainTile(false) }

        /** 深色纸的颗粒：极淡的白点 */
        private val grainDark: Bitmap by lazy { grainTile(true) }

        private fun grainTile(dark: Boolean): Bitmap {
            val n = 180
            val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bmp)
            val pp = Paint()
            val rnd = Random(if (dark) 991 else 337)
            var i = 0
            while (i < 1500) {
                pp.color = when {
                    dark && rnd.nextBoolean() -> 0x0AFFFFFF
                    dark -> 0x07000000
                    rnd.nextBoolean() -> 0x0BFFFFFF
                    else -> 0x06000000
                }
                cv.drawPoint(rnd.nextFloat() * n, rnd.nextFloat() * n, pp)
                i++
            }
            // 几根极淡的纤维，让纸不是一个方向
            pp.strokeWidth = 1f
            i = 0
            while (i < 24) {
                val x = rnd.nextFloat() * n
                val y = rnd.nextFloat() * n
                val len = 3f + rnd.nextFloat() * 6f
                val ang = rnd.nextFloat() * PI.toFloat()
                pp.color = if (dark) 0x08FFFFFF else 0x07FFFFFF
                cv.drawLine(x, y, x + cos(ang) * len, y + sin(ang) * len, pp)
                i++
            }
            return bmp
        }

        /** 牛皮纸底纹：稀疏短纤维 + 极淡杂点 */
        private val kraftTex: Bitmap by lazy {
            val n = 320
            val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bmp)
            val pp = Paint(Paint.ANTI_ALIAS_FLAG)
            val rnd = Random(4242)
            pp.strokeWidth = 1f
            var i = 0
            while (i < 34) {
                val x = rnd.nextFloat() * n
                val y = rnd.nextFloat() * n
                val len = 2.5f + rnd.nextFloat() * 5.5f
                val ang = rnd.nextFloat() * PI.toFloat()
                pp.color = if (rnd.nextBoolean()) 0x0BFFF8E8 else 0x085A4028
                cv.drawLine(x, y, x + cos(ang) * len, y + sin(ang) * len, pp)
                i++
            }
            i = 0
            while (i < 210) {
                pp.color = if (rnd.nextBoolean()) 0x06FFFFFF else 0x05000000
                cv.drawPoint(rnd.nextFloat() * n, rnd.nextFloat() * n, pp)
                i++
            }
            bmp
        }

        /** 星空：46 颗固定位置的星，第三个数是亮度 */
        private val STARS: List<Triple<Float, Float, Float>> = run {
            val rnd = Random(20260412)
            val out = ArrayList<Triple<Float, Float, Float>>(46)
            repeat(46) {
                out.add(
                    Triple(
                        .04f + rnd.nextFloat() * .92f,
                        .03f + rnd.nextFloat() * .88f,
                        .30f + rnd.nextFloat() * .70f
                    )
                )
            }
            out
        }
    }
}
