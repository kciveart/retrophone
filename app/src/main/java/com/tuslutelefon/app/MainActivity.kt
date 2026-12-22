package com.tuslutelefon.app

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RelativeLayout
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class MainActivity : Activity(), TextureView.SurfaceTextureListener {

    private data class AppEntry(
        val label: String,
        val lowerLabel: String,
        val firstLetter: String,
        val pkg: String,
        val cls: String
    )

    private data class Q10KeySpec(
        val main: String,
        val alt: String = "",
        val weight: Float = 1f,
        val role: KeyRole = KeyRole.CHAR,
        val requiresSlide: Boolean = false
    )

    private enum class KeyRole { CHAR, ALT, SHIFT, SYM, T9_TOGGLE, BACKSPACE, ENTER, SPACE }
    private enum class ScreenState { HOME, MENU, APP }
    private enum class KeyboardLayer { QWERTY, SYM_TR, T9 }

    private val trLocale = Locale("tr")
    private val io = Executors.newSingleThreadExecutor()
    private val touchIo = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reqCodeShizuku = 1001

    private var shellService: IShellService? = null
    private var virtualDisplayId: Int = -1
    private var displaySurface: Surface? = null

    private lateinit var rootView: LinearLayout
    private lateinit var topBezel: RelativeLayout
    private lateinit var touchLockBtn: TopIconButton
    private lateinit var imePickerBtn: TopIconButton

    private lateinit var textureView: TextureView
    private lateinit var radioHomeView: VintageRadioHomeView
    private lateinit var menuOverlay: RelativeLayout
    private lateinit var menuSearchBar: TextView
    private lateinit var menuListView: ListView
    private lateinit var menuLetterView: TextView
    private lateinit var touchBlockerView: View
    private lateinit var cursorOverlay: CursorOverlayView
    private lateinit var statusPill: TextView

    private lateinit var qwertyBoard: LinearLayout
    private lateinit var symBoard: LinearLayout
    private lateinit var t9Board: LinearLayout

    private var allApps: List<AppEntry> = emptyList()
    private var visibleApps: List<AppEntry> = emptyList()
    private var selectedMenuIdx = 0
    private var searchQuery = StringBuilder()

    private var screenState = ScreenState.HOME
    private var kbLayer = KeyboardLayer.QWERTY
    private var altActive = false
    private var shiftActive = false
    private var touchLocked = false

    private var lastT9Key = '\u0000'
    private var lastT9Index = 0
    private var lastT9Time = 0L
    private val t9Map = mapOf(
        '1' to ".,?!1@-_/",
        '2' to "abcç2",
        '3' to "def3",
        '4' to "ghiığ4",
        '5' to "jkl5",
        '6' to "mnoö6",
        '7' to "pqrsş7",
        '8' to "tuvü8",
        '9' to "wxyz9",
        '0' to " 0+"
    )

    private var vdW = 1120
    private var vdH = 1080
    private val vdDpi = 440

    private var vibrator: Vibrator? = null
    private var buzzPending: Runnable? = null
    private var clickTrack: AudioTrack? = null
    private var slideThresholdPx = 4f
    private var menuScrollAccum = 0f

    private val radioTicker = object : Runnable {
        override fun run() {
            if (screenState == ScreenState.HOME) {
                radioHomeView.invalidate()
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val binderListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { checkAndConnectShizuku() }
    }

    private val permListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == reqCodeShizuku) {
            runOnUiThread {
                if (result == PackageManager.PERMISSION_GRANTED) bindShizukuService()
                else setStatus("Shizuku izni yok")
            }
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            shellService = IShellService.Stub.asInterface(service)
            setStatus("Hazır")
            ensureVirtualDisplay()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            virtualDisplayId = -1
            setStatus("Shizuku koptu")
        }
    }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, ShellService::class.java.name))
            .daemon(false)
            .processNameSuffix("shell")
            .debuggable(true)
            .version(5)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        slideThresholdPx = max(
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, 0.35f, resources.displayMetrics),
            4f
        )
        initHapticsAndAudio()
        buildUi()
        loadApps()
        mainHandler.post(radioTicker)

        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        checkAndConnectShizuku()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(radioTicker)
        cancelPendingAndBuzz()
        try { clickTrack?.release() } catch (_: Throwable) {}
        clickTrack = null
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeRequestPermissionResultListener(permListener)
        io.execute {
            try { shellService?.releaseDisplay() } catch (_: Throwable) {}
        }
        try { Shizuku.unbindUserService(userServiceArgs, serviceConn, true) } catch (_: Throwable) {}
        displaySurface?.release()
        displaySurface = null
        io.shutdown()
        touchIo.shutdown()
        super.onDestroy()
    }

    @Deprecated("Launcher pin")
    override fun onBackPressed() {
        when (screenState) {
            ScreenState.APP -> sendKeyAction(KeyEvent.KEYCODE_BACK)
            ScreenState.MENU -> {
                if (searchQuery.isNotEmpty()) {
                    searchQuery.clear()
                    applyMenuFilter()
                } else {
                    setScreenState(ScreenState.HOME)
                }
            }
            ScreenState.HOME -> { /* Ana ekranda kal */ }
        }
    }

    private fun hideSystemKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(rootView.windowToken, 0)
        } catch (_: Throwable) {}
    }

    private fun initHapticsAndAudio() {
        vibrator = if (Build.VERSION.SDK_INT >= 31) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

        try {
            val sr = 44100
            val count = 280
            val pcm = ShortArray(count)
            val rnd = Random(10)
            var lp1 = 0.0
            var lp2 = 0.0
            for (i in 0 until count) {
                val t = i.toDouble() / sr
                val white = rnd.nextDouble() * 2.0 - 1.0
                lp1 += 0.36 * (white - lp1)
                lp2 += 0.12 * (white - lp2)
                val crisp = (lp1 - lp2) * exp(-t * 1700.0) * 1.4
                val dt = t - 0.0006
                val thump = if (dt > 0.0) sin(2.0 * PI * 185.0 * dt) * exp(-dt * 760.0) * 0.45 else 0.0
                val sample = (crisp + thump) * 0.22
                pcm[i] = (sample.coerceIn(-1.0, 1.0) * 32767.0).toInt().toShort()
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(sr)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            clickTrack = track
        } catch (_: Throwable) {
            clickTrack = null
        }
    }

    private fun vibrateDirect(effect: VibrationEffect) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
                    .build()
                v.vibrate(effect, attrs)
            } else {
                v.vibrate(effect)
            }
        } catch (_: Throwable) {}
    }

    private fun startKeyHoldBuzz(view: View) {
        cancelPendingAndBuzz()
        val r = Runnable {
            try {
                @Suppress("DEPRECATION")
                view.performHapticFeedback(
                    HapticFeedbackConstants.CLOCK_TICK,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING or
                        HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                )
            } catch (_: Throwable) {}
            if (Build.VERSION.SDK_INT >= 26) {
                val v = vibrator ?: return@Runnable
                val eff = if (v.hasAmplitudeControl()) {
                    VibrationEffect.createWaveform(longArrayOf(0, 140), intArrayOf(0, 100), 0)
                } else {
                    VibrationEffect.createWaveform(longArrayOf(0, 14, 12), 0)
                }
                vibrateDirect(eff)
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(longArrayOf(0, 14, 12), 0)
            }
        }
        buzzPending = r
        mainHandler.postDelayed(r, 2L)
    }

    private fun fireKeyClickFeedback(view: View) {
        cancelPendingAndBuzz()
        try {
            @Suppress("DEPRECATION")
            view.performHapticFeedback(
                HapticFeedbackConstants.LONG_PRESS,
                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING or
                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
            )
        } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= 26) {
            vibrateDirect(VibrationEffect.createOneShot(24L, 255))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(24L)
        }
        try {
            clickTrack?.let {
                it.stop()
                it.reloadStaticData()
                it.play()
            }
        } catch (_: Throwable) {}
    }

    private fun cancelPendingAndBuzz() {
        buzzPending?.let { mainHandler.removeCallbacks(it) }
        buzzPending = null
        try { vibrator?.cancel() } catch (_: Throwable) {}
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
    )

    private fun dpInt(v: Int): Int = dp(v.toFloat()).toInt()

    private fun buildUi() {
        rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.parseColor("#2A2D34"),
                    Color.parseColor("#0B0C0E"),
                    Color.parseColor("#08090B"),
                    Color.parseColor("#0B0C0E"),
                    Color.parseColor("#2A2D34")
                )
            )
        }

        // --- EN TEPE: DUZ SIYAH KAMERA/CENTIK + SOL UST ALTIN "eff.perfect" ---
        topBezel = RelativeLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setPadding(dpInt(14), dpInt(34), dpInt(10), dpInt(6))
        }
        topBezel.addView(
            GoldBrandTextView(this, "eff.perfect"),
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_START)
                addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
            }
        )

        val topRightActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        imePickerBtn = TopIconButton(this, TopIconType.KEYBOARD, false) {
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showInputMethodPicker()
            } catch (_: Throwable) {}
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dpInt(36), dpInt(28)).apply {
                marginEnd = dpInt(6)
            }
        }
        topRightActions.addView(imePickerBtn)

        touchLockBtn = TopIconButton(this, TopIconType.TOUCH_LOCK, false) {
            touchLocked = !touchLocked
            touchLockBtn.active = touchLocked
            touchLockBtn.invalidate()
            touchBlockerView.visibility = if (touchLocked) View.VISIBLE else View.GONE
            setStatus(if (touchLocked) "Dokunma Kilitli" else "Dokunma Açık")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dpInt(42), dpInt(28))
        }
        topRightActions.addView(touchLockBtn)

        topBezel.addView(
            topRightActions,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_END)
                addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
            }
        )
        rootView.addView(topBezel)

        rootView.setOnApplyWindowInsetsListener { _, insets ->
            val cutoutTop = if (Build.VERSION.SDK_INT >= 28) {
                insets.displayCutout?.safeInsetTop ?: 0
            } else 0
            val statusTop = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.statusBars()).top
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop
            }
            val safeTop = max(max(cutoutTop, statusTop), dpInt(32))
            topBezel.setPadding(dpInt(14), safeTop + dpInt(4), dpInt(10), dpInt(6))
            insets
        }

        // --- GORILLA GLASS CERCEVELI EKRAN (Renk filtresiz app alani) ---
        val glassOuter = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#3A352C"),
                    Color.parseColor("#141312"),
                    Color.parseColor("#080809")
                )
            ).apply { cornerRadius = dp(13f) }
            setPadding(dpInt(2), dpInt(2), dpInt(2), dpInt(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.50f
            ).apply {
                setMargins(dpInt(6), 0, dpInt(6), 0)
            }
        }

        val screenInner = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(11f)
            }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        textureView = TextureView(this).apply {
            surfaceTextureListener = this@MainActivity
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnTouchListener { _, ev -> handleScreenTouch(ev) }
        }
        screenInner.addView(textureView)

        // --- VINTAGE FM RADYO ANA EKRAN (3 widget!) ---
        radioHomeView = VintageRadioHomeView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                if (!touchLocked) openMenuFresh()
            }
        }
        screenInner.addView(radioHomeView)

        // --- SADE METIN BASLATICI MENUSU (Sadece app adi + sagda A/B/C) ---
        menuOverlay = RelativeLayout(this).apply {
            setBackgroundColor(Color.parseColor("#141210"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        menuSearchBar = TextView(this).apply {
            text = "UYGULAMALAR"
            setTextColor(Color.parseColor("#C7B68A"))
            setBackgroundColor(Color.parseColor("#1E1A16"))
            textSize = 11.5f
            typeface = Typeface.create("serif", Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dpInt(14), dpInt(8), dpInt(14), dpInt(8))
            id = View.generateViewId()
        }
        menuOverlay.addView(
            menuSearchBar,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { addRule(RelativeLayout.ALIGN_PARENT_TOP) }
        )

        // Sagda buyuk sade alfabetik harf gostergesi (A, B, C...)
        val indexRail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#181512"))
            id = View.generateViewId()
        }
        menuLetterView = TextView(this).apply {
            text = "A"
            setTextColor(Color.parseColor("#D9382E"))
            textSize = 26f
            typeface = Typeface.create("serif", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        indexRail.addView(menuLetterView)
        menuOverlay.addView(
            indexRail,
            RelativeLayout.LayoutParams(dpInt(44), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                addRule(RelativeLayout.ALIGN_PARENT_END)
                addRule(RelativeLayout.BELOW, menuSearchBar.id)
            }
        )

        menuListView = ListView(this).apply {
            divider = GradientDrawable().apply { setColor(Color.parseColor("#24201C")) }
            dividerHeight = dpInt(1)
            setBackgroundColor(Color.parseColor("#141210"))
            setOnItemClickListener { _, _, position, _ ->
                if (!touchLocked && position in visibleApps.indices) {
                    launchAppOnVirtualScreen(visibleApps[position])
                }
            }
        }
        menuOverlay.addView(
            menuListView,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                addRule(RelativeLayout.BELOW, menuSearchBar.id)
                addRule(RelativeLayout.START_OF, indexRail.id)
            }
        )
        screenInner.addView(menuOverlay)

        // Dokunma kilidi katmani
        touchBlockerView = View(this).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnTouchListener { _, _ -> true }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        screenInner.addView(touchBlockerView)

        // Mouse imleci katmani
        cursorOverlay = CursorOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        screenInner.addView(cursorOverlay)

        statusPill = TextView(this).apply {
            text = "Shizuku..."
            setTextColor(Color.WHITE)
            textSize = 9.5f
            setPadding(dpInt(7), dpInt(2), dpInt(7), dpInt(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B0000000"))
                cornerRadius = dp(7f)
            }
            setOnClickListener { checkAndConnectShizuku() }
        }
        screenInner.addView(
            statusPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { setMargins(dpInt(6), dpInt(6), dpInt(6), dpInt(6)) }
        )

        glassOuter.addView(screenInner)
        rootView.addView(glassOuter)

        // --- ORTA SERIT: GERI | SESSIZ OPTIK TOUCHPAD | ANA ---
        val padStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#14161B"), Color.parseColor("#050608"))
            )
            setPadding(dpInt(7), dpInt(6), dpInt(7), dpInt(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dpInt(66)
            )
        }

        padStrip.addView(
            Q10SystemSideKey(this, SideIcon.BACK, "Geri") {
                when (screenState) {
                    ScreenState.APP -> sendKeyAction(KeyEvent.KEYCODE_BACK)
                    ScreenState.MENU -> {
                        if (searchQuery.isNotEmpty()) {
                            searchQuery.clear()
                            applyMenuFilter()
                        } else {
                            setScreenState(ScreenState.HOME)
                        }
                    }
                    ScreenState.HOME -> openMenuFresh()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.72f)
                    .apply { marginEnd = dpInt(6) }
            }
        )

        padStrip.addView(
            OpticalTouchpadView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2.56f)
            }
        )

        padStrip.addView(
            Q10SystemSideKey(this, SideIcon.HOME, "Ana") {
                hideSystemKeyboard()
                RetroImeService.instance?.hideIme()
                searchQuery.clear()
                setScreenState(ScreenState.HOME)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.72f)
                    .apply { marginStart = dpInt(6) }
            }
        )
        rootView.addView(padStrip)

        // --- FOTOGERCEKCI BLACKBERRY Q10 4 SATIRLI KLAVYE ---
        val kbHolder = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#0D0E12"), Color.parseColor("#040406"))
            )
            setPadding(dpInt(4), dpInt(1), dpInt(4), dpInt(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.46f
            )
        }

        qwertyBoard = buildQ10QwertyBoard()
        symBoard = buildQ10SymTrBoard()
        t9Board = buildQ10T9Board()
        symBoard.visibility = View.GONE
        t9Board.visibility = View.GONE

        kbHolder.addView(qwertyBoard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        kbHolder.addView(symBoard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        kbHolder.addView(t9Board, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootView.addView(kbHolder)

        setContentView(rootView)
        setScreenState(ScreenState.HOME)
    }

    // --- 3 WIDGET'LI VINTAGE FM RADYO ANA EKRANI ---
    private inner class VintageRadioHomeView(context: Context) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val monthNames = arrayOf(
            "Ocak", "Şubat", "Mart", "Nisan", "Mayıs", "Haziran",
            "Temmuz", "Ağustos", "Eylül", "Ekim", "Kasım", "Aralık"
        )
        private val hourColors = intArrayOf(
            Color.parseColor("#8A7729"), // 00:00 bok sarisi
            Color.parseColor("#0A0A0C"), // 01:00 siyah
            Color.parseColor("#A37AC4"), // 05:30 sabah gunes eflatun
            Color.parseColor("#6CC4EA"), // 10:00 acik mavi
            Color.parseColor("#F5DB49"), // 12:00 sari
            Color.parseColor("#D4A024"), // 15:00 altin sarisi
            Color.parseColor("#3E5875"), // 18:00 koyu soluk mavi
            Color.parseColor("#7D3A46"), // 21:00 soluk bordo
            Color.parseColor("#946636"), // 23:00 bordonun sari katilmis hali
            Color.parseColor("#8A7729"), // 24:00 bok sarisi
            Color.parseColor("#0A0A0C")  // 01:00 dongu siyah
        )
        private val hourStops = floatArrayOf(
            0.0f / 24f,
            1.0f / 24f,
            5.5f / 24f,
            10.0f / 24f,
            12.0f / 24f,
            15.0f / 24f,
            18.0f / 24f,
            21.0f / 24f,
            23.0f / 24f,
            23.7f / 24f,
            1.0f
        )

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cal = Calendar.getInstance()
            val dayOfMonth = cal.get(Calendar.DAY_OF_MONTH)
            val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            val daysLeft = (daysInMonth - dayOfMonth).coerceAtLeast(0)
            val monthIndex = cal.get(Calendar.MONTH)
            val year = cal.get(Calendar.YEAR)
            val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
            val daysInYear = cal.getActualMaximum(Calendar.DAY_OF_YEAR)

            val hour = cal.get(Calendar.HOUR_OF_DAY)
            val minute = cal.get(Calendar.MINUTE)
            val second = cal.get(Calendar.SECOND)
            val hourFloat = hour + minute / 60f + second / 3600f
            val hoursLeft = (24f - hourFloat).toInt().coerceIn(0, 24)

            // Retro Braun/Grundig koyu ceviz-komur radyo govdesi
            p.shader = LinearGradient(
                0f, 0f, 0f, h,
                Color.parseColor("#1D1915"),
                Color.parseColor("#0E0C0A"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, p)
            p.shader = null

            // Ince dis pirinc cerceve cizgisi
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f)
            p.color = Color.parseColor("#4D4230")
            canvas.drawRect(dp(6f), dp(6f), w - dp(6f), h - dp(6f), p)
            p.style = Paint.Style.FILL

            val padX = dp(12f)
            val innerW = w - padX * 2f

            // =================================================================
            // 1) UST WIDGET: YESIL AYLIK SERIT + EL YAZISI AY + KIRMIZI CEMBER
            // =================================================================
            val topBand = RectF(padX, dp(12f), w - padX, h * 0.285f)
            p.shader = LinearGradient(
                0f, topBand.top, 0f, topBand.bottom,
                intArrayOf(
                    Color.parseColor("#193827"),
                    Color.parseColor("#2B6142"),
                    Color.parseColor("#173223")
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(topBand, dp(6f), dp(6f), p)
            p.shader = null

            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f)
            p.color = Color.parseColor("#8C7D5A")
            canvas.drawRoundRect(topBand, dp(6f), dp(6f), p)
            p.style = Paint.Style.FILL

            // Sol basta el yazisi zarif ay adi
            val monthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#F5ECD8")
                textSize = dp(20f)
                typeface = Typeface.create("cursive", Typeface.ITALIC)
                setShadowLayer(dp(1.5f), 0f, dp(1f), Color.parseColor("#80000000"))
            }
            val mName = monthNames[monthIndex]
            canvas.drawText(
                mName,
                topBand.left + dp(10f),
                topBand.centerY() - (monthPaint.descent() + monthPaint.ascent()) / 2f,
                monthPaint
            )

            // Ayin gun cizgileri (ay adinin saginda)
            val tickStartX = topBand.left + max(monthPaint.measureText(mName) + dp(20f), dp(78f))
            val tickEndX = topBand.right - dp(12f)
            val tickSpan = (tickEndX - tickStartX).coerceAtLeast(10f)
            val baseLineY = topBand.bottom - dp(14f)

            for (d in 1..daysInMonth) {
                val frac = if (daysInMonth > 1) (d - 1).toFloat() / (daysInMonth - 1) else 0f
                val tx = tickStartX + frac * tickSpan
                val dist = (d - dayOfMonth).toFloat()
                val influence = exp(-(dist * dist) / 2.6f).toFloat()
                val tickH = dp(8f) + dp(15f) * influence
                val tickW = dp(0.9f) + dp(2.0f) * influence
                p.color = if (d == dayOfMonth) Color.WHITE else Color.parseColor("#C8E8D8EE")
                p.strokeWidth = tickW
                canvas.drawLine(tx, baseLineY - tickH, tx, baseLineY, p)
            }

            // Anlik gun pozisyonu + kirmizi yuvarlak cember (ayin bitmesine kalan gun!)
            val activeDayFrac = if (daysInMonth > 1) (dayOfMonth - 1).toFloat() / (daysInMonth - 1) else 0f
            val activeDayX = tickStartX + activeDayFrac * tickSpan

            // Kucuk anlik gun numarasi ("22" gibi)
            p.color = Color.parseColor("#FFF4DC")
            p.textSize = dp(9.5f)
            p.typeface = Typeface.create("serif", Typeface.BOLD)
            p.textAlign = Paint.Align.CENTER
            canvas.drawText(dayOfMonth.toString(), activeDayX, topBand.bottom - dp(3.5f), p)

            // Kirmizi cember (kalan gun icinde!)
            val circleR = dp(11.5f)
            val circleY = topBand.top + dp(17f)
            val clampedCX = activeDayX.coerceIn(tickStartX + circleR, tickEndX - circleR)
            p.color = Color.parseColor("#660E0908")
            canvas.drawCircle(clampedCX, circleY, circleR, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(2.2f)
            p.color = Color.parseColor("#E03A2E")
            canvas.drawCircle(clampedCX, circleY, circleR, p)
            p.style = Paint.Style.FILL
            p.color = Color.parseColor("#FFF5EB")
            p.textSize = dp(11f)
            p.typeface = Typeface.create("serif", Typeface.BOLD)
            canvas.drawText(daysLeft.toString(), clampedCX, circleY - (p.descent() + p.ascent()) / 2f, p)

            // =================================================================
            // 2) ORTA WIDGET: 24 SAATLIK FM RADYO CUBUGU + DEGRADE + CIZGILER
            // =================================================================
            val midTop = topBand.bottom + dp(13f)
            val barH = dp(13f)
            val barRect = RectF(padX, midTop + dp(16f), w - padX, midTop + dp(16f) + barH)

            // Eski loading cubugu gibi oyuklu FM kanali
            p.color = Color.parseColor("#0D0B09")
            canvas.drawRoundRect(barRect, dp(2f), dp(2f), p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f)
            p.color = Color.parseColor("#6E6046")
            canvas.drawRoundRect(barRect, dp(2f), dp(2f), p)
            p.style = Paint.Style.FILL

            // Gecen kisim: hafif vintage amber dolgu (eski loading cubugu bolmeli)
            val hourFrac = (hourFloat / 24f).coerceIn(0f, 1f)
            val fillRight = barRect.left + innerW * hourFrac
            val segW = dp(5f)
            var sx = barRect.left + dp(2f)
            p.color = Color.parseColor("#C7B68A")
            while (sx + segW <= fillRight - dp(1f)) {
                canvas.drawRect(sx, barRect.top + dp(2.5f), sx + segW - dp(1.4f), barRect.bottom - dp(2.5f), p)
                sx += segW
            }

            // Hemen altinda cok ince 24 saat renk degradesi
            val gradTop = barRect.bottom + dp(4.5f)
            val gradH = dp(5.5f)
            val gradRect = RectF(padX, gradTop, w - padX, gradTop + gradH)
            p.shader = LinearGradient(
                gradRect.left, 0f, gradRect.right, 0f,
                hourColors, hourStops, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(gradRect, dp(2f), dp(2f), p)
            p.shader = null

            // Renk degradesinin altinda 24 saat ince beyaz cizgiler (yumusak dalga buyume!)
            val hTicksBaseY = gradRect.bottom + dp(24f)
            for (hr in 0..24) {
                val tx = padX + (hr / 24f) * innerW
                val dist = hr - hourFloat
                val infl = exp(-(dist * dist) / 2.2f).toFloat()
                val th = dp(6.5f) + dp(13.5f) * infl
                val tw = dp(0.8f) + dp(2.2f) * infl
                p.color = if (abs(dist) < 0.5f) Color.WHITE else Color.parseColor("#C0F2E9D8")
                p.strokeWidth = tw
                canvas.drawLine(tx, hTicksBaseY - th, tx, hTicksBaseY, p)

                if (hr % 6 == 0) {
                    p.color = Color.parseColor("#9B8D72")
                    p.textSize = dp(8.5f)
                    p.typeface = Typeface.MONOSPACE
                    p.textAlign = when (hr) {
                        0 -> Paint.Align.LEFT
                        24 -> Paint.Align.RIGHT
                        else -> Paint.Align.CENTER
                    }
                    canvas.drawText(String.format(Locale.US, "%02d", hr), tx, hTicksBaseY + dp(9.5f), p)
                }
            }

            // KIRMIZI DIK DIKDORTGEN (ici delik — hem cubugu hem renk degradesini keser!)
            val curX = padX + hourFrac * innerW
            val markerW = dp(16f)
            val mHalf = markerW / 2f
            val clampedMX = curX.coerceIn(padX + mHalf, w - padX - mHalf)
            val markerRect = RectF(
                clampedMX - mHalf,
                barRect.top - dp(3f),
                clampedMX + mHalf,
                hTicksBaseY - dp(1f)
            )
            // Ici bos kalin kirmizi pencere
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(2.2f)
            p.color = Color.parseColor("#E03A2E")
            canvas.drawRect(markerRect, p)
            p.style = Paint.Style.FILL

            // Ustunde gece 00:00'a kalan saat sayisi ("7" gibi)
            val tagRect = RectF(clampedMX - dp(12f), markerRect.top - dp(15f), clampedMX + dp(12f), markerRect.top)
            p.color = Color.parseColor("#E03A2E")
            canvas.drawRoundRect(tagRect, dp(2.5f), dp(2.5f), p)
            p.color = Color.WHITE
            p.textSize = dp(10.5f)
            p.typeface = Typeface.create("serif", Typeface.BOLD)
            p.textAlign = Paint.Align.CENTER
            canvas.drawText(hoursLeft.toString(), clampedMX, tagRect.centerY() - (p.descent() + p.ascent()) / 2f, p)

            // =================================================================
            // 3) ALT WIDGET: AYRI CAMEKAN RADYO SAAT & TARIH PENCERESI
            // =================================================================
            val panelTop = hTicksBaseY + dp(17f)
            val panelRect = RectF(padX, panelTop, w - padX, h - dp(12f))

            // Ic radyo camekan arka isigi (sicak vintage zumrut-amber)
            p.shader = LinearGradient(
                0f, panelRect.top, 0f, panelRect.bottom,
                intArrayOf(
                    Color.parseColor("#111714"),
                    Color.parseColor("#1C241E"),
                    Color.parseColor("#101512")
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(panelRect, dp(8f), dp(8f), p)
            p.shader = null

            // Ust cam yansimasi
            p.shader = LinearGradient(
                0f, panelRect.top, 0f, panelRect.top + panelRect.height() * 0.36f,
                Color.parseColor("#24FFF6E0"), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(
                RectF(panelRect.left + dp(2f), panelRect.top + dp(1.5f), panelRect.right - dp(2f), panelRect.top + panelRect.height() * 0.38f),
                dp(7f), dp(7f), p
            )
            p.shader = null

            // Pirinc camekan cerceve
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1.3f)
            p.color = Color.parseColor("#9C8A62")
            canvas.drawRoundRect(panelRect, dp(8f), dp(8f), p)
            p.style = Paint.Style.FILL

            // Detayli saat (HH:mm) + kucuk saniye (:ss)
            val timeStr = String.format(Locale.US, "%02d:%02d", hour, minute)
            val secStr = String.format(Locale.US, ":%02d", second)
            val dateStr = SimpleDateFormat("d MMMM yyyy • EEEE", trLocale).format(cal.time)
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val batStr = if (pct in 0..100) "$pct%" else "--%"

            // Sol ust & sag ust kucuk enstruman etiketleri
            p.color = Color.parseColor("#8FA092")
            p.textSize = dp(9f)
            p.typeface = Typeface.MONOSPACE
            p.textAlign = Paint.Align.LEFT
            canvas.drawText("FM • GÜN $dayOfYear/$daysInYear", panelRect.left + dp(10f), panelRect.top + dp(14f), p)
            p.textAlign = Paint.Align.RIGHT
            canvas.drawText("PİL $batStr", panelRect.right - dp(10f), panelRect.top + dp(14f), p)

            // Buyuk sicak fildisi saat
            val tPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#F5ECD8")
                textSize = dp(42f)
                typeface = Typeface.create("serif", Typeface.BOLD)
            }
            val sPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#D9382E")
                textSize = dp(20f)
                typeface = Typeface.create("serif", Typeface.BOLD)
            }
            val tw = tPaint.measureText(timeStr)
            val sw = sPaint.measureText(secStr)
            val clockStartX = panelRect.centerX() - (tw + sw) / 2f
            val clockY = panelRect.centerY() + dp(7f)
            canvas.drawText(timeStr, clockStartX, clockY, tPaint)
            canvas.drawText(secStr, clockStartX + tw + dp(2f), clockY, sPaint)

            // Altinda detayli Turkce tarih
            p.color = Color.parseColor("#D8C9A6")
            p.textSize = dp(13.5f)
            p.typeface = Typeface.create("serif", Typeface.ITALIC)
            p.textAlign = Paint.Align.CENTER
            canvas.drawText(dateStr, panelRect.centerX(), panelRect.bottom - dp(10f), p)
        }
    }

    // --- KROM YATAY FRET SERIDI ---
    private fun makeChromeFret(): View = object : View(this) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            p.shader = LinearGradient(
                0f, 0f, w, 0f,
                intArrayOf(
                    Color.parseColor("#1F2228"),
                    Color.parseColor("#8D95A2"),
                    Color.parseColor("#EAEFF6"),
                    Color.parseColor("#A4ACB9"),
                    Color.parseColor("#23262D")
                ),
                floatArrayOf(0f, 0.14f, 0.50f, 0.86f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h * 0.56f, p)
            p.shader = null
            p.color = Color.parseColor("#CC000000")
            canvas.drawRect(0f, h * 0.56f, w, h, p)
        }
    }.apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dpInt(3)
        )
    }

    private fun buildQ10QwertyBoard(): LinearLayout {
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(
            listOf(
                Q10KeySpec("Q", "#"), Q10KeySpec("W", "1"), Q10KeySpec("E", "2"),
                Q10KeySpec("R", "3"), Q10KeySpec("T", "("), Q10KeySpec("Y", ")"),
                Q10KeySpec("U", "_"), Q10KeySpec("I", "-"), Q10KeySpec("O", "+"),
                Q10KeySpec("P", "@")
            ),
            listOf(
                Q10KeySpec("A", "*"), Q10KeySpec("S", "4"), Q10KeySpec("D", "5"),
                Q10KeySpec("F", "6"), Q10KeySpec("G", "/"), Q10KeySpec("H", ":"),
                Q10KeySpec("J", ";"), Q10KeySpec("K", "'"), Q10KeySpec("L", "\""),
                Q10KeySpec("DEL", "", 1f, KeyRole.BACKSPACE, false)
            ),
            listOf(
                Q10KeySpec("alt", "", 1f, KeyRole.ALT, false),
                Q10KeySpec("Z", "7"), Q10KeySpec("X", "8"), Q10KeySpec("C", "9"),
                Q10KeySpec("V", "?"), Q10KeySpec("B", "!"), Q10KeySpec("N", "₺"),
                Q10KeySpec("M", "."), Q10KeySpec(",", ""),
                Q10KeySpec("ENT", "", 1f, KeyRole.ENTER, requiresSlide = true)
            ),
            listOf(
                Q10KeySpec("SHF", "", 1.12f, KeyRole.SHIFT, false),
                Q10KeySpec("0", "", 1.08f, KeyRole.CHAR, false),
                Q10KeySpec("SPC", "", 3.6f, KeyRole.SPACE, false),
                Q10KeySpec("sym", "", 1.25f, KeyRole.SYM, requiresSlide = true),
                Q10KeySpec("T9", "", 1.15f, KeyRole.T9_TOGGLE, requiresSlide = true)
            )
        )
        rows.forEachIndexed { idx, specs ->
            board.addView(makeChromeFret())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.parseColor("#040406"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, if (idx == 3) 0.90f else 1.06f
                )
            }
            for (s in specs) {
                row.addView(Q10SculptedKeyView(this, s) { handleQ10Key(s) }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, s.weight
                    ).apply { setMargins(dpInt(1), dpInt(1), dpInt(1), dpInt(1)) }
                })
            }
            board.addView(row)
        }
        board.addView(makeChromeFret())
        return board
    }

    private fun buildQ10SymTrBoard(): LinearLayout {
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0").map { Q10KeySpec(it) },
            listOf("ğ", "ü", "ş", "ı", "ö", "ç", "@", "#", "₺", "DEL").map {
                Q10KeySpec(it, "", 1f, if (it == "DEL") KeyRole.BACKSPACE else KeyRole.CHAR)
            },
            listOf("(", ")", "-", "_", "/", ":", ";", "!", "?", "ENT").map {
                Q10KeySpec(it, "", 1f, if (it == "ENT") KeyRole.ENTER else KeyRole.CHAR, requiresSlide = (it == "ENT"))
            },
            listOf(
                Q10KeySpec("SHF", "", 1.12f, KeyRole.SHIFT),
                Q10KeySpec("+", "", 1.05f, KeyRole.CHAR),
                Q10KeySpec("SPC", "", 3.45f, KeyRole.SPACE),
                Q10KeySpec("ABC", "", 1.35f, KeyRole.SYM, requiresSlide = true),
                Q10KeySpec("T9", "", 1.15f, KeyRole.T9_TOGGLE, requiresSlide = true)
            )
        )
        rows.forEachIndexed { idx, specs ->
            board.addView(makeChromeFret())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.parseColor("#040406"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, if (idx == 3) 0.90f else 1.06f
                )
            }
            for (s in specs) {
                row.addView(Q10SculptedKeyView(this, s) { handleQ10Key(s) }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, s.weight
                    ).apply { setMargins(dpInt(1), dpInt(1), dpInt(1), dpInt(1)) }
                })
            }
            board.addView(row)
        }
        board.addView(makeChromeFret())
        return board
    }

    private fun buildQ10T9Board(): LinearLayout {
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(
            listOf(Q10KeySpec("1", ".,?!"), Q10KeySpec("2", "abcç"), Q10KeySpec("3", "def")),
            listOf(Q10KeySpec("4", "ghiığ"), Q10KeySpec("5", "jkl"), Q10KeySpec("6", "mnoö")),
            listOf(Q10KeySpec("7", "pqrsş"), Q10KeySpec("8", "tuvü"), Q10KeySpec("9", "wxyz")),
            listOf(
                Q10KeySpec("SHF", "", 1f, KeyRole.SHIFT),
                Q10KeySpec("0", "SPC"),
                Q10KeySpec("DEL", "", 0.85f, KeyRole.BACKSPACE),
                Q10KeySpec("Q10", "", 0.95f, KeyRole.T9_TOGGLE, requiresSlide = true),
                Q10KeySpec("ENT", "", 0.85f, KeyRole.ENTER, requiresSlide = true)
            )
        )
        rows.forEach { specs ->
            board.addView(makeChromeFret())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.parseColor("#040406"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            for (s in specs) {
                row.addView(Q10SculptedKeyView(this, s) { handleT9Key(s) }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, s.weight
                    ).apply { setMargins(dpInt(1), dpInt(1), dpInt(1), dpInt(1)) }
                })
            }
            board.addView(row)
        }
        board.addView(makeChromeFret())
        return board
    }

    private fun handleQ10Key(s: Q10KeySpec) {
        hideSystemKeyboard()
        when (s.role) {
            KeyRole.ALT -> altActive = !altActive
            KeyRole.SHIFT -> shiftActive = !shiftActive
            KeyRole.SYM -> {
                kbLayer = if (kbLayer == KeyboardLayer.SYM_TR) KeyboardLayer.QWERTY else KeyboardLayer.SYM_TR
                updateKeyboardLayer()
            }
            KeyRole.T9_TOGGLE -> {
                kbLayer = if (kbLayer == KeyboardLayer.T9) KeyboardLayer.QWERTY else KeyboardLayer.T9
                updateKeyboardLayer()
            }
            KeyRole.SPACE -> commitOrMenu(" ")
            KeyRole.BACKSPACE -> deleteTextOrMenu()
            KeyRole.ENTER -> enterTextOrMenu()
            KeyRole.CHAR -> {
                val raw = if (altActive && s.alt.isNotEmpty()) {
                    altActive = false
                    s.alt
                } else s.main
                val out = if (raw.length == 1 && raw[0].isLetter()) {
                    if (shiftActive) {
                        shiftActive = false
                        raw.uppercase(trLocale)
                    } else raw.lowercase(trLocale)
                } else raw
                commitOrMenu(out)
            }
        }
    }

    private fun handleT9Key(s: Q10KeySpec) {
        hideSystemKeyboard()
        when (s.role) {
            KeyRole.SHIFT -> shiftActive = !shiftActive
            KeyRole.BACKSPACE -> {
                lastT9Key = '\u0000'
                deleteTextOrMenu()
            }
            KeyRole.ENTER -> {
                lastT9Key = '\u0000'
                enterTextOrMenu()
            }
            KeyRole.T9_TOGGLE -> {
                kbLayer = KeyboardLayer.QWERTY
                updateKeyboardLayer()
            }
            else -> {
                val d = s.main.firstOrNull() ?: return
                val chars = t9Map[d] ?: return
                val now = System.currentTimeMillis()
                if (d == lastT9Key && now - lastT9Time < 800L) {
                    lastT9Index = (lastT9Index + 1) % chars.length
                    deleteTextOrMenu()
                } else {
                    lastT9Key = d
                    lastT9Index = 0
                }
                lastT9Time = now
                val raw = chars[lastT9Index].toString()
                val out = if (shiftActive && raw[0].isLetter()) raw.uppercase(trLocale) else raw
                commitOrMenu(out)
            }
        }
    }

    private fun updateKeyboardLayer() {
        qwertyBoard.visibility = if (kbLayer == KeyboardLayer.QWERTY) View.VISIBLE else View.GONE
        symBoard.visibility = if (kbLayer == KeyboardLayer.SYM_TR) View.VISIBLE else View.GONE
        t9Board.visibility = if (kbLayer == KeyboardLayer.T9) View.VISIBLE else View.GONE
    }

    private fun openMenuFresh() {
        setScreenState(ScreenState.MENU)
        applyMenuFilter()
    }

    private fun commitOrMenu(text: String) {
        if (screenState == ScreenState.HOME || screenState == ScreenState.MENU) {
            if (text.isNotEmpty()) {
                searchQuery.append(text.lowercase(trLocale))
                setScreenState(ScreenState.MENU)
                applyMenuFilter()
            }
            return
        }
        val ime = RetroImeService.instance
        if (ime != null && ime.commitText(text)) return
        for (c in text) {
            val code = when (c.lowercaseChar()) {
                in 'a'..'z' -> KeyEvent.KEYCODE_A + (c.lowercaseChar() - 'a')
                in '0'..'9' -> KeyEvent.KEYCODE_0 + (c - '0')
                ' ' -> KeyEvent.KEYCODE_SPACE
                '.' -> KeyEvent.KEYCODE_PERIOD
                ',' -> KeyEvent.KEYCODE_COMMA
                else -> -1
            }
            if (code > 0) sendKeyAction(code)
        }
    }

    private fun deleteTextOrMenu() {
        if (screenState == ScreenState.MENU) {
            if (searchQuery.isNotEmpty()) {
                searchQuery.deleteCharAt(searchQuery.length - 1)
                applyMenuFilter()
            } else {
                setScreenState(ScreenState.HOME)
            }
            return
        }
        if (screenState == ScreenState.HOME) return
        val ime = RetroImeService.instance
        if (ime != null && ime.deleteChar()) return
        sendKeyAction(KeyEvent.KEYCODE_DEL)
    }

    private fun enterTextOrMenu() {
        if (screenState == ScreenState.MENU) {
            if (selectedMenuIdx in visibleApps.indices) {
                launchAppOnVirtualScreen(visibleApps[selectedMenuIdx])
            }
            return
        }
        if (screenState == ScreenState.HOME) {
            openMenuFresh()
            return
        }
        val ime = RetroImeService.instance
        if (ime != null && ime.sendEnter()) return
        sendKeyAction(KeyEvent.KEYCODE_ENTER)
    }

    private fun applyMenuFilter() {
        val q = searchQuery.toString().trim().lowercase(trLocale)
        menuSearchBar.text = if (q.isEmpty()) "UYGULAMALAR" else q.uppercase(trLocale)
        visibleApps = if (q.isEmpty()) {
            allApps
        } else {
            val starts = allApps.filter { it.lowerLabel.startsWith(q) }
            val contains = allApps.filter { !it.lowerLabel.startsWith(q) && it.lowerLabel.contains(q) }
            starts + contains
        }
        selectedMenuIdx = 0
        refreshMenuUi()
    }

    private fun refreshMenuUi() {
        (menuListView.adapter as? BaseAdapter)?.notifyDataSetChanged()
        if (visibleApps.isNotEmpty()) {
            selectedMenuIdx = selectedMenuIdx.coerceIn(0, visibleApps.size - 1)
            menuLetterView.text = visibleApps[selectedMenuIdx].firstLetter
            menuListView.smoothScrollToPosition(selectedMenuIdx)
        } else {
            menuLetterView.text = "-"
        }
    }

    private fun moveMenuSelection(delta: Int) {
        if (visibleApps.isEmpty()) return
        selectedMenuIdx = (selectedMenuIdx + delta).coerceIn(0, visibleApps.size - 1)
        menuLetterView.text = visibleApps[selectedMenuIdx].firstLetter
        (menuListView.adapter as? BaseAdapter)?.notifyDataSetChanged()
        menuListView.setSelectionFromTop(selectedMenuIdx, menuListView.height / 3)
    }

    // --- ALTIN MARKA ("eff.perfect") ---
    private inner class GoldBrandTextView(context: Context, private val label: String) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(18.5f)
            typeface = Typeface.create("serif", Typeface.BOLD_ITALIC)
            letterSpacing = 0.04f
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension((p.measureText(label) + dp(6f)).toInt(), (p.fontSpacing + dp(2f)).toInt())
        }

        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat()
            p.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(Color.parseColor("#FFF2AE"), Color.parseColor("#D4AF37"), Color.parseColor("#8A6512")),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawText(label, dp(1f), h / 2f - (p.descent() + p.ascent()) / 2f, p)
        }
    }

    private enum class TopIconType { KEYBOARD, TOUCH_LOCK }

    private inner class TopIconButton(
        context: Context,
        private val type: TopIconType,
        var active: Boolean,
        private val onTrigger: () -> Unit
    ) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var startY = 0f
        private var holding = false
        private var clicked = false

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            rect.set(dp(1f), dp(1f), w - dp(1f), h - dp(1f))
            p.color = if (active) Color.parseColor("#3B3115") else if (holding) Color.parseColor("#2A2F39") else Color.parseColor("#181B21")
            canvas.drawRoundRect(rect, dp(7f), dp(7f), p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1.1f)
            p.color = if (active) Color.parseColor("#D4AF37") else Color.parseColor("#474E5B")
            canvas.drawRoundRect(rect, dp(7f), dp(7f), p)
            p.style = Paint.Style.FILL

            val cx = w / 2f
            val cy = h / 2f
            p.color = if (active) Color.parseColor("#FFD966") else Color.parseColor("#DCE2EB")
            if (type == TopIconType.KEYBOARD) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(1.3f)
                canvas.drawRoundRect(RectF(cx - dp(9f), cy - dp(5.5f), cx + dp(9f), cy + dp(5.5f)), dp(2f), dp(2f), p)
                p.style = Paint.Style.FILL
                for (ix in -6..6 step 4) {
                    canvas.drawRect(cx + dp(ix - 0.8f), cy - dp(2.5f), cx + dp(ix + 0.8f), cy - dp(0.8f), p)
                }
                canvas.drawRect(cx - dp(5f), cy + dp(1.2f), cx + dp(5f), cy + dp(2.8f), p)
            } else {
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(1.5f)
                val shackle = RectF(cx - dp(4.5f), cy - dp(7.5f), cx + dp(4.5f), cy + dp(0.5f))
                if (active) canvas.drawArc(shackle, 180f, 180f, false, p)
                else canvas.drawArc(RectF(cx - dp(4.5f), cy - dp(8.5f), cx + dp(4.5f), cy - dp(0.5f)), 210f, 130f, false, p)
                p.style = Paint.Style.FILL
                canvas.drawRoundRect(RectF(cx - dp(6.2f), cy - dp(1f), cx + dp(6.2f), cy + dp(7f)), dp(2f), dp(2f), p)
            }
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    startY = ev.y
                    holding = true
                    clicked = false
                    startKeyHoldBuzz(this)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (holding && !clicked && (ev.y - startY) >= slideThresholdPx) {
                        clicked = true
                        fireKeyClickFeedback(this)
                        onTrigger()
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holding = false
                    clicked = false
                    cancelPendingAndBuzz()
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    // --- SESSIZ OPTIK TOUCHPAD ---
    private inner class OpticalTouchpadView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var inCursorMode = false
        private var inScrollMode = false
        private var virtualScrollX = 0f
        private var virtualScrollY = 0f

        private val enterCursorRunnable = Runnable {
            if (!inScrollMode) {
                inCursorMode = true
                cursorOverlay.showAtLastOrCenter()
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            rect.set(dp(1f), dp(2f), w - dp(1f), h - dp(2f))
            val r = dp(10f)
            paint.shader = LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                if (inCursorMode) Color.parseColor("#313640") else Color.parseColor("#232730"),
                Color.parseColor("#0B0C10"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null

            paint.shader = LinearGradient(
                0f, rect.top, 0f, rect.top + h * 0.38f,
                Color.parseColor("#26FFFFFF"),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(RectF(rect.left + dp(2f), rect.top + dp(1.5f), rect.right - dp(2f), rect.top + h * 0.4f), r, r, paint)
            paint.shader = null

            paint.color = Color.parseColor("#1DFFFFFF")
            val step = dp(11f)
            var y = rect.top + dp(11f)
            while (y < rect.bottom - dp(8f)) {
                var x = rect.left + dp(14f)
                while (x < rect.right - dp(12f)) {
                    canvas.drawCircle(x, y, dp(0.7f), paint)
                    x += step
                }
                y += step
            }

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.2f)
            paint.color = if (inCursorMode) Color.parseColor("#D4AF37") else Color.parseColor("#555D6B")
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL

            paint.color = if (inCursorMode) Color.parseColor("#FFD966") else Color.parseColor("#60FFFFFF")
            canvas.drawRoundRect(
                RectF(w / 2f - dp(16f), h / 2f - dp(1.2f), w / 2f + dp(16f), h / 2f + dp(1.2f)),
                dp(1.2f), dp(1.2f), paint
            )
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    downX = ev.x
                    downY = ev.y
                    lastX = ev.x
                    lastY = ev.y
                    inCursorMode = false
                    inScrollMode = false
                    menuScrollAccum = 0f
                    mainHandler.postDelayed(enterCursorRunnable, 260L)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - lastX
                    val dy = ev.y - lastY
                    lastX = ev.x
                    lastY = ev.y

                    if (inCursorMode) {
                        cursorOverlay.moveBy(dx * 2.35f, dy * 2.35f)
                    } else if (!inScrollMode && hypot(ev.x - downX, ev.y - downY) > dp(3.5f)) {
                        mainHandler.removeCallbacks(enterCursorRunnable)
                        inScrollMode = true
                        if (screenState == ScreenState.HOME) {
                            openMenuFresh()
                        } else if (screenState == ScreenState.APP && virtualDisplayId > 0) {
                            virtualScrollX = vdW * 0.5f
                            virtualScrollY = vdH * 0.5f
                            streamTouch(MotionEvent.ACTION_DOWN, virtualScrollX, virtualScrollY)
                        }
                    } else if (inScrollMode) {
                        if (screenState == ScreenState.MENU) {
                            menuScrollAccum += dy
                            val stepPx = dp(18f)
                            while (menuScrollAccum >= stepPx) {
                                moveMenuSelection(-1)
                                menuScrollAccum -= stepPx
                            }
                            while (menuScrollAccum <= -stepPx) {
                                moveMenuSelection(1)
                                menuScrollAccum += stepPx
                            }
                        } else if (screenState == ScreenState.APP && virtualDisplayId > 0) {
                            virtualScrollX = (virtualScrollX + dx * 2.8f).coerceIn(12f, vdW - 12f)
                            virtualScrollY = (virtualScrollY + dy * 3.1f).coerceIn(12f, vdH - 12f)
                            streamTouch(MotionEvent.ACTION_MOVE, virtualScrollX, virtualScrollY)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(enterCursorRunnable)
                    if (inCursorMode) {
                        val (cx, cy) = cursorOverlay.clickAndHide()
                        if (ev.actionMasked == MotionEvent.ACTION_UP) {
                            clickScreenAtViewCoord(cx, cy)
                        }
                        inCursorMode = false
                        invalidate()
                    } else if (inScrollMode) {
                        if (screenState == ScreenState.APP && virtualDisplayId > 0) {
                            streamTouch(MotionEvent.ACTION_UP, virtualScrollX, virtualScrollY)
                        }
                        inScrollMode = false
                    }
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }
    }

    private inner class CursorOverlayView(context: Context) : View(context) {
        private var visibleCursor = false
        private var cx = -1f
        private var cy = -1f
        private var rippleX = 0f
        private var rippleY = 0f
        private var rippleAlpha = 0

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(dp(2.5f), 0f, dp(1f), Color.BLACK)
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D4AF37")
            style = Paint.Style.STROKE
            strokeWidth = dp(2.4f)
        }

        fun showAtLastOrCenter() {
            if (cx < 0f || cy < 0f) {
                cx = width / 2f
                cy = height / 2f
            }
            visibleCursor = true
            invalidate()
        }

        fun moveBy(dx: Float, dy: Float) {
            cx = (cx + dx).coerceIn(0f, width.toFloat())
            cy = (cy + dy).coerceIn(0f, height.toFloat())
            invalidate()
        }

        fun clickAndHide(): Pair<Float, Float> {
            visibleCursor = false
            rippleX = cx
            rippleY = cy
            rippleAlpha = 235
            invalidate()
            mainHandler.postDelayed({
                rippleAlpha = 0
                invalidate()
            }, 190L)
            return Pair(cx, cy)
        }

        override fun onDraw(canvas: Canvas) {
            if (rippleAlpha > 0) {
                ripplePaint.alpha = rippleAlpha
                canvas.drawCircle(rippleX, rippleY, dp(13f), ripplePaint)
            }
            if (!visibleCursor) return
            val s = dp(17f)
            val path = Path().apply {
                moveTo(cx, cy)
                lineTo(cx, cy + s)
                lineTo(cx + s * 0.30f, cy + s * 0.72f)
                lineTo(cx + s * 0.72f, cy + s * 0.70f)
                close()
            }
            canvas.drawPath(path, fillPaint)
            canvas.drawPath(path, strokePaint)
        }
    }

    private enum class SideIcon { BACK, HOME }

    private inner class Q10SystemSideKey(
        context: Context,
        private val icon: SideIcon,
        private val label: String,
        private val onClick: () -> Unit
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var startY = 0f
        private var holding = false
        private var clicked = false

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val off = if (clicked) dp(2f) else 0f
            rect.set(dp(1f), dp(2f) + off, w - dp(1f), h - dp(2f) + off)
            paint.shader = LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                if (clicked) Color.parseColor("#13151B") else Color.parseColor("#2A2F39"),
                Color.parseColor("#0D0F13"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, dp(9f), dp(9f), paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1f)
            paint.color = if (holding) Color.parseColor("#8A93A4") else Color.parseColor("#474F5E")
            canvas.drawRoundRect(rect, dp(9f), dp(9f), paint)

            val cx = w / 2f
            val cy = h * 0.41f + off
            paint.color = Color.WHITE
            paint.strokeWidth = dp(1.9f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            if (icon == SideIcon.BACK) {
                val path = Path().apply {
                    moveTo(cx + dp(5f), cy - dp(5f))
                    lineTo(cx - dp(4f), cy)
                    lineTo(cx + dp(5f), cy + dp(5f))
                }
                canvas.drawPath(path, paint)
            } else {
                val path = Path().apply {
                    moveTo(cx - dp(7f), cy + dp(0.5f))
                    lineTo(cx, cy - dp(5.5f))
                    lineTo(cx + dp(7f), cy + dp(0.5f))
                    moveTo(cx - dp(5f), cy + dp(0.5f))
                    lineTo(cx - dp(5f), cy + dp(6f))
                    lineTo(cx + dp(5f), cy + dp(6f))
                    lineTo(cx + dp(5f), cy + dp(0.5f))
                }
                canvas.drawPath(path, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#AEB6C4")
            paint.textSize = dp(9.5f)
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, cx, h * 0.80f + off, paint)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    startY = ev.y
                    holding = true
                    clicked = false
                    startKeyHoldBuzz(this)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (holding && !clicked && (ev.y - startY) >= slideThresholdPx) {
                        clicked = true
                        fireKeyClickFeedback(this)
                        onClick()
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holding = false
                    clicked = false
                    cancelPendingAndBuzz()
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    private inner class Q10SculptedKeyView(
        context: Context,
        private val spec: Q10KeySpec,
        private val onTriggered: () -> Unit
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var startY = 0f
        private var holding = false
        private var clicked = false
        private var pressVisual = 0f

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = dp(7.5f)
            val depth = dp(3.5f)
            val off = pressVisual * depth

            rect.set(dp(0.4f), dp(1.5f) + depth, w - dp(0.4f), h - dp(0.4f))
            paint.shader = null
            paint.color = Color.parseColor("#020203")
            canvas.drawRoundRect(rect, r, r, paint)

            rect.set(dp(0.6f), dp(0.6f) + off, w - dp(0.6f), h - depth + off)
            val isToggleOn = (spec.role == KeyRole.ALT && altActive) ||
                (spec.role == KeyRole.SHIFT && shiftActive)

            val gradColors = when {
                clicked -> intArrayOf(Color.parseColor("#0D0F13"), Color.parseColor("#181B22"), Color.parseColor("#090A0D"))
                isToggleOn -> intArrayOf(Color.parseColor("#4F4423"), Color.parseColor("#332B14"), Color.parseColor("#1C1709"))
                holding -> intArrayOf(Color.parseColor("#3A404D"), Color.parseColor("#21252D"), Color.parseColor("#0F1116"))
                else -> intArrayOf(Color.parseColor("#343943"), Color.parseColor("#1B1E25"), Color.parseColor("#0A0B0E"))
            }
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, gradColors, floatArrayOf(0f, 0.42f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null

            if (!clicked) {
                val gloss = RectF(rect.left + dp(1.5f), rect.top + dp(1.2f), rect.right - dp(1.5f), rect.top + rect.height() * 0.40f)
                paint.shader = LinearGradient(
                    0f, gloss.top, 0f, gloss.bottom,
                    intArrayOf(Color.parseColor("#42FFFFFF"), Color.parseColor("#08FFFFFF"), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.6f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(gloss, r * 0.85f, r * 0.85f, paint)
                paint.shader = null
            }

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(0.9f)
            paint.color = when {
                isToggleOn -> Color.parseColor("#E0BA45")
                holding -> Color.parseColor("#737C8E")
                else -> Color.parseColor("#3F4552")
            }
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL

            val cx = rect.centerX()
            val cy = rect.centerY()
            when (spec.role) {
                KeyRole.SPACE -> {
                    paint.color = Color.parseColor("#D5DAE3")
                    val bw = w * 0.28f
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = dp(1.8f)
                    val sp = Path().apply {
                        moveTo(cx - bw / 2f, cy - dp(2.5f))
                        lineTo(cx - bw / 2f, cy + dp(2f))
                        lineTo(cx + bw / 2f, cy + dp(2f))
                        lineTo(cx + bw / 2f, cy - dp(2.5f))
                    }
                    canvas.drawPath(sp, paint)
                    paint.style = Paint.Style.FILL
                }
                KeyRole.BACKSPACE -> drawBackspaceIcon(canvas, cx, cy, Color.parseColor("#E6EAF0"))
                KeyRole.ENTER -> drawEnterIcon(canvas, cx, cy, Color.parseColor("#E6EAF0"))
                KeyRole.SHIFT -> drawShiftIcon(canvas, cx, cy, if (shiftActive) Color.parseColor("#FFD966") else Color.parseColor("#E6EAF0"))
                else -> {
                    if (spec.alt.isNotEmpty() && kbLayer == KeyboardLayer.QWERTY) {
                        paint.color = Color.parseColor("#A4ACB9")
                        paint.textSize = dp(9.5f)
                        paint.typeface = Typeface.DEFAULT_BOLD
                        paint.textAlign = Paint.Align.LEFT
                        canvas.drawText(spec.alt, rect.left + dp(3.8f), rect.top + dp(12.2f), paint)

                        paint.color = Color.parseColor("#F1F4F8")
                        paint.textSize = dp(17.5f)
                        paint.textAlign = Paint.Align.RIGHT
                        paint.setShadowLayer(dp(1f), 0f, dp(1f), Color.parseColor("#AA000000"))
                        canvas.drawText(spec.main, rect.right - dp(4.2f), rect.bottom - dp(6.5f), paint)
                        paint.clearShadowLayer()
                    } else {
                        paint.color = Color.parseColor("#F1F4F8")
                        paint.textSize = if (spec.main.length > 2) dp(11.5f) else dp(16.5f)
                        paint.typeface = Typeface.DEFAULT_BOLD
                        paint.textAlign = Paint.Align.CENTER
                        if (spec.alt.isNotEmpty()) {
                            canvas.drawText(spec.main, cx, cy - dp(2f), paint)
                            paint.color = Color.parseColor("#9DA6B5")
                            paint.textSize = dp(9.5f)
                            canvas.drawText(spec.alt, cx, cy + dp(12f), paint)
                        } else {
                            canvas.drawText(spec.main, cx, cy - (paint.descent() + paint.ascent()) / 2f, paint)
                        }
                    }
                }
            }
        }

        private fun drawBackspaceIcon(c: Canvas, cx: Float, cy: Float, col: Int) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.4f)
            paint.color = col
            val path = Path().apply {
                moveTo(cx - dp(7f), cy)
                lineTo(cx - dp(3f), cy - dp(4.5f))
                lineTo(cx + dp(6.5f), cy - dp(4.5f))
                lineTo(cx + dp(6.5f), cy + dp(4.5f))
                lineTo(cx - dp(3f), cy + dp(4.5f))
                close()
                moveTo(cx - dp(0.5f), cy - dp(2.2f))
                lineTo(cx + dp(3.5f), cy + dp(2.2f))
                moveTo(cx + dp(3.5f), cy - dp(2.2f))
                lineTo(cx - dp(0.5f), cy + dp(2.2f))
            }
            c.drawPath(path, paint)
            paint.style = Paint.Style.FILL
        }

        private fun drawEnterIcon(c: Canvas, cx: Float, cy: Float, col: Int) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.6f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = col
            val path = Path().apply {
                moveTo(cx + dp(5.5f), cy - dp(4.5f))
                lineTo(cx + dp(5.5f), cy + dp(1.8f))
                lineTo(cx - dp(5.5f), cy + dp(1.8f))
                moveTo(cx - dp(2.5f), cy - dp(1.5f))
                lineTo(cx - dp(5.8f), cy + dp(1.8f))
                lineTo(cx - dp(2.5f), cy + dp(5f))
            }
            c.drawPath(path, paint)
            paint.style = Paint.Style.FILL
        }

        private fun drawShiftIcon(c: Canvas, cx: Float, cy: Float, col: Int) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.5f)
            paint.color = col
            val path = Path().apply {
                moveTo(cx, cy - dp(6f))
                lineTo(cx + dp(6f), cy + dp(0.5f))
                lineTo(cx + dp(2.8f), cy + dp(0.5f))
                lineTo(cx + dp(2.8f), cy + dp(5.2f))
                lineTo(cx - dp(2.8f), cy + dp(5.2f))
                lineTo(cx - dp(2.8f), cy + dp(0.5f))
                lineTo(cx - dp(6f), cy + dp(0.5f))
                close()
            }
            c.drawPath(path, paint)
            paint.style = Paint.Style.FILL
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!spec.requiresSlide) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        holding = true
                        clicked = true
                        pressVisual = 1f
                        fireKeyClickFeedback(this)
                        onTriggered()
                        invalidate()
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        holding = false
                        clicked = false
                        pressVisual = 0f
                        cancelPendingAndBuzz()
                        invalidate()
                        return true
                    }
                }
                return true
            }

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    startY = ev.y
                    holding = true
                    clicked = false
                    pressVisual = 0.30f
                    startKeyHoldBuzz(this)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (holding && !clicked) {
                        val dy = ev.y - startY
                        pressVisual = 0.30f + 0.70f * (dy / slideThresholdPx).coerceIn(0f, 1f)
                        if (dy >= slideThresholdPx) {
                            clicked = true
                            pressVisual = 1f
                            fireKeyClickFeedback(this)
                            onTriggered()
                        }
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holding = false
                    clicked = false
                    pressVisual = 0f
                    cancelPendingAndBuzz()
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    private fun streamTouch(action: Int, x: Float, y: Float) {
        val svc = shellService ?: return
        touchIo.execute {
            try { svc.sendTouch(action, x, y, 0L) } catch (_: Throwable) {}
        }
    }

    private fun clickScreenAtViewCoord(vx: Float, vy: Float) {
        when (screenState) {
            ScreenState.HOME -> openMenuFresh()
            ScreenState.MENU -> {
                val listTop = menuListView.top.toFloat()
                val pos = menuListView.pointToPosition(vx.toInt(), (vy - listTop).toInt())
                val target = if (pos in visibleApps.indices) pos else selectedMenuIdx
                if (target in visibleApps.indices) launchAppOnVirtualScreen(visibleApps[target])
            }
            ScreenState.APP -> {
                val svc = shellService ?: return
                val vw = textureView.width.toFloat().coerceAtLeast(1f)
                val vh = textureView.height.toFloat().coerceAtLeast(1f)
                val tx = (vx * vdW / vw).coerceIn(0f, vdW.toFloat())
                val ty = (vy * vdH / vh).coerceIn(0f, vdH.toFloat())
                touchIo.execute {
                    try { svc.sendTap(tx, ty) } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun loadApps() {
        io.execute {
            val pm = packageManager
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val list = pm.queryIntentActivities(intent, 0)
                .filter { it.activityInfo.packageName != packageName }
                .map { ri ->
                    val label = ri.loadLabel(pm).toString().trim()
                    val first = label.firstOrNull()?.uppercase(trLocale) ?: "#"
                    AppEntry(
                        label = label,
                        lowerLabel = label.lowercase(trLocale),
                        firstLetter = first,
                        pkg = ri.activityInfo.packageName,
                        cls = ri.activityInfo.name
                    )
                }
                .sortedBy { it.lowerLabel }

            allApps = list
            visibleApps = list
            runOnUiThread {
                menuListView.adapter = object : BaseAdapter() {
                    override fun getCount(): Int = visibleApps.size
                    override fun getItem(pos: Int): Any = visibleApps[pos]
                    override fun getItemId(pos: Int): Long = pos.toLong()
                    override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
                        val item = visibleApps[pos]
                        val selected = (pos == selectedMenuIdx)
                        val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            typeface = Typeface.create("serif", Typeface.NORMAL)
                            setPadding(dpInt(14), dpInt(9), dpInt(10), dpInt(9))
                        }
                        tv.text = item.label
                        tv.textSize = if (selected) 16.5f else 15f
                        tv.setTextColor(if (selected) Color.parseColor("#FFF5DE") else Color.parseColor("#C7BCA5"))
                        tv.setBackgroundColor(if (selected) Color.parseColor("#3B2320") else Color.TRANSPARENT)
                        return tv
                    }
                }
                if (visibleApps.isNotEmpty()) {
                    menuLetterView.text = visibleApps[0].firstLetter
                }
            }
        }
    }

    private fun checkAndConnectShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                setStatus("Shizuku kapalı")
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindShizukuService()
            } else {
                setStatus("İzin...")
                Shizuku.requestPermission(reqCodeShizuku)
            }
        } catch (_: Throwable) {
            setStatus("Shizuku yok")
        }
    }

    private fun bindShizukuService() {
        try {
            setStatus("Bağlanıyor...")
            Shizuku.bindUserService(userServiceArgs, serviceConn)
        } catch (_: Throwable) {
            setStatus("Bağlantı hatası")
        }
    }

    private fun setStatus(msg: String) {
        runOnUiThread {
            statusPill.text = msg
            statusPill.visibility = if (msg == "Hazır" && screenState != ScreenState.MENU) {
                if (screenState == ScreenState.APP) View.GONE else View.GONE
            } else View.VISIBLE
            if (msg == "Dokunma Kilitli" || msg == "Dokunma Açık") {
                mainHandler.postDelayed({
                    if (shellService != null) statusPill.visibility = View.GONE
                }, 1200L)
            }
        }
    }

    private fun setScreenState(state: ScreenState) {
        screenState = state
        radioHomeView.visibility = if (state == ScreenState.HOME) View.VISIBLE else View.GONE
        menuOverlay.visibility = if (state == ScreenState.MENU) View.VISIBLE else View.GONE
        statusPill.visibility = if (virtualDisplayId > 0 && state != ScreenState.APP) View.GONE
        else if (state == ScreenState.APP && virtualDisplayId > 0) View.GONE
        else View.VISIBLE
        if (state == ScreenState.HOME) radioHomeView.invalidate()
    }

    private fun ensureVirtualDisplay() {
        val svc = shellService ?: return
        val surf = displaySurface ?: return
        if (textureView.width <= 0 || textureView.height <= 0) return

        vdW = textureView.width
        vdH = textureView.height
        io.execute {
            val id = try {
                svc.createDisplay(surf, vdW, vdH, vdDpi)
            } catch (_: Throwable) {
                -1
            }
            virtualDisplayId = id
            val err = try { svc.lastError } catch (_: Throwable) { "" }
            runOnUiThread {
                if (id > 0) setStatus("Hazır")
                else setStatus(if (err.isNotEmpty()) err.take(28) else "Ekran hatası")
            }
        }
    }

    private fun launchAppOnVirtualScreen(entry: AppEntry) {
        val svc = shellService
        if (svc == null) {
            checkAndConnectShizuku()
            return
        }
        hideSystemKeyboard()
        searchQuery.clear()
        setScreenState(ScreenState.APP)
        io.execute {
            try {
                if (virtualDisplayId <= 0) {
                    val surf = displaySurface ?: return@execute
                    vdW = if (textureView.width > 0) textureView.width else 1120
                    vdH = if (textureView.height > 0) textureView.height else 1080
                    virtualDisplayId = svc.createDisplay(surf, vdW, vdH, vdDpi)
                }
                svc.launchAppOnDisplay(entry.pkg, entry.cls)
                runOnUiThread { setStatus("Hazır") }
            } catch (_: Throwable) {
                setStatus("Açma hatası")
            }
        }
    }

    private fun sendKeyAction(keyCode: Int) {
        val svc = shellService ?: return
        touchIo.execute {
            try { svc.sendKey(keyCode) } catch (_: Throwable) {}
        }
    }

    private fun handleScreenTouch(ev: MotionEvent): Boolean {
        if (touchLocked || screenState != ScreenState.APP || virtualDisplayId <= 0) return true
        val vw = textureView.width.toFloat().coerceAtLeast(1f)
        val vh = textureView.height.toFloat().coerceAtLeast(1f)
        val tx = (ev.x * vdW / vw).coerceIn(0f, vdW.toFloat())
        val ty = (ev.y * vdH / vh).coerceIn(0f, vdH.toFloat())
        streamTouch(ev.actionMasked, tx, ty)
        return true
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        displaySurface?.release()
        displaySurface = Surface(surface)
        vdW = width
        vdH = height
        ensureVirtualDisplay()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (width > 0 && height > 0 && (width != vdW || height != vdH)) {
            vdW = width
            vdH = height
            io.execute {
                try { shellService?.resizeDisplay(vdW, vdH, vdDpi) } catch (_: Throwable) {}
            }
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        displaySurface?.release()
        displaySurface = null
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
}
