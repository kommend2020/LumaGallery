package com.luma.gallery.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 全局配色。所有界面都是用代码构建视图、直接读这里的颜色，
 * 所以切换深浅色只需要在 Activity 创建视图之前调用 [apply]，
 * 然后把界面重建一次即可，不需要写两套 XML 主题。
 */
object Palette {
    var dark = true
        private set

    var BG = 0xFF08080A.toInt()
        private set
    var SURFACE = 0xFF141419.toInt()
        private set
    var SURFACE_HI = 0xFF20202A.toInt()
        private set

    /** 卡片渐变的两端：上略亮、下略暗，1~2% 的落差就够让平面「有厚度」 */
    var SURFACE_TOP = 0xFF1A1A21.toInt()
        private set
    var SURFACE_BOTTOM = 0xFF111116.toInt()
        private set
    var TEXT = 0xFFF4F4F7.toInt()
        private set
    var TEXT_DIM = 0xFF8E8E9C.toInt()
        private set
    var TEXT_FAINT = 0xFF5E5E6B.toInt()
        private set
    var ACCENT = 0xFF7C5CFF.toInt()
        private set
    var ACCENT_SOFT = 0x337C5CFF
        private set
    var ACCENT2 = 0xFF39D2C0.toInt()
        private set
    var DANGER = 0xFFFF5A5F.toInt()
        private set
    var DIVIDER = 0x14FFFFFF
        private set
    var SCRIM = 0xB3000000.toInt()
        private set

    /** 胶囊按钮 / 开关的底色 */
    var PILL = 0x1FFFFFFF
        private set

    /** 细描边 */
    var STROKE = 0x1FFFFFFF
        private set

    /** 卡片自己的描边：比通用描边更淡，只用来交代边界，不抢内容 */
    var STROKE_SOFT = 0x0FFFFFFF
        private set

    /** 透明底按钮按下时的水波纹 */
    var PRESS = 0x22FFFFFF
        private set

    /** 悬浮工具条（底部操作栏）的底色 */
    var CARD_BAR = 0xF21A1A22.toInt()
        private set

    /** 行内浅底块（勾选行、信息块）。深色用提亮，浅色用压暗，不能写死白色 */
    var ROW_TINT = 0x0DFFFFFF
        private set

    /** 未勾选的方框描边：深色下是淡白，浅色下必须是深灰，否则在白底上直接消失 */
    var CHECK_BORDER = 0x55FFFFFF
        private set

    /** 图片查看器的极限背景：浅色模式下也建议用纯黑，避免看片时白底刺眼 */
    var VIEWER_BG = 0xFF000000.toInt()
        private set

    fun apply(dark: Boolean) {
        this.dark = dark
        if (dark) {
            BG = 0xFF08080A.toInt()
            SURFACE = 0xFF141419.toInt()
            SURFACE_HI = 0xFF20202A.toInt()
            SURFACE_TOP = 0xFF1A1A21.toInt()
            SURFACE_BOTTOM = 0xFF111116.toInt()
            TEXT = 0xFFF4F4F7.toInt()
            TEXT_DIM = 0xFF8E8E9C.toInt()
            TEXT_FAINT = 0xFF5E5E6B.toInt()
            ACCENT = 0xFF7C5CFF.toInt()
            ACCENT_SOFT = 0x337C5CFF
            ACCENT2 = 0xFF39D2C0.toInt()
            DANGER = 0xFFFF5A5F.toInt()
            DIVIDER = 0x14FFFFFF
            SCRIM = 0xB3000000.toInt()
            PILL = 0x1FFFFFFF
            STROKE = 0x1FFFFFFF
            STROKE_SOFT = 0x0FFFFFFF
            PRESS = 0x22FFFFFF
            CARD_BAR = 0xF21A1A22.toInt()
            ROW_TINT = 0x0DFFFFFF
            CHECK_BORDER = 0x55FFFFFF
            VIEWER_BG = 0xFF000000.toInt()
        } else {
            BG = 0xFFF5F5F7.toInt()
            SURFACE = 0xFFFFFFFF.toInt()
            SURFACE_HI = 0xFFEAEAF0.toInt()
            SURFACE_TOP = 0xFFFFFFFF.toInt()
            SURFACE_BOTTOM = 0xFFFAFAFD.toInt()
            TEXT = 0xFF16161C.toInt()
            TEXT_DIM = 0xFF6C6C7A.toInt()
            TEXT_FAINT = 0xFF9C9CA8.toInt()
            ACCENT = 0xFF6244E8.toInt()
            ACCENT_SOFT = 0x1F6244E8
            ACCENT2 = 0xFF17A398.toInt()
            DANGER = 0xFFE8454B.toInt()
            DIVIDER = 0x14000000
            SCRIM = 0x66000000
            PILL = 0x14000000
            STROKE = 0x1A000000
            STROKE_SOFT = 0x0D000000
            PRESS = 0x1A000000
            CARD_BAR = 0xF7FFFFFF.toInt()
            ROW_TINT = 0x0A000000
            CHECK_BORDER = 0x4D16161C
            VIEWER_BG = 0xFF000000.toInt()
        }
    }
}

