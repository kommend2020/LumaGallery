package com.luma.gallery

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.InputFilter
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.FileProvider
import com.luma.gallery.data.MediaRepository
import com.luma.gallery.data.Postcard
import com.luma.gallery.data.PostcardStore
import com.luma.gallery.model.MediaItem
import com.luma.gallery.ui.NoteFace
import com.luma.gallery.ui.NoteFont
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.PcLayout
import com.luma.gallery.ui.PcStyle
import com.luma.gallery.ui.PostcardArt
import com.luma.gallery.ui.Sheets
import com.luma.gallery.ui.ThumbLoader
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.pillButton
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * 明信片：把一张照片做成一张「真的」明信片。
 *
 * 版式按真实明信片重做：
 * · 正面 = 照片压在纸卡上，四周留出宽边，内侧两道印刷细线；
 * · 背面 = 顶部 POST CARD 衬线字 + 邮票框 + 邮戳 + 横线信纸，备注就写在横线上。
 *
 * 3D 交互也换了：卡片是一个「悬浮的实物」，手指拖到哪就移到哪（可倾斜），
 * 松手吸附到正面位 / 背面位；横滑或轻点翻面，双指能小幅缩放。
 */
class PostcardActivity : Activity() {

    companion object {
        private const val EXTRA_ID = "pc_id"
        private const val EXTRA_BACK = "pc_back"

        fun intent(ctx: Context, id: Long, back: Boolean = false): Intent =
            Intent(ctx, PostcardActivity::class.java)
                .putExtra(EXTRA_ID, id)
                .putExtra(EXTRA_BACK, back)

        /**
         * 这张图能不能做成明信片。
         *
         * 明信片的照片区是一个固定的矩形，比例太极端（超宽全景、长截图）放进去
         * 只会变成一条窄缝，或者被裁掉大半；太小的图放大后全是噪点。
         * 这类情况返回原因，让长按的地方直接提示，别让用户进去看到一张废卡。
         */
        fun rejectReason(item: MediaItem): String? {
            if (item.isVideo) return "视频做不了明信片"
            val w = item.width
            val h = item.height
            if (w <= 0 || h <= 0) return "读不到这张图的尺寸，换一张试试"
            val ratio = w.toFloat() / h
            if (ratio > 3.2f) return "这张图太宽，做成明信片会看不清"
            if (ratio < 1f / 3.2f) return "这张图太长，做成明信片会看不清"
            if (minOf(w, h) < 240) return "这张图太小，做成明信片会糊"
            return null
        }
    }

    private val styles = PcStyle.ALL
    private val art by lazy { PostcardArt(this) }

    private val repo by lazy { MediaRepository.get(this) }
    private lateinit var item: MediaItem
    private lateinit var card: Postcard

    private lateinit var root: FrameLayout
    private lateinit var container: FrameLayout
    private lateinit var front: FrontView
    private lateinit var back: BackView
    private lateinit var photoFrame: FrameLayout
    private lateinit var photo: ImageView
    private lateinit var tapeLayer: TapeView
    private lateinit var styleLabel: TextView

    /** 照片在卡片里的实际矩形（未旋转），胶带和压痕都按它定位 */
    private val photoRect = RectF()

    /** 当前卡片的宽高比，样式切换时卡片会跟着变形状 */
    private var cardAspect = 0f

    /** 卡片当前姿态：位移 / 绕 Y 轴翻转角 / 绕 X 轴俯仰 / 缩放 */
    private var rotY = 0f
    private var rotX = 0f
    private var tx = 0f
    private var ty = 0f
    private var sc = 1f

