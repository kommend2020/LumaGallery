package com.luma.gallery.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.luma.gallery.R

/**
 * 下拉刷新（带「下拉过半屏进入私密文件夹」）。
 *
 * 没用 SwipeRefreshLayout，原因有两个：
 * 1. 它只认「刷新」一种结果，放不进第二条更深的阈值；
 * 2. 它的转圈指示器是系统样式，和 Luma 的深色风格不搭。
 *
 * 交互分成两段（都在列表已经到顶时才开始）：
 *
 * · 短下拉：内容整块跟着手指往下走，缺口里出现刷新图标，过 [refreshAt] 松手就刷新；
 * · 长下拉：拉过半屏（[commitAt]）**不用松手**，内容继续往下滑走，露出底下的
 *   私密面板，滑完直接进密码页——手感和「把屏幕推下去」一致。
 *
 * 关键点：内容必须真的跟着手指位移（[applyPull] 里对子 View 做 translationY），
 * 而不是只在原地露一个图标。否则图标会压在第一行缩略图上，看着像坏了。
 *
 * 第二档只有 [secretEnabled] 为 true 时才生效（在私密文件夹内部就关掉，
 * 免得在里面下拉又把自己弹回密码页）。
 */
class PullRefreshLayout @JvmOverloads constructor(
    context: android.content.Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var onRefresh: (() -> Unit)? = null
    var onSecret: (() -> Unit)? = null

    /** 是否允许「下拉过半屏进入私密文件夹」这一档 */
    var secretEnabled: Boolean = false
        set(value) {
            field = value
            if (!value && pull > refreshAt) applyPull(refreshAt * 0.9f)
        }

    /** 第一档阈值：出现刷新图标、松手刷新 */
    private val refreshAt = dpf(72f)

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var startY = 0f
    private var pull = 0f
    private var dragging = false
    private var settling = false
    private var refreshing = false

    /** 已经越过半屏、正在往下滑走进私密（这段里不再接受手指） */
    private var committing = false

    /** 垫在最底层：内容滑走之后露出来的私密面板 */
    private lateinit var panel: FrameLayout
    /** 第一档的小刷新图标 */
    private lateinit var indicator: LinearLayout
    private lateinit var icon: ImageView
    private lateinit var label: TextView
    /** 第二档的大提示（锁 + 文案），和刷新图标交叉淡入淡出，不重叠 */
    private lateinit var vaultBox: LinearLayout
    private lateinit var vaultLock: ImageView
    private lateinit var vaultTitle: TextView
    private lateinit var vaultSub: TextView

    /** 容器外面的视图（比如空状态）也要跟着一起走，否则会留在原地和面板重叠 */
    private val followViews = ArrayList<View>()

    private val animator: ValueAnimator = ValueAnimator.ofFloat(0f, 1f)

    init {
        panel = FrameLayout(context).apply {
            // 露出来的这块底就是普通背景本身，不再垫一层紫色渐变。
            // 之前用紫→黑渐变，一旦下拉就整屏泛紫，和 Luma 平时的深灰底反差太大。
            setBackgroundColor(Palette.BG)
            visibility = View.GONE
        }
        // index 0：永远垫底，后面加进来的列表会盖在它上面
        addView(panel, 0, LayoutParams(-1, -1))

        indicator = LinearLayout(context)
        indicator.orientation = LinearLayout.VERTICAL
        indicator.gravity = Gravity.CENTER_HORIZONTAL
        indicator.visibility = View.INVISIBLE

        val circle = FrameLayout(context)
        circle.background = roundedDrawable(Palette.SURFACE_HI, dpi(21f), dpi(1f), Palette.STROKE)
        icon = ImageView(context)
        icon.setImageResource(R.drawable.ic_refresh)
        icon.setColorFilter(Palette.TEXT_DIM)
        val ilp = FrameLayout.LayoutParams(dpi(19f), dpi(19f))
        ilp.gravity = Gravity.CENTER
        circle.addView(icon, ilp)
        indicator.addView(circle, LinearLayout.LayoutParams(dpi(42f), dpi(42f)))

        label = TextView(context).apply {
            text = "下拉刷新"
            setTextColor(Palette.TEXT_DIM)
            textSize = 11.5f
            gravity = Gravity.CENTER
        }
        val llp = LinearLayout.LayoutParams(-2, -2)
        llp.topMargin = dpi(7f)
        indicator.addView(label, llp)

        val lp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        addView(indicator, lp)

        vaultBox = LinearLayout(context)
        vaultBox.orientation = LinearLayout.VERTICAL
        vaultBox.gravity = Gravity.CENTER_HORIZONTAL
        vaultBox.visibility = View.INVISIBLE

        val lockCircle = FrameLayout(context)
        lockCircle.background = roundedDrawable(0x2E7C5CFF, dpi(28f), dpi(1f), 0x557C5CFF)
        vaultLock = ImageView(context)
        vaultLock.setImageResource(R.drawable.ic_lock)
        vaultLock.setColorFilter(if (Palette.dark) 0xFFB9A9FF.toInt() else Palette.ACCENT)
        val klp = FrameLayout.LayoutParams(dpi(24f), dpi(24f))
        klp.gravity = Gravity.CENTER
        lockCircle.addView(vaultLock, klp)
        vaultBox.addView(lockCircle, LinearLayout.LayoutParams(dpi(56f), dpi(56f)))

        vaultTitle = TextView(context).apply {
            text = "私密文件夹"
            setTextColor(if (Palette.dark) 0xFFB9A9FF.toInt() else Palette.ACCENT)
            textSize = 13.5f
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        val vtl = LinearLayout.LayoutParams(-2, -2)
        vtl.topMargin = dpi(10f)
        vaultBox.addView(vaultTitle, vtl)

        vaultSub = TextView(context).apply {
            text = "继续下拉"
            setTextColor(Palette.TEXT_DIM)
            textSize = 11.5f
            gravity = Gravity.CENTER
        }
        val vsl = LinearLayout.LayoutParams(-2, -2)
        vsl.topMargin = dpi(4f)
        vaultBox.addView(vaultSub, vsl)

        addView(vaultBox, lp)
    }

    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun dpi(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    /** 后加进来的列表会盖住提示层，所以每次 addView 都把两层提示提到最前 */
    override fun addView(child: View?, index: Int, params: android.view.ViewGroup.LayoutParams?) {
        super.addView(child, index, params)
        if (::vaultBox.isInitialized) vaultBox.bringToFront()
        if (::indicator.isInitialized) indicator.bringToFront()
    }

    /** 让容器外的视图也跟着一起位移（空状态等） */
    fun follow(vararg views: View) {
        followViews.addAll(views.filterNotNull())
    }

    private fun canChildScrollUp(): Boolean {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c === indicator || c === vaultBox || c === panel) continue
            if (c.canScrollVertically(-1)) return true
        }
        return false
    }

    private fun maxPull(): Float = height.coerceAtLeast(dpi(320f)).toFloat()

    /**
     * 越过第一档之后只留很轻的阻尼。
     *
     * 之前这里用的是「越拉越沉」的曲线，渐近线正好卡在 [maxPull] 上，
     * 结果半屏这个位置在物理上永远到不了——这就是「怎么拉都进不去私密」的原因。
     */
    private fun damp(raw: Float): Float {
        if (raw <= refreshAt) return raw
        return refreshAt + (raw - refreshAt) * 0.9f
    }

    /**
     * 第二档阈值：固定约 4.8cm 的手指行程（换算成 300dp），不再跟着屏幕高度走。
     *
     * 以前是「半屏」，而刷新阈值只有 72dp（约 1.1cm），两者离得太近——手指刚过刷新线，
     * 私密面板就开始淡入，看起来像「一拉就弹私密」。现在中间留出 3cm 多的空档：
     * 1.5cm 到 4.5cm 之间只会显示「松开刷新」，接近 5cm 才轮到私密那一档。
     */
    private fun commitAt(): Float {
        // 很小的屏（分屏 / 横屏）上不能超过容器高度，否则物理上拉不到
        return dpf(300f).coerceAtMost(maxPull() * 0.92f)
    }

    /** 私密面板从 commitAt 的 82% 处才开始出现，最后 18% 内完成淡入 */
    private fun vaultStart(): Float = commitAt() * 0.82f

    private fun applyPull(p: Float) {
        pull = p.coerceIn(0f, maxPull())

        // 内容整块跟着手指走，缺口露出来的就是下面的私密面板
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c === indicator || c === vaultBox || c === panel) continue
            c.translationY = pull
        }
        followViews.forEach { it.translationY = pull }

        panel.visibility = if (pull > 1f) View.VISIBLE else View.GONE
        panel.translationY = 0f

        // 两层提示都放在缺口的正中：先小图标，后大锁，交叉淡入淡出，绝不压在内容上
        val center = pull / 2f
        val ih = indicator.height.coerceAtLeast(1).toFloat()
        indicator.translationY = center - ih / 2f
        indicator.visibility = if (pull > 1f) View.VISIBLE else View.INVISIBLE

        val armed = pull >= refreshAt
        // 只有快接近第二档时私密面板才露面：中间的 1.5cm→4.5cm 这段是纯空档
        val vaultFrom = vaultStart()
        val vaultProgress = if (!secretEnabled || pull <= vaultFrom) 0f
        else ((pull - vaultFrom) / (commitAt() - vaultFrom)).coerceIn(0f, 1f)

        // 第二档开始出现时，小图标让位（否则两套东西会叠在一起）
        indicator.alpha = if (secretEnabled) (1f - vaultProgress * 1.6f).coerceIn(0f, 1f) else 1f

        // 刷新中交给 spinOnce() 的匀速旋转，这里不要再去改角度，
        // 否则每一帧都会被拽回固定值，看起来就是不转
        if (!refreshing) {
            stopSpin()
            icon.rotation = (pull / refreshAt).coerceIn(0f, 1f) * 220f
        }
        icon.setColorFilter(if (armed) Palette.ACCENT else Palette.TEXT_DIM)
        val circle = indicator.getChildAt(0)
        circle.scaleX = (0.82f + (pull / refreshAt).coerceIn(0f, 1f) * 0.18f)
        circle.scaleY = circle.scaleX

        label.text = when {
            refreshing -> "正在刷新…"
            armed -> "松开刷新"
            else -> "下拉刷新"
        }
        label.setTextColor(if (armed) Palette.ACCENT else Palette.TEXT_DIM)

        val vh = vaultBox.height.coerceAtLeast(1).toFloat()
        vaultBox.translationY = center - vh / 2f
        vaultBox.alpha = vaultProgress
        val s = 0.84f + 0.16f * vaultProgress
        vaultBox.scaleX = s
        vaultBox.scaleY = s
        vaultBox.visibility = if (vaultProgress > 0.002f) View.VISIBLE else View.INVISIBLE
        vaultSub.text = when {
            committing -> "正在进入…"
            pull >= commitAt() -> "即将进入…"
            else -> "继续下拉"
        }
    }

    private fun animateTo(
        target: Float,
        duration: Long = 200,
        interpolator: TimeInterpolator = DecelerateInterpolator(1.6f),
        done: (() -> Unit)? = null
    ) {
        settling = true
        animator.cancel()
        val from = pull
        animator.removeAllUpdateListeners()
        animator.removeAllListeners()
        animator.setFloatValues(0f, 1f)
        animator.duration = duration
        animator.interpolator = interpolator
        animator.addUpdateListener {
            val t = it.animatedFraction
            applyPull(from + (target - from) * t)
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                settling = false
                if (target <= 1f) indicator.visibility = View.INVISIBLE
                done?.invoke()
            }
        })
        animator.start()
    }

    fun finishRefresh() {
        refreshing = false
        stopSpin()
        icon.rotation = 0f
        animateTo(0f)
    }

    /*
     * 刷新时的转圈。
     *
     * 以前这里只是按手指行程把图标转一个角度（最多 220°），松手进入刷新后角度
     * 又被固定回 0——看上去就像「左右晃一下」，完全没有在转的感觉。
     * 现在改成真正的顺时针匀速旋转：每圈 720ms，首尾相接，结束即复位。
     */
    private var spinning = false

    private fun startSpin() {
        if (spinning) return
        spinning = true
        icon.rotation = 0f
        spinOnce()
    }

    private fun spinOnce() {
        icon.animate().cancel()
        icon.animate().rotation(360f)
            .setDuration(720)
            .setInterpolator(LinearInterpolator())
            .withEndAction {
                if (spinning && refreshing) {
                    icon.rotation = 0f
                    spinOnce()
                } else {
                    spinning = false
                    icon.rotation = 0f
                }
            }
            .start()
    }

    private fun stopSpin() {
        if (!spinning) return
        spinning = false
        icon.animate().cancel()
        icon.rotation = 0f
    }

    /** 从私密文件夹回来时确保回到原位（万一中途被打断，别把列表留在半空） */
    fun resetQuietly() {
        animator.cancel()
        settling = false
        refreshing = false
        committing = false
        dragging = false
        stopSpin()
        applyPull(0f)
    }

    /**
     * 越过分屏线：不再等松手，直接把内容推走，露出私密面板，滑完就进密码页。
     */
    private fun commit() {
        if (committing) return
        committing = true
        dragging = false
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        vaultSub.text = "正在进入…"
        animateTo(
            maxPull(),
            duration = 300,
            interpolator = DecelerateInterpolator(1.1f)
        ) {
            onSecret?.invoke()
            // 密码页已经盖上来，这里悄悄复位，回来时列表就在原位
            postDelayed({
                if (committing) {
                    committing = false
                    applyPull(0f)
                }
            }, 520)
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (refreshing || committing) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (animator.isRunning) {
                    animator.cancel()
                    settling = false
                    applyPull(0f)
                }
                startY = ev.y
                dragging = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (settling) return dragging
                if (!dragging && ev.y - startY > touchSlop && !canChildScrollUp()) {
                    dragging = true
                    startY = ev.y
                    pull = 0f
                }
            }
        }
        return dragging
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (committing) return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    val dy = ev.y - startY
                    if (dy > 0f) {
                        val p = damp(dy)
                        applyPull(p)
                        // 越过半屏就地生效，不需要抬手
                        if (secretEnabled && p >= commitAt()) commit()
                    } else {
                        applyPull(0f)
                    }
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    if (pull >= refreshAt) {
                        refreshing = true
                        label.text = "正在刷新…"
                        startSpin()
                        animateTo(refreshAt + dpf(6f))
                        onRefresh?.invoke()
                        // 兜底：回调里要是忘了 finish，2.5 秒后自己收起来
                        postDelayed({ if (refreshing) finishRefresh() }, 2500)
                    } else {
                        animateTo(0f)
                    }
                    return true
                }
            }
        }
        return dragging
    }
}