fun Context.dpf(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun Context.spf(v: Float): Float = v * resources.displayMetrics.scaledDensity

fun roundedDrawable(color: Int, radiusPx: Int, strokeWidth: Int = 0, strokeColor: Int = 0): GradientDrawable {
    val d = GradientDrawable()
    d.shape = GradientDrawable.RECTANGLE
    d.cornerRadius = radiusPx.toFloat()
    d.setColor(color)
    if (strokeWidth > 0) d.setStroke(strokeWidth, strokeColor)
    return d
}

/**
 * 卡片背景：上亮下暗的极浅渐变 + 一圈淡描边。
 *
 * 为什么要渐变：纯色卡片在深色背景上就是一块平板，网格里几十块并排时
 * 边界全靠描边，看起来像表格；一点纵向落差就能把「一张卡片」和「背景」
 * 分开，而且这是 drawable 自带的渐变，不额外增加绘制层，滚动不吃性能。
 */
fun Context.cardDrawable(
    radiusDp: Float,
    top: Int = Palette.SURFACE_TOP,
    bottom: Int = Palette.SURFACE_BOTTOM,
    strokeDp: Float = 1f,
    strokeColor: Int = Palette.STROKE_SOFT
): GradientDrawable {
    val d = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom))
    d.shape = GradientDrawable.RECTANGLE
    d.cornerRadius = dpf(radiusDp).toFloat()
    if (strokeDp > 0f) d.setStroke(dpf(strokeDp).coerceAtLeast(1), strokeColor)
    return d
}

/** 只给「悬浮」元素用的投影：卡片别用，几百个 View 各一层阴影会拖慢滚动 */
fun View.softElevation(dp: Float) {
    elevation = context.dpf(dp).toFloat()
}

fun Context.rippleBg(color: Int, radiusPx: Int, rippleColor: Int = Palette.PILL): RippleDrawable {
    val content = roundedDrawable(color, radiusPx)
    val mask = roundedDrawable(Color.WHITE, radiusPx)
    return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
}

/**
 * 两种字重只解析一次。
 *
 * `Typeface.create()` 每次都要解析字体族名、查系统字体表；界面上每一格、每一行
 * 文字都走 [textView]，几千个 View 就是几千次解析。系统字体在进程内不会变，
 * 缓存下来完全安全。
 */
private val TF_REGULAR: Typeface by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
private val TF_MEDIUM: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }

fun Context.textView(
    text: CharSequence = "",
    sizeSp: Float = 14f,
    color: Int = Palette.TEXT,
    medium: Boolean = false
): TextView {
    val tv = TextView(this)
    tv.text = text
    tv.setTextColor(color)
    tv.textSize = sizeSp
    tv.typeface = if (medium) TF_MEDIUM else TF_REGULAR
    tv.includeFontPadding = false
    return tv
}

fun Context.iconView(resId: Int, sizeDp: Float = 22f, tint: Int = Palette.TEXT): ImageView {
    val iv = ImageView(this)
    iv.setImageResource(resId)
    iv.setColorFilter(tint)
    val s = dpf(sizeDp)
    iv.layoutParams = LinearLayout.LayoutParams(s, s)
    iv.scaleType = ImageView.ScaleType.FIT_CENTER
    return iv
}

fun Context.touchable(view: View, sizeDp: Float = 44f): View {
    val s = dpf(sizeDp)
    view.layoutParams = LinearLayout.LayoutParams(s, s)
    view.background = rippleBg(Color.TRANSPARENT, dpf(sizeDp / 2f), Palette.PRESS)
    return view
}

fun Context.hLine(heightPx: Int = 1, color: Int = Palette.DIVIDER): View {
    val v = View(this)
    v.setBackgroundColor(color)
    v.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, heightPx)
    return v
}

fun Context.vSpace(dp: Float): View {
    val v = View(this)
    v.layoutParams = LinearLayout.LayoutParams(1, dpf(dp))
    return v
}

fun Context.hSpace(dp: Float): View {
    val v = View(this)
    v.layoutParams = LinearLayout.LayoutParams(dpf(dp), 1)
    return v
}

fun Context.row(): LinearLayout {
    val l = LinearLayout(this)
    l.orientation = LinearLayout.HORIZONTAL
    l.gravity = Gravity.CENTER_VERTICAL
    return l
}

/**
 * 永远正方形的容器：高度不取外部传入的像素值，而是等于**实际测量到的宽度**。
 *
 * 网格里的格子以前都把「上一次算好的像素值」当高度（`lp.height = cellSize`），
 * 一旦宽度变了而那份值还没刷新（改列数、首次布局时宽度还是 0、从别的页面回来），
 * 就会出现某一格被压扁、整屏一张大一张小的情况。形状交给实际宽度决定，这类问题从根上消失。
 */
