package com.luma.gallery

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.hardware.fingerprint.FingerprintManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.luma.gallery.data.VaultUnlock
import com.luma.gallery.ui.Palette
import com.luma.gallery.ui.dpf
import com.luma.gallery.ui.iconView
import com.luma.gallery.ui.rippleBg
import com.luma.gallery.ui.roundedDrawable
import com.luma.gallery.ui.textView

/**
 * 私密文件夹的密码界面。
 *
 * 四种模式：
 * - setup：第一次使用，先设真实密码，再设诱饵密码（两个都必须设，且不能相同）
 * - unlock：解锁，输真实密码进真身，输诱饵密码进「干净的假相册」
 * - change：先验证真实密码，再改真实密码
 * - decoy：先验证真实密码，再改诱饵密码
 *
 * 密码只在本机做 12000 次 SHA-256 存哈希，不联网、不上传。
 */
class VaultAuthActivity : GalleryActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_RESULT = "result"

        const val MODE_SETUP = "setup"
        const val MODE_UNLOCK = "unlock"
        const val MODE_CHANGE = "change"
        const val MODE_DECOY = "decoy"

        const val RESULT_REAL = "real"
        const val RESULT_DECOY = "decoy"

        private const val MIN_LEN = 4
        private const val MAX_LEN = 8
    }

    /** -1 = 先验证真实密码；0/1 = 设真实密码 + 确认；2/3 = 设诱饵密码 + 确认 */
    private var stage = 0

    private lateinit var titleText: TextView
    private lateinit var hintText: TextView
    private lateinit var dotsRow: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var okBtn: TextView
    private lateinit var bioBtn: TextView

    private val entry = StringBuilder()
    private var pendingPin = ""
    private var pendingDecoy = ""
    private var signal: CancellationSignal? = null
    private var bioTried = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_UNLOCK
        stage = when (mode) {
            MODE_SETUP -> 0
            MODE_UNLOCK -> -1
            else -> -1
        }
        buildUi()
        refresh()
        if (mode == MODE_UNLOCK) {
            bioBtn.post { startBiometric() }
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Palette.BG)
        setContentView(root)

        val top = FrameLayout(this)
        root.addView(top, LinearLayout.LayoutParams(-1, -2))
        val close = iconView(R.drawable.ic_close, 20f, Palette.TEXT_DIM)
        close.background = rippleBg(Color.TRANSPARENT, dpf(20f), Palette.PRESS)
        close.setPadding(dpf(10f), dpf(10f), dpf(10f), dpf(10f))
        val clp = FrameLayout.LayoutParams(dpf(40f), dpf(40f), Gravity.START or Gravity.CENTER_VERTICAL)
        clp.setMargins(dpf(12f), 0, 0, 0)
        top.addView(close, clp)
        close.setOnClickListener { finish() }

        val body = LinearLayout(this)
        body.orientation = LinearLayout.VERTICAL
        body.gravity = Gravity.CENTER_HORIZONTAL
        body.setPadding(dpf(28f), 0, dpf(28f), dpf(16f))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        val badge = FrameLayout(this)
        badge.background = roundedDrawable(Palette.ACCENT_SOFT, dpf(99f))
        val lock = iconView(R.drawable.ic_lock, 28f, 0xFFB9A9FF.toInt())
        badge.addView(lock, FrameLayout.LayoutParams(dpf(28f), dpf(28f), Gravity.CENTER))
        val blp = LinearLayout.LayoutParams(dpf(64f), dpf(64f))
        blp.topMargin = dpf(28f)
        blp.gravity = Gravity.CENTER_HORIZONTAL
        body.addView(badge, blp)

        titleText = textView("", 20f, Palette.TEXT, true)
        titleText.gravity = Gravity.CENTER
        val tlp = LinearLayout.LayoutParams(-1, -2)
        tlp.topMargin = dpf(18f)
        body.addView(titleText, tlp)

        hintText = textView("", 12.5f, Palette.TEXT_FAINT)
        hintText.gravity = Gravity.CENTER
        val hlp = LinearLayout.LayoutParams(-1, -2)
        hlp.topMargin = dpf(8f)
        body.addView(hintText, hlp)

        dotsRow = LinearLayout(this)
        dotsRow.orientation = LinearLayout.HORIZONTAL
        dotsRow.gravity = Gravity.CENTER
        val dlp = LinearLayout.LayoutParams(-1, -2)
        dlp.topMargin = dpf(26f)
        body.addView(dotsRow, dlp)

        errorText = textView("", 12.5f, Palette.DANGER, true)
        errorText.gravity = Gravity.CENTER
        val elp = LinearLayout.LayoutParams(-1, -2)
        elp.topMargin = dpf(12f)
        body.addView(errorText, elp)

        // 数字键盘
        val pad = LinearLayout(this)
        pad.orientation = LinearLayout.VERTICAL
        pad.setPadding(dpf(28f), dpf(4f), dpf(28f), 0)
        root.addView(pad, LinearLayout.LayoutParams(-1, -2))

        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("bio", "0", "del")
        )
        for (keys in rows) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            for (key in keys) {
                row.addView(keyView(key), LinearLayout.LayoutParams(0, dpf(64f), 1f))
            }
            pad.addView(row, LinearLayout.LayoutParams(-1, -2))
        }

        okBtn = pillButtonLocal("确定")
        val okLp = LinearLayout.LayoutParams(-1, dpf(50f))
        okLp.setMargins(dpf(28f), dpf(10f), dpf(28f), dpf(10f))
        root.addView(okBtn, okLp)
        okBtn.setOnClickListener { submit() }

        bioBtn = textView("使用指纹解锁", 13f, Palette.ACCENT, true)
        bioBtn.gravity = Gravity.CENTER
        bioBtn.setPadding(0, dpf(10f), 0, dpf(14f))
        root.addView(bioBtn, LinearLayout.LayoutParams(-1, -2))
        bioBtn.setOnClickListener { startBiometric() }
        bioBtn.visibility = if (biometricReady() && repo.vault.biometric) View.VISIBLE else View.GONE

        installInsets(root) { topInset, bottomInset ->
            root.setPadding(0, topInset, 0, bottomInset)
        }
    }

    private fun pillButtonLocal(label: String): TextView {
        val tv = textView(label, 15f, Color.WHITE, true)
        tv.gravity = Gravity.CENTER
        tv.background = rippleBg(Palette.ACCENT, dpf(999f))
        return tv
    }

    private fun keyView(key: String): View {
        val ctx = this
        val wrap = FrameLayout(ctx)
        wrap.background = rippleBg(Color.TRANSPARENT, dpf(32f), Palette.PRESS)
        when (key) {
            "bio" -> {
                val icon = iconView(R.drawable.ic_lock, 22f, Palette.TEXT_DIM)
                wrap.addView(icon, FrameLayout.LayoutParams(dpf(22f), dpf(22f), Gravity.CENTER))
                wrap.alpha = if (biometricReady() && repo.vault.biometric) 1f else 0f
                wrap.setOnClickListener { startBiometric() }
            }
            "del" -> {
                val icon = iconView(R.drawable.ic_back, 20f, Palette.TEXT)
                // 删除键用返回箭头旋转 180°，省一个资源
                icon.rotation = 180f
                wrap.addView(icon, FrameLayout.LayoutParams(dpf(20f), dpf(20f), Gravity.CENTER))
                wrap.setOnClickListener { backspace() }
            }
            else -> {
                val tv = textView(key, 24f, Palette.TEXT, true)
                tv.gravity = Gravity.CENTER
                wrap.addView(tv, FrameLayout.LayoutParams(-1, -1))
                wrap.setOnClickListener { type(key) }
            }
        }
        return wrap
    }

    // ------------------------------------------------------------ 输入

    private fun type(d: String) {
        if (entry.length >= MAX_LEN) return
        entry.append(d)
        setError("")
        refresh()
        if (entry.length == MAX_LEN) submit()
    }

    private fun backspace() {
        if (entry.isNotEmpty()) {
            entry.deleteCharAt(entry.length - 1)
            setError("")
            refresh()
        }
    }

    private fun refresh() {
        titleText.text = when (stage) {
            -1 -> "输入密码"
            0 -> if (modeIsUnlock()) "输入密码" else "设置私密密码"
            1 -> "再输一次确认"
            2 -> "设置诱饵密码"
            else -> "再输一次诱饵密码"
        }
        hintText.text = when (stage) {
            -1 -> if (repo.vault.decoyConfigured) "真实密码进私密文件夹，诱饵密码进另一个空相册" else "4-8 位数字"
            0 -> "4-8 位数字，请记牢。密码只保存在本机"
            1 -> "再输入一次，避免记错"
            2 -> "输错它就会进入一个干净的假相册，用来应付不想给看的人"
            else -> "再输入一次诱饵密码"
        }
        rebuildDots()
        val ready = entry.length >= MIN_LEN
        okBtn.alpha = if (ready) 1f else 0.4f
    }

    private fun modeIsUnlock(): Boolean = intent.getStringExtra(EXTRA_MODE) == MODE_UNLOCK

    private fun rebuildDots() {
        val count = maxOf(MIN_LEN, entry.length)
        if (dotsRow.childCount != count) {
            dotsRow.removeAllViews()
            for (i in 0 until count) {
                val dot = View(this)
                dot.background = roundedDrawable(Color.TRANSPARENT, dpf(99f), dpf(1.6f), 0x66FFFFFF)
                val lp = LinearLayout.LayoutParams(dpf(13f), dpf(13f))
                lp.setMargins(dpf(7f), 0, dpf(7f), 0)
                dotsRow.addView(dot, lp)
            }
        }
        for (i in 0 until dotsRow.childCount) {
            val dot = dotsRow.getChildAt(i)
            val filled = i < entry.length
            dot.background = if (filled) roundedDrawable(Palette.ACCENT, dpf(99f))
            else roundedDrawable(Color.TRANSPARENT, dpf(99f), dpf(1.6f), 0x66FFFFFF)
            dot.scaleX = if (filled) 1.12f else 1f
            dot.scaleY = if (filled) 1.12f else 1f
        }
    }

    private fun setError(msg: String) {
        errorText.text = msg
    }

    private fun shake() {
        dotsRow.animate().cancel()
        val steps = floatArrayOf(-10f, 10f, -7f, 7f, 0f)
        val offset = FloatArray(steps.size) { dpf(steps[it]).toFloat() }
        val anim = android.animation.ObjectAnimator.ofFloat(
            dotsRow, "translationX", *offset
        )
        anim.duration = 280
        anim.start()
        dotsRow.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
    }

    // ------------------------------------------------------------ 逻辑

    private fun submit() {
        val pin = entry.toString()
        if (pin.length < MIN_LEN) {
            setError("密码至少 4 位")
            shake()
            return
        }
        when (stage) {
            -1 -> verifyStage(pin)
            0 -> {
                pendingPin = pin
                stage = 1
                entry.setLength(0)
                setError("")
                refresh()
            }
            1 -> {
                if (pin != pendingPin) {
                    pendingPin = ""
                    stage = 0
                    entry.setLength(0)
                    setError("两次输入不一致，请重新设置")
                    shake()
                    refresh()
                    return
                }
                if (intent.getStringExtra(EXTRA_MODE) == MODE_SETUP) {
                    // 接着设置诱饵密码，两个都设完才真正落盘
                    stage = 2
                    entry.setLength(0)
                    setError("")
                    refresh()
                } else {
                    repo.setVaultPin(pin)
                    finishWith(RESULT_REAL)
                }
            }
            2 -> {
                // 诱饵密码必须和「真实密码」不同：改诱饵时 pendingPin 是空的，
                // 所以这里直接拿已保存的真密码来比，不能只比 pendingPin
                val sameAsReal = if (intent.getStringExtra(EXTRA_MODE) == MODE_SETUP) {
                    pin == pendingPin
                } else {
                    repo.checkVaultPin(pin) == VaultUnlock.REAL
                }
                if (sameAsReal) {
                    entry.setLength(0)
                    setError("诱饵密码不能和真实密码相同")
                    shake()
                    refresh()
                    return
                }
                pendingDecoy = pin
                stage = 3
                entry.setLength(0)
                setError("")
                refresh()
            }
            else -> {
                if (pin != pendingDecoy) {
                    pendingDecoy = ""
                    stage = 2
                    entry.setLength(0)
                    setError("两次输入不一致，请重新设置")
                    shake()
                    refresh()
                    return
                }
                val m = intent.getStringExtra(EXTRA_MODE)
                when (m) {
                    MODE_SETUP -> {
                        repo.setVaultPin(pendingPin)
                        repo.setDecoyPin(pendingDecoy)
                        verifyPersisted()
                        // 首次设置完直接进真身，诱饵只在输错密码时生效
                        finishWith(RESULT_REAL)
                    }
                    MODE_DECOY -> {
                        repo.setDecoyPin(pendingDecoy)
                        verifyPersisted()
                        finishWith(RESULT_DECOY)
                    }
                    else -> {
                        repo.setVaultPin(pendingPin)
                        verifyPersisted()
                        finishWith(RESULT_REAL)
                    }
                }
            }
        }
    }

    /**
     * 落盘后立刻从磁盘回读，确认两个密码都真的能校验通过。
     *
     * 之前有用户遇到「第一次设完诱饵密码，输进去却提示密码错误」——
     * 无论当时是不是手滑输错，这里都把「写进去了但校验不过」这种情况直接堵掉：
     * 一旦发现对不上，就用内存里的值重写一遍。
     */
    private fun verifyPersisted() {
        try {
            val saved = com.luma.gallery.data.VaultStore.load(this)
            val realOk = saved.configured &&
                com.luma.gallery.data.VaultStore.pinHash(pendingPin, saved.salt) == saved.hash
            if (!realOk && pendingPin.isNotEmpty()) repo.setVaultPin(pendingPin)

            if (pendingDecoy.isNotEmpty()) {
                val decoyOk = saved.decoyConfigured &&
                    com.luma.gallery.data.VaultStore.pinHash(pendingDecoy, saved.decoySalt) == saved.decoyHash
                if (!decoyOk) repo.setDecoyPin(pendingDecoy)
            }
        } catch (_: Throwable) {
        }
    }

    private fun verifyStage(pin: String) {
        val mode = intent.getStringExtra(EXTRA_MODE)
        if (mode == MODE_UNLOCK) {
            when (repo.checkVaultPin(pin)) {
                VaultUnlock.REAL -> finishWith(RESULT_REAL)
                VaultUnlock.DECOY -> finishWith(RESULT_DECOY)
                else -> {
                    entry.setLength(0)
                    setError("密码不对，请重试")
                    shake()
                    refresh()
                }
            }
            return
        }
        // 改密码前必须先验证真实密码（诱饵密码不算）
        if (repo.checkVaultPin(pin) == VaultUnlock.REAL) {
            stage = if (mode == MODE_DECOY) 2 else 0
            entry.setLength(0)
            setError("")
            refresh()
        } else {
            entry.setLength(0)
            setError("密码不对，请重试")
            shake()
            refresh()
        }
    }

    private fun finishWith(result: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, result))
        finish()
    }

    // ------------------------------------------------------------ 指纹解锁

    private fun biometricReady(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bm = getSystemService(android.hardware.biometrics.BiometricManager::class.java)
                bm != null && bm.canAuthenticate(
                    android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
                ) == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                @Suppress("DEPRECATION")
                val fm = getSystemService(FingerprintManager::class.java)
                fm != null && fm.isHardwareDetected && fm.hasEnrolledFingerprints()
            } else false
        } catch (t: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBiometric() {
        if (!biometricReady() || !repo.vault.biometric) {
            if (!repo.vault.biometric) setError("还没有在私密文件夹里开启指纹解锁")
            return
        }
        if (bioTried) return
        bioTried = true
        try {
            val cancel = CancellationSignal()
            signal = cancel
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val prompt = android.hardware.biometrics.BiometricPrompt.Builder(this)
                    .setTitle("解锁私密文件夹")
                    .setSubtitle("用已录入的指纹验证")
                    .setNegativeButton("改用密码", mainExecutor) { _, _ -> }
                    .build()
                prompt.authenticate(
                    cancel, mainExecutor,
                    object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(
                            result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?
                        ) {
                            finishWith(RESULT_REAL)
                        }

                        override fun onAuthenticationError(code: Int, msg: CharSequence?) {
                            bioTried = false
                        }

                        override fun onAuthenticationFailed() {
                            bioTried = false
                        }
                    })
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                @Suppress("DEPRECATION")
                val fm = getSystemService(FingerprintManager::class.java) ?: return
                @Suppress("DEPRECATION")
                fm.authenticate(null, cancel, 0, object : FingerprintManager.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: FingerprintManager.AuthenticationResult?) {
                        finishWith(RESULT_REAL)
                    }

                    override fun onAuthenticationError(errMsgId: Int, errString: CharSequence?) {
                        bioTried = false
                    }

                    override fun onAuthenticationFailed() {
                        bioTried = false
                    }
                }, null)
            }
        } catch (t: Throwable) {
            bioTried = false
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            signal?.cancel()
        } catch (_: Throwable) {
        }
    }
}