    private var showBack = false
    private var poseAnim: ValueAnimator? = null
    private var animating = false
    private var cardW = 0
    private var cardH = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getLongExtra(EXTRA_ID, 0L)
        val found = repo.item(id)
        if (found == null) {
            finish()
            return
        }
        val why = rejectReason(found)
        if (why != null) {
            toast(why)
            finish()
            return
        }
        item = found
        card = PostcardStore.get(this, id) ?: Postcard(style = 0)
        buildUi()
        loadPhoto()
        if (intent.getBooleanExtra(EXTRA_BACK, false)) {
            showBack = true
            rotY = 180f
            ty = restY(true)
        }
        applyPose()
    }

    // ---------------------------------------------------------------- 界面

    private fun buildUi() {
        val dm = resources.displayMetrics
        root = FrameLayout(this)
        root.setBackgroundColor(0xF207070A.toInt())
        root.fitsSystemWindows = true
        // 卡片要能滑到屏幕边上而不被父容器裁掉
        root.clipChildren = false
        root.clipToPadding = false
        setContentView(root)

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(dpf(20f), dpf(14f), dpf(14f), 0)
        head.addView(textView("明信片", 15f, 0xAAFFFFFF.toInt(), true), LinearLayout.LayoutParams(0, -2, 1f))
        val closeTop = iconView(R.drawable.ic_close, 18f, 0xAAFFFFFF.toInt())
        closeTop.background = rippleBg(Color.TRANSPARENT, dpf(20f), 0x33FFFFFF)
        closeTop.setPadding(dpf(11f), dpf(11f), dpf(11f), dpf(11f))
        closeTop.setOnClickListener { dismiss() }
        head.addView(closeTop, LinearLayout.LayoutParams(dpf(40f), dpf(40f)))
        root.addView(head, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        container = FrameLayout(this)
        // 透视：太小会变形，太大又没有立体感
        container.cameraDistance = 6400f * dm.density
        // 卡片是悬在空中的，底下要有一层投影
        container.background = roundedDrawable(Color.TRANSPARENT, dpf(12f))
        container.elevation = dpf(22f).toFloat()
        root.addView(container, FrameLayout.LayoutParams(dpf(300f), dpf(420f), Gravity.CENTER))

        front = FrontView(this)
        back = BackView(this)
        // 背面长期绕 Y 轴转 180°，靠外层容器转到 180° 时正好面向用户
        back.rotationY = 180f
        back.cameraDistance = 40000f * dm.density
        container.addView(front, FrameLayout.LayoutParams(-1, -1))
        container.addView(back, FrameLayout.LayoutParams(-1, -1))
        container.setWillNotDraw(true)

        /*
         * 正面内容：照片 + 下面一行说明字。
         *
         * 这几块以前漏了创建（`photoFrame` / `photo` / `caption` 只有 lateinit 声明），
         * 于是 `applyStyle()` 一碰 photoFrame 就抛 UninitializedPropertyAccessException——
         * 表现就是长按图片后明信片页闪一下就退回。位置和边距由 applyStyle 里统一设置。
         */
        photoFrame = FrameLayout(this)
        photo = ImageView(this)
        photo.scaleType = ImageView.ScaleType.FIT_CENTER
        photoFrame.addView(photo, FrameLayout.LayoutParams(-1, -1))
        front.addView(photoFrame, FrameLayout.LayoutParams(-1, -1))

        /*
         * 牛皮纸的胶带要压在照片上，而照片是一个子 View，
         * 画在正面 Canvas 上的东西都会被它盖掉，所以胶带单独占一层，盖在最上面。
         */
        tapeLayer = TapeView(this)
        // 照片自己带 2dp 的 elevation，会按 Z 序画在胶带上面；
        // 胶带必须比它更高，才压得住照片的角。没有背景就不会投出多余的影子。
        tapeLayer.elevation = dpf(3f).toFloat()
        front.addView(tapeLayer, FrameLayout.LayoutParams(-1, -1))

        installGestures()

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER
        bar.setPadding(dpf(8f), 0, dpf(8f), dpf(26f))
        fun roundButton(res: Int, label: String, tint: Int = 0xFFEFEFF5.toInt(), click: () -> Unit) {
            val col = LinearLayout(this)
            col.orientation = LinearLayout.VERTICAL
            col.gravity = Gravity.CENTER_HORIZONTAL
            val wrap = FrameLayout(this)
            wrap.background = rippleBg(0x1AFFFFFF, dpf(99f), 0x33FFFFFF)
            wrap.addView(iconView(res, 19f, tint), FrameLayout.LayoutParams(dpf(19f), dpf(19f), Gravity.CENTER))
            wrap.setOnClickListener { click() }
            col.addView(wrap, LinearLayout.LayoutParams(dpf(50f), dpf(50f)))
            val lb = textView(label, 11f, 0x99FFFFFF.toInt(), false)
            lb.gravity = Gravity.CENTER
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.topMargin = dpf(6f)
            col.addView(lb, lp)
            bar.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        }
        roundButton(R.drawable.ic_palette, "样式") { pickStyle() }
        roundButton(R.drawable.ic_edit, "编辑") { editNote() }
        roundButton(R.drawable.ic_share, "分享") { shareCard() }
        roundButton(R.drawable.ic_delete, "移除备注") { removeNote() }
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        styleLabel = textView("", 10.5f, 0x66FFFFFF.toInt(), false)
        styleLabel.gravity = Gravity.CENTER
        val slp = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        slp.bottomMargin = dpf(112f)
        root.addView(styleLabel, slp)

        root.post {
            fitCard(styles[card.style.coerceIn(0, styles.size - 1)].aspect)
            applyStyle()
            enter()
        }
    }

    /** 从略小、略斜的姿态「立起来」落到正面 */
    private fun enter() {
        val startRot = rotY - 24f
        val startSc = 0.86f
        container.alpha = 0f
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 340
        a.interpolator = LinearInterpolator()
        val interp = DecelerateInterpolator(1.4f)
        val fromRot = startRot
        val fromTy = ty + dpf(10f)
        a.addUpdateListener {
            val t = it.animatedValue as Float
            val e = interp.getInterpolation(t)
            container.alpha = e
            rotY = fromRot + (0f - startRot) * e
            ty = fromTy + (restY(false) - fromTy) * e
            sc = startSc + (1f - startSc) * e
            applyPose()
        }
        poseAnim = a
        a.start()
    }

    /**
     * 按样式把卡片塞进屏幕。
     *
     * 拍立得的相纸是 88×107，比明信片更「方」，硬套明信片的比例照片就会被拉扁。
     * 所以卡片尺寸跟着样式走，换样式时整张卡会变形状，像真的换了一张纸。
     */
    private fun fitCard(aspect: Float) {
        val dm = resources.displayMetrics
        val usableW = dm.widthPixels - dpf(34f)
        val usableH = dm.heightPixels - dpf(214f)
        var w = usableW
        var h = (w / aspect).toInt()
        if (h > usableH) {
            h = usableH
            w = (h * aspect).toInt()
        }
        if (w == cardW && h == cardH) {
            cardAspect = aspect
            return
        }
        cardW = w
        cardH = h
        cardAspect = aspect
        container.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        container.requestLayout()
        // 卡片变大了就可能顶出屏幕，先收回边界里
        tx = tx.coerceIn(-maxTx(), maxTx())
        ty = ty.coerceIn(-maxTy(), maxTy())
    }

    /** 正面 / 背面各自的「吸附位」——背面略微靠上，翻过来像被重新放了一下 */
    private fun restY(back: Boolean): Float = if (back) -dpf(7f).toFloat() else dpf(5f).toFloat()

    private fun applyPose() {
        container.translationX = tx
        container.translationY = ty
        container.rotationY = rotY
        container.rotationX = rotX
        container.scaleX = sc
        container.scaleY = sc
        val n = ((rotY % 360f) + 360f) % 360f
        val facingBack = n > 90f && n < 270f
        front.visibility = if (facingBack) View.INVISIBLE else View.VISIBLE
        back.visibility = if (facingBack) View.VISIBLE else View.INVISIBLE
    }

    private fun maxTx(): Float = ((root.width - cardW) / 2f - dpf(1f)).coerceAtLeast(0f)

    private fun maxTy(): Float = ((root.height - cardH) / 2f - dpf(1f)).coerceAtLeast(0f)

    // ---------------------------------------------------------------- 手势

    private fun installGestures() {
        container.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var baseTx = 0f
            private var baseTy = 0f
            private var baseRotY = 0f
            private var baseRotX = 0f
            private var baseSc = 1f
            private var moved = false
            private var downAt = 0L
            private var pinching = false
            private var pinchBase = 0f

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        poseAnim?.cancel()
                        animating = false
                        downX = e.rawX
                        downY = e.rawY
                        baseTx = tx
                        baseTy = ty
                        baseRotY = rotY
                        baseRotX = rotX
                        baseSc = sc
                        moved = false
                        pinching = false
                        downAt = SystemClock.uptimeMillis()
                    }

                    MotionEvent.ACTION_POINTER_DOWN -> {
                        if (e.pointerCount >= 2) {
                            pinching = true
                            moved = true
                            pinchBase = span(e)
                            baseSc = sc
                        }
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (pinching && e.pointerCount >= 2) {
                            val base = pinchBase
                            if (base > 4f) {
                                sc = (baseSc * span(e) / base).coerceIn(0.88f, 1.12f)
                                applyPose()
                            }
                        } else {
                            val dx = e.rawX - downX
                            val dy = e.rawY - downY
                            if (abs(dx) > dpf(6f) || abs(dy) > dpf(6f)) moved = true
                            val dens = resources.displayMetrics.density
                            // 位置要留在屏幕里，不然卡片会被甩丢
                            tx = (baseTx + dx).coerceIn(-maxTx(), maxTx())
                            ty = (baseTy + dy).coerceIn(-maxTy(), maxTy())
                            // 角度不再封顶：横向能一直转，纵向给到 ±78°
                            rotY = baseRotY + dx / dens * 0.62f
                            rotX = (baseRotX - dy / dens * 0.48f).coerceIn(-78f, 78f)
                            sc = 1f + (hypot(dx, dy) / dpf(520f)).coerceAtMost(1f) * 0.03f
                            applyPose()
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        val quick = SystemClock.uptimeMillis() - downAt < 340
                        if (!moved && quick) {
                            // 轻点：正对着某一面就翻面，歪着就把它扶正
                            if (nearFlat()) flip(!showBack, 0) else settle()
                        } else {
                            settle()
                        }
                    }

                    MotionEvent.ACTION_CANCEL -> settle()
                }
                return true
            }
        })
    }

    private fun span(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        return hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    }

    private fun norm(v: Float): Float = ((v % 360f) + 360f) % 360f

    /** 是不是正对着某一面（差角很小，也没怎么俯仰） */
    private fun nearFlat(): Boolean {
        val n = norm(rotY)
        val d = minOf(n, 360f - n, abs(n - 180f))
        return d < 14f && abs(rotX) < 14f
    }

    private fun nearestBack(): Boolean {
        val n = norm(rotY)
        return n > 90f && n < 270f
    }

    /**
     * 松手归正。
     *
     * 卡片可以被拖到任意角度，但松手之后一定要落回某一面：转过半圈以内回正面，
     * 超过半圈就去背面，同时把俯仰、位移、缩放一起收回。转得越多动画越长，
     * 所以轻轻拨一下是「扶正」，甩半圈是「翻面」，手感是连续的。
     */
    private fun settle() {
        val toBack = nearestBack()
        val target = targetAngle(toBack, 0)
        val d = abs(target - rotY)
        showBack = toBack
        val dur = (300f + d * 1.0f).toInt().coerceIn(300, 620).toLong()
        animatePose(target, 0f, 0f, restY(toBack), 1f, dur, DecelerateInterpolator(1.55f), 0f)
    }

    private fun flip(toBack: Boolean, dir: Int) {
        if (toBack == showBack && dir == 0) return
        val target = targetAngle(toBack, dir)
        animatePose(
            target, 0f, 0f, restY(toBack), 1f,
            duration = 540,
            interp = DecelerateInterpolator(1.15f),
            // 翻到一半时轻轻抬起，像卡片被托起来转了个身
            lift = dpf(11f).toFloat()
        )
        showBack = toBack
        if (toBack) back.invalidate()
    }

    /** 朝目标面转过去，选最近的一圈（dir 用来指定往哪边转） */
    private fun targetAngle(back: Boolean, dir: Int): Float {
        val n = ((rotY % 360f) + 360f) % 360f
        val want = if (back) 180f else 0f
        var d = want - n
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        if (dir > 0 && d <= 0f) d += 360f
        if (dir < 0 && d >= 0f) d -= 360f
        return rotY + d
    }

    private fun animatePose(
        toRot: Float,
        toRotX: Float,
        toTx: Float,
        toTy: Float,
        toSc: Float,
        duration: Long,
        interp: TimeInterpolator,
        lift: Float
    ) {
        poseAnim?.cancel()
        animating = true
        val fromRot = rotY
        val fromRotX = rotX
        val fromTx = tx
        val fromTy = ty
        val fromSc = sc
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = duration
        a.interpolator = LinearInterpolator()
        a.addUpdateListener {
            val t = it.animatedValue as Float
            val e = interp.getInterpolation(t)
            val arc = sin(PI * t).toFloat()
            rotY = fromRot + (toRot - fromRot) * e
            rotX = fromRotX + (toRotX - fromRotX) * e
            tx = fromTx + (toTx - fromTx) * e
            ty = fromTy + (toTy - fromTy) * e - arc * lift
            sc = fromSc + (toSc - fromSc) * e + (if (lift > 0f) arc * 0.045f else 0f)
            applyPose()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                animating = false
                applyPose()
            }
        })
        poseAnim = a
        a.start()
    }

    // ---------------------------------------------------------------- 两面

    /** 正面：纸上的东西全在 Canvas 里画，照片是单独的子 View */
    private inner class FrontView(ctx: Context) : FrameLayout(ctx) {
        private val clip = Path()
        private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            val s = styles[card.style.coerceIn(0, styles.size - 1)]
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            drawPaper(canvas, s, w, h, true, clip, edgePaint)
            // side：0 只写正面、1 只写背面、2 两面都写
            val note = if (card.side == 1) "" else card.text
            art.drawFront(canvas, s, w, h, note, noteSizePx(), noteFaceOf(card.font), photoRect)
        }
    }

    /** 背面：横线、邮票、邮戳、备注，全画在纸上 */
    private inner class BackView(ctx: Context) : View(ctx) {
        private val clip = Path()
        private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val s = styles[card.style.coerceIn(0, styles.size - 1)]
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            drawPaper(canvas, s, w, h, false, clip, edgePaint)
            val note = if (card.side == 0) "" else card.text
            art.drawBack(canvas, s, w, h, note, noteSizePx(), noteFaceOf(card.font))
        }
    }

    /** 牛皮纸上那四条胶带，盖在照片上面 */
    private inner class TapeView(ctx: Context) : View(ctx) {
        override fun onDraw(canvas: Canvas) {
            val s = styles[card.style.coerceIn(0, styles.size - 1)]
            if (width <= 0 || height <= 0) return
            art.drawTapes(canvas, s, width.toFloat(), height.toFloat(), photoRect)
        }
    }

    /**
     * 画一张有厚度的卡纸。
     *
     * 之前只是把纸面内缩 1.5dp、垫一层略深的底色，等于给纸描了个边——看着还是平的。
     * 真正让一张纸「厚」起来的是三件事：
     *
     * 1. **切边断面**：纸的侧面不是纸的颜色，是纸浆断面，上沿受光偏亮、下沿背光偏暗。
     * 2. **下沿比上沿宽**：视线略微从上往下看，底下的断面露出来最多，所以底边要宽一截。
     * 3. **纸面在断面上压出的影子**：纸面是浮在断面之上的，交界处必然有一道暗影。
     *
     * 三条叠起来，卡片才像一块能拿起来的卡纸，而不是一张贴图。
     */
    private fun drawPaper(
        canvas: Canvas, s: PcStyle, w: Float, h: Float,
        frontSide: Boolean, clip: Path, edgePaint: Paint
    ) {
        val rad = dpf(s.corner).toFloat()
        // 断面宽度：上窄下宽，左右居中——这就是「俯视一张纸」的透视
        val bandL = dpf(2.2f).toFloat()
        val bandT = dpf(1.1f).toFloat()
        val bandR = dpf(2.2f).toFloat()
        val bandB = dpf(5.4f).toFloat()
        val fl = bandL
        val ft = bandT
        val fr = w - bandR
        val fb = h - bandB
        if (fr - fl < dpf(8f) || fb - ft < dpf(8f)) return

        val face = faceColor(s, frontSide)
        val faceRad = max(rad - dpf(1f).toFloat(), 0f)

        // 1) 断面：上沿受光偏亮 → 中间是纸浆本色 → 下沿背光偏暗
        edgePaint.style = Paint.Style.FILL
        val darkPaper = s.layout == PcLayout.NIGHT
        edgePaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            if (darkPaper) {
                // 深色卡纸的断面比印面亮：纸浆是灰白的，切开来能看见
                intArrayOf(0xFF4A4A57.toInt(), 0xFF34343F.toInt(), 0xFF1B1B22.toInt())
            } else {
                intArrayOf(edgeTone(face, 1.16f), edgeTone(face, 0.88f), edgeTone(face, 0.56f))
            },
            floatArrayOf(0f, .50f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(0f, 0f, w, h, rad, rad, edgePaint)
        edgePaint.shader = null

        // 2) 纸面
        canvas.save()
        clip.reset()
        clip.addRoundRect(fl, ft, fr, fb, faceRad, faceRad, Path.Direction.CW)
        canvas.clipPath(clip)
        canvas.drawColor(face)

        // 3) 纸面压在断面上留下的影子：贴着下沿往里收一道
        edgePaint.shader = LinearGradient(
            0f, fb - dpf(8f), 0f, fb,
            intArrayOf(0x00000000, 0x26000000), null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(fl, fb - dpf(8f), fr, fb, edgePaint)
        // 4) 上沿高光：纸面最上面一道极细的亮边
        edgePaint.shader = LinearGradient(
            0f, ft, 0f, ft + dpf(2.6f),
            intArrayOf(0x38FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(fl, ft, fr, ft + dpf(2.6f), edgePaint)
        edgePaint.shader = null
        canvas.restore()

        // 5) 面与断面的交界：一道细暗线，把两者分开
        edgePaint.style = Paint.Style.STROKE
        edgePaint.strokeWidth = 1f
        edgePaint.color = 0x38000000
        canvas.drawRoundRect(fl, ft, fr, fb, faceRad, faceRad, edgePaint)
    }

    // ---------------------------------------------------------------- 样式

    private fun applyStyle() {
        val s = styles[card.style.coerceIn(0, styles.size - 1)]
        // 拍立得的相纸比明信片更方，卡片尺寸得跟着换
        fitCard(s.aspect)
        val w = cardW.toFloat()
        val h = cardH.toFloat()
        val rad = dpf(s.corner)

        // 背景画的是「纸的切边」，比纸面深一点，四周露出 1.5dp 就是一张纸的厚度
        front.background = roundedDrawable(edgeTone(faceColor(s, true), 0.90f), rad)
        back.background = roundedDrawable(edgeTone(faceColor(s, false), 0.90f), rad)
        container.background = roundedDrawable(Color.TRANSPARENT, rad)

        if (w > 0f && h > 0f) {
            val box = art.photoBox(s, w, h)
            val bw = box.width()
            val bh = box.height()
            val matPad = when (s.layout) {
                PcLayout.KRAFT -> dpf(6f)
                PcLayout.CLASSIC -> dpf(4f)
                PcLayout.NIGHT -> 0
                PcLayout.INSTANT -> 0
            }

            if (s.cropPhoto) {
                /*
                 * 拍立得：照片是正方形，直接裁切铺满。
                 *
                 * 真拍立得的照片区就是 79×79 的方框，照片是冲印时裁进去的，
                 * 不会留白边。所以这里不能用「内接」，得用 CENTER_CROP 填满。
                 */
                photoRect.set(box)
                photo.scaleType = ImageView.ScaleType.CENTER_CROP
            } else {
                /*
                 * 其余三种：照片按自己的比例在照片区里内接。
                 *
                 * 以前不管什么比例都塞进同一个矩形，横图上下留一大片、竖图左右留一大片。
                 * 现在相纸跟着照片的比例走：照片尽量大，多出来的那块就当成相纸的白边，
                 * 看起来像真的把一张照片贴在了卡纸上。
                 */
                photo.scaleType = ImageView.ScaleType.FIT_CENTER
                val imgR = if (item.width > 0 && item.height > 0) {
                    item.width.toFloat() / item.height
                } else {
                    bw / bh
                }
                val boxR = bw / bh
                val pw: Float
                val ph: Float
                if (imgR > boxR) {
                    pw = bw
                    ph = bw / imgR
                } else {
                    ph = bh
                    pw = bh * imgR
                }
                val left = box.left + (bw - pw) / 2f
                val top = box.top + (bh - ph) / 2f
                photoRect.set(left, top, left + pw, top + ph)
            }

            (photoFrame.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.setMargins(
                    photoRect.left.toInt(), photoRect.top.toInt(),
                    (w - photoRect.right).toInt(), (h - photoRect.bottom).toInt()
                )
                photoFrame.layoutParams = it
            }

            photoFrame.setPadding(matPad, matPad, matPad, matPad)
            photoFrame.background = if (matPad > 0) {
                roundedDrawable(s.mat, dpf(2f), dpf(1f), alpha(s.ink, 0.14f))
            } else {
                // 透明也要有 outline，不然 elevation 投不出影子
                roundedDrawable(Color.TRANSPARENT, dpf(2f))
            }
            // 相纸本身也有一点厚度，压在纸上会投影
            photoFrame.elevation = dpf(2f).toFloat()
            // 牛皮纸上照片是贴上去的，有一点歪
            photoFrame.rotation = if (s.layout == PcLayout.KRAFT) -2f else 0f
        }

        front.invalidate()
        back.invalidate()
        tapeLayer.invalidate()
        styleLabel.text = "样式 · ${s.name}    拖动可旋转 · 轻点翻面"
    }

    private fun noteSizePx(): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, card.fontSize, resources.displayMetrics
    )

    /** 纸面颜色（拍立得正反面都是白系） */
    private fun faceColor(s: PcStyle, front: Boolean): Int =
        if (s.layout == PcLayout.INSTANT) {
            if (front) 0xFFFFFFFF.toInt() else 0xFFFAF9F6.toInt()
        } else {
            s.paper
        }

    /** 纸的断面色：f < 1 压暗，f > 1 提亮（切边不是纯纸色，是纸浆的断面） */
    private fun edgeTone(c: Int, f: Float): Int {
        val r = ((c shr 16 and 0xFF) * f).toInt().coerceIn(0, 255)
        val g = ((c shr 8 and 0xFF) * f).toInt().coerceIn(0, 255)
        val b = ((c and 0xFF) * f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun alpha(color: Int, f: Float): Int {
        val a = ((color ushr 24) * f).toInt().coerceIn(0, 255)
        return (a shl 24) or (color and 0xFFFFFF)
    }

    private fun noteFaceOf(kind: Int): NoteFace = NoteFont.of(this, kind)

    private fun loadPhoto() {
        ThumbLoader.requestFull(item, 1600) { bmp ->
            if (isFinishing || isDestroyed) return@requestFull
            if (bmp != null) photo.setImageBitmap(bmp) else photo.setImageResource(R.drawable.ic_image)
        }
    }

    private fun pickStyle() {
        val names = styles.map { it.name }
        Sheets.showOptions(this, "明信片样式", names, card.style) { index ->
            card.style = index
            PostcardStore.put(this, item.id, card)
            applyStyle()
            // 换了一张纸，尺寸变了，姿态跟着重算，但不强行翻回正面
            applyPose()
        }
    }

    private fun removeNote() {
        if (card.text.isBlank()) {
            toast("这张明信片还没有备注")
            return
        }
        card.text = ""
        PostcardStore.put(this, item.id, card)
        applyStyle()
        toast("已移除备注")
    }

    // ---------------------------------------------------------------- 编辑

    private fun editNote() {
        val dlg = Dialog(this, R.style.Theme_Luma_Dialog)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.background = roundedDrawable(Palette.SURFACE, dpf(22f))
        col.setPadding(dpf(20f), dpf(18f), dpf(20f), dpf(14f))

        // 标题行：右上角一个关闭就够了，底下不再摆「取消」
        val titleRow = LinearLayout(this)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = Gravity.CENTER_VERTICAL
        titleRow.addView(
            textView("写下这张照片的故事", 16.5f, Palette.TEXT, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        val close = iconView(R.drawable.ic_close, 17f, Palette.TEXT_DIM)
        close.background = rippleBg(Color.TRANSPARENT, dpf(18f), Palette.PRESS)
        close.setPadding(dpf(9f), dpf(9f), dpf(9f), dpf(9f))
        close.setOnClickListener { dlg.dismiss() }
        titleRow.addView(close, LinearLayout.LayoutParams(dpf(36f), dpf(36f)))
        col.addView(titleRow)

        val input = EditText(this)
        input.setText(card.text)
        input.hint = "想对这张照片说点什么…"
        input.setTextColor(Palette.TEXT)
        input.setHintTextColor(Palette.TEXT_FAINT)
        input.textSize = 14.5f
        input.gravity = Gravity.TOP or Gravity.START
        input.minLines = 3
        input.maxLines = 8
        input.filters = arrayOf(InputFilter.LengthFilter(600))
        input.setPadding(dpf(14f), dpf(12f), dpf(14f), dpf(12f))
        input.background = roundedDrawable(Palette.SURFACE_HI, dpf(14f), dpf(1f), Palette.STROKE)
        val ilp = LinearLayout.LayoutParams(-1, -2)
        ilp.topMargin = dpf(10f)
        col.addView(input, ilp)

        var size = card.fontSize
        val sizeRow = LinearLayout(this)
        sizeRow.orientation = LinearLayout.HORIZONTAL
        sizeRow.gravity = Gravity.CENTER_VERTICAL
        val slp = LinearLayout.LayoutParams(-1, -2)
        slp.topMargin = dpf(12f)
        col.addView(sizeRow, slp)
        sizeRow.addView(textView("字号", 12f, Palette.TEXT_DIM, false))
        val seek = SeekBar(this)
        seek.max = 18
        seek.progress = (size - 11f).toInt().coerceIn(0, 18)
        seek.progressTintList = android.content.res.ColorStateList.valueOf(Palette.ACCENT)
        seek.thumbTintList = android.content.res.ColorStateList.valueOf(Palette.ACCENT)
        seek.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Palette.STROKE)
        sizeRow.addView(seek, LinearLayout.LayoutParams(0, dpf(32f), 1f))
        val sizeVal = textView("${size.toInt()}", 12f, Palette.TEXT_DIM, true)
        sizeVal.setPadding(dpf(8f), 0, 0, 0)
        sizeRow.addView(sizeVal)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                size = 11f + progress
                sizeVal.text = "${size.toInt()}"
                input.textSize = size
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        var font = card.font
        val fontCol = LinearLayout(this)
        fontCol.orientation = LinearLayout.VERTICAL
        val flp = LinearLayout.LayoutParams(-1, -2)
        flp.topMargin = dpf(12f)
        col.addView(fontCol, flp)
        fontCol.addView(textView("字体", 12f, Palette.TEXT_DIM, false))

        // 六个选项横着放不下，做成可以左右滑的一排；每个名字就用它自己的字体写，先看再选
        val fontScroll = HorizontalScrollView(this)
        fontScroll.isHorizontalScrollBarEnabled = false
        fontScroll.clipToPadding = false
        val fslp = LinearLayout.LayoutParams(-1, -2)
        fslp.topMargin = dpf(6f)
        fontCol.addView(fontScroll, fslp)

        val fontRow = LinearLayout(this)
        fontRow.orientation = LinearLayout.HORIZONTAL
        fontScroll.addView(fontRow, ViewGroup.LayoutParams(-2, -2))

        val chips = ArrayList<TextView>()
        fun paintChips() {
            chips.forEachIndexed { i, tv ->
                val on = i == font
                val f = NoteFont.of(this@PostcardActivity, i)
                tv.typeface = f.typeface
                tv.letterSpacing = f.spacing
                tv.setTextColor(if (on) Color.WHITE else Palette.TEXT)
                tv.background = if (on) {
                    roundedDrawable(Palette.ACCENT, dpf(99f))
                } else {
                    roundedDrawable(Palette.SURFACE_HI, dpf(99f), dpf(1f), Palette.STROKE)
                }
            }
            val f = NoteFont.of(this@PostcardActivity, font)
            input.typeface = f.typeface
            input.letterSpacing = f.spacing
        }
        NoteFont.labels.forEachIndexed { i, label ->
            val chip = textView(label, 13f, Palette.TEXT, false)
            chip.gravity = Gravity.CENTER
            chip.setPadding(dpf(15f), dpf(8f), dpf(15f), dpf(8f))
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.rightMargin = dpf(8f)
            chip.setOnClickListener {
                font = i
                paintChips()
            }
            fontRow.addView(chip, lp)
            chips.add(chip)
        }
        paintChips()

        // 写在哪一面
        var side = card.side
        val sideRow = LinearLayout(this)
        sideRow.orientation = LinearLayout.HORIZONTAL
        sideRow.gravity = Gravity.CENTER_VERTICAL
        val sdlp = LinearLayout.LayoutParams(-1, -2)
        sdlp.topMargin = dpf(12f)
        col.addView(sideRow, sdlp)
        sideRow.addView(textView("显示", 12f, Palette.TEXT_DIM, false))
        val sideNames = listOf("正面", "背面", "两面")
        val sideChips = ArrayList<TextView>()
        fun paintSide() {
            sideChips.forEachIndexed { i, tv ->
                val on = i == side
                tv.setTextColor(if (on) Color.WHITE else Palette.TEXT_DIM)
                tv.background = if (on) {
                    roundedDrawable(Palette.ACCENT, dpf(99f))
                } else {
                    roundedDrawable(Palette.SURFACE_HI, dpf(99f), dpf(1f), Palette.STROKE)
                }
            }
        }
        sideNames.forEachIndexed { i, name ->
            val chip = textView(name, 12.5f, Palette.TEXT_DIM, false)
            chip.gravity = Gravity.CENTER
            chip.setPadding(dpf(14f), dpf(7f), dpf(14f), dpf(7f))
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.leftMargin = dpf(8f)
            chip.setOnClickListener {
                side = i
                paintSide()
            }
            sideRow.addView(chip, lp)
            sideChips.add(chip)
        }
        paintSide()

        input.setTextSize(size)

        val save = pillButton("保存", Palette.ACCENT, Color.WHITE, 14f, 26f, 12f)
        save.setOnClickListener {
            card.text = input.text.toString().trim()
            card.fontSize = size
            card.font = font
            card.side = side
            PostcardStore.put(this, item.id, card)
            applyStyle()
            dlg.dismiss()
        }
        val alp = LinearLayout.LayoutParams(-2, -2)
        alp.topMargin = dpf(14f)
        alp.gravity = Gravity.END
        col.addView(save, alp)

        dlg.setContentView(col)
        val win = dlg.window
        win?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        win?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        win?.setGravity(Gravity.CENTER)
        win?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        input.requestFocus()
    }

    // ---------------------------------------------------------------- 分享

    private fun shareCard() {
        val view: View = if (showBack) back else front
        if (view.width <= 0 || view.height <= 0) return
        val bmp = runCatching {
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return
        runCatching { view.draw(Canvas(bmp)) }
        val f = File(cacheDir, "postcard_${System.currentTimeMillis()}.png")
        val ok = runCatching {
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.isSuccess
        if (!ok) {
            toast("导出失败，请重试")
            return
        }
        val uri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        }.getOrNull()
        if (uri == null) {
            toast("分享失败：无法获取文件地址")
            return
        }
        val send = Intent(Intent.ACTION_SEND)
            .setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(send, "分享明信片")) }
            .onFailure { toast("没有可用的分享应用") }
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun dismiss() {
        if (isFinishing) return
        poseAnim?.cancel()
        container.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).rotationY(rotY + 14f)
            .setDuration(180)
            .setInterpolator(DecelerateInterpolator(1.2f))
            .withEndAction { finish() }
            .start()
        overridePendingTransition(0, 0)
    }

    override fun onBackPressed() {
        dismiss()
    }
}