open class SquareFrame(context: Context) : FrameLayout(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        if (wMode == MeasureSpec.EXACTLY && wSize > 0) {
            super.onMeasure(
                widthMeasureSpec,
                MeasureSpec.makeMeasureSpec(wSize, MeasureSpec.EXACTLY)
            )
            return
        }
        // 宽度还没定下来（WRAP_CONTENT / UNSPECIFIED）：先正常量一次，再按量到的宽度补成正方形
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = measuredWidth
        if (w > 0 && measuredHeight != w) {
            setMeasuredDimension(w, w)
        }
    }
}

fun Context.col(): LinearLayout {
    val l = LinearLayout(this)
    l.orientation = LinearLayout.VERTICAL
    return l
}

/**
 * 强制单行 + 放不下时自动缩字号。
 *
 * 中文按钮最尴尬的情况是「多出一个字就整行换行」：一行按钮高度翻倍、旁边几个
 * 却还是单行，版面立刻歪掉。字号只缩不涨（最多缩到 [minSp]），宽度够时和原来
 * 完全一致；真的到极限才省略，所以正常字号下观感不变。
 */
fun TextView.fitOneLine(minSp: Float = 10f): TextView {
    isSingleLine = true
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val cur = textSize / resources.displayMetrics.scaledDensity
        val maxSp = cur.roundToInt().coerceAtLeast(minSp.ceilToInt())
        val floor = minSp.coerceAtMost(maxSp.toFloat()).toInt().coerceAtLeast(6)
        if (floor < maxSp) {
            runCatching {
                setAutoSizeTextTypeUniformWithConfiguration(
                    floor, maxSp, 1, TypedValue.COMPLEX_UNIT_SP
                )
            }
        }
    }
    return this
}

private fun Float.ceilToInt(): Int = kotlin.math.ceil(this.toDouble()).toInt()

/**
 * 点按反馈：按下时轻微缩小（[scale]），松手回弹。
 *
 * 只给「按钮类」用——网格里的格子不加：列表滚动时手指擦过每一格都缩一下，
 * 反而像画面在抖。这里返回 false，不拦截事件，原有的水波纹与点击照常工作。
 */
fun View.pressFeedback(down: Float = 0.955f) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate()
                .scaleX(down).scaleY(down)
                .setDuration(90)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate()
                .scaleX(1f).scaleY(1f)
                .setDuration(150)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
                .start()
        }
        false
    }
}

/**
 * 网格格子的点按反馈。
 *
 * 和 [pressFeedback] 的差别在于「什么时候开始缩」：
 * 网格里手指按下去十有八九是要滚动，按下去立刻缩，整片格子会跟着抖。
 * 所以先等 70ms——这期间只要移动超过 touch slop、或者收到 CANCEL，就撤销；
 * 真的是「按下去没动」才缩。松手回弹那一下和按钮完全一致。
 *
 * 监听挂在 [View]（通常是 RecyclerView 的 itemView）上，缩放作用在 [target]
 * （通常是格子内部那张卡片），这样格子之间的间距不会被一起缩掉。
 */
fun View.tapFeedback(scale: Float = 0.96f, target: View? = null) {
    val inner = target ?: this
    val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    var downX = 0f
    var downY = 0f
    var holding = false

    fun spring() {
        if (inner.scaleX == 1f && inner.scaleY == 1f) return
        inner.animate().scaleX(1f).scaleY(1f)
            .setDuration(160)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
            .start()
    }

    val shrink = Runnable {
        if (!holding || !isAttachedToWindow) {
            holding = false
            return@Runnable
        }
        inner.animate().scaleX(scale).scaleY(scale)
            .setDuration(110)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX
                downY = e.rawY
                holding = true
                v.removeCallbacks(shrink)
                v.postDelayed(shrink, 70)
            }

            MotionEvent.ACTION_MOVE -> {
                if (holding &&
                    (kotlin.math.abs(e.rawX - downX) > slop ||
                        kotlin.math.abs(e.rawY - downY) > slop)
                ) {
                    holding = false
                    v.removeCallbacks(shrink)
                    spring()
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                holding = false
                v.removeCallbacks(shrink)
                spring()
            }
        }
        false
    }
}

fun Context.pillButton(
    label: String,
    bgColor: Int,
    textColor: Int,
    sizeSp: Float = 14f,
    hPadding: Float = 16f,
    vPadding: Float = 10f,
    minSp: Float = (sizeSp - 2.5f).coerceAtLeast(9.5f)
): TextView {
    val tv = textView(label, sizeSp, textColor, true)
    tv.gravity = Gravity.CENTER
    tv.setPadding(dpf(hPadding), dpf(vPadding), dpf(hPadding), dpf(vPadding))
    tv.background = rippleBg(bgColor, dpf(999f))
    tv.fitOneLine(minSp)
    tv.pressFeedback()
    return tv
}
