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
import android.telephony.TelephonyManager
import android.util.TypedValue
import android.view.Gravity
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
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RelativeLayout
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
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
        val pkg: String,
        val cls: String
    )

    private enum class ScreenState { HOME, MENU, APP }
    private enum class KeypadMode { NORMAL, BLACKBERRY, T9_TYPING }

    private val io = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reqCodeShizuku = 1001

    private var shellService: IShellService? = null
    private var virtualDisplayId: Int = -1
    private var displaySurface: Surface? = null

    private lateinit var topBezel: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var homeOverlay: RelativeLayout
    private lateinit var menuOverlay: LinearLayout
    private lateinit var appListView: ListView
    private lateinit var statusPill: TextView

    private lateinit var normalKeypad: LinearLayout
    private lateinit var typingContainer: LinearLayout
    private lateinit var bbBoard: LinearLayout
    private lateinit var numBoard: LinearLayout
    private lateinit var t9Board: LinearLayout
    private lateinit var modeToggleView: N73KeyView

    private lateinit var clockText: TextView
    private lateinit var dateText: TextView
    private lateinit var operatorText: TextView
    private lateinit var batteryText: TextView
    private lateinit var dialBufferText: TextView

    private var installedApps: List<AppEntry> = emptyList()
    private var screenState = ScreenState.HOME
    private var keypadMode = KeypadMode.NORMAL
    private var preferredTypingMode = KeypadMode.BLACKBERRY
    private var showingSymbols = false
    private var shiftUpper = false
    private var hasOpenApp = false
    private var dialBuffer = StringBuilder()

    // T9 coklu basis durumu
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
    private var vdH = 1040
    private val vdDpi = 440

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var isDraggingScreen = false

    private var vibrator: Vibrator? = null
    private var buzzPendingRunnable: Runnable? = null
    private var clickTrack: AudioTrack? = null
    private var slideThresholdPx = 10f

    private val clockTicker = object : Runnable {
        override fun run() {
            updateHomeInfo()
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    private val binderListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { checkAndConnectShizuku() }
    }

    private val permListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == reqCodeShizuku) {
            runOnUiThread {
                if (result == PackageManager.PERMISSION_GRANTED) {
                    bindShizukuService()
                } else {
                    setStatus("Shizuku izni yok")
                }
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
            .version(3)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        // En kucuk kaydirma esigi: ~1.0 mm
        slideThresholdPx = max(
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, 1.0f, resources.displayMetrics),
            6f
        )
        initHapticsAndAudio()
        buildUi()
        loadApps()
        updateHomeInfo()
        mainHandler.post(clockTicker)

        RetroImeService.onTypingChanged = { typing ->
            runOnUiThread {
                if (typing && screenState == ScreenState.APP) {
                    setKeypadMode(preferredTypingMode)
                } else if (!typing && keypadMode != KeypadMode.NORMAL) {
                    setKeypadMode(KeypadMode.NORMAL)
                }
            }
        }

        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        checkAndConnectShizuku()
    }

    override fun onDestroy() {
        RetroImeService.onTypingChanged = null
        mainHandler.removeCallbacks(clockTicker)
        cancelPendingAndBuzz()
        try {
            clickTrack?.release()
        } catch (_: Throwable) {
        }
        clickTrack = null
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeRequestPermissionResultListener(permListener)
        io.execute {
            try {
                shellService?.releaseDisplay()
            } catch (_: Throwable) {
            }
        }
        try {
            Shizuku.unbindUserService(userServiceArgs, serviceConn, true)
        } catch (_: Throwable) {
        }
        displaySurface?.release()
        displaySurface = null
        io.shutdown()
        super.onDestroy()
    }

    @Deprecated("Launcher pin")
    override fun onBackPressed() {
        when (screenState) {
            ScreenState.APP -> {
                if (keypadMode != KeypadMode.NORMAL) {
                    RetroImeService.instance?.hideIme()
                    setKeypadMode(KeypadMode.NORMAL)
                } else {
                    sendKeyAction(KeyEvent.KEYCODE_BACK)
                }
            }
            ScreenState.MENU -> setScreenState(if (hasOpenApp) ScreenState.APP else ScreenState.HOME)
            ScreenState.HOME -> {
                if (dialBuffer.isNotEmpty()) {
                    dialBuffer.clear()
                    updateDialBufferUi()
                }
            }
        }
    }

    private fun initHapticsAndAudio() {
        vibrator = if (Build.VERSION.SDK_INT >= 31) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

        // Kısık, analog BlackBerry kubbe-switch mekanik tikirtisi
        try {
            val sr = 44100
            val count = 320 // ~7.2 ms cok kisa ve tok
            val pcm = ShortArray(count)
            val rnd = Random(73)
            var lp1 = 0.0
            var lp2 = 0.0
            for (i in 0 until count) {
                val t = i.toDouble() / sr
                val white = rnd.nextDouble() * 2.0 - 1.0
                // Basit band-pass: plastik govde tikirtisi (~2-4 kHz)
                lp1 += 0.34 * (white - lp1)
                lp2 += 0.11 * (white - lp2)
                val crispNoise = (lp1 - lp2) * exp(-t * 1550.0) * 1.4
                // Cok kisa govde/kubbe oturma sesi (~190 Hz)
                val dt = t - 0.0007
                val domeThump = if (dt > 0.0) {
                    sin(2.0 * PI * 195.0 * dt) * exp(-dt * 720.0) * 0.42
                } else 0.0
                // Ikinci mikro sekme (gercek mekanik tus hissi)
                val dt2 = t - 0.0022
                val microTick = if (dt2 > 0.0) {
                    (lp1 - lp2) * exp(-dt2 * 2200.0) * 0.35
                } else 0.0

                val sample = (crispNoise + domeThump + microTick) * 0.24 // Kısık seviye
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

    private fun vibrateEffect(effect: VibrationEffect) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_TOUCH)
                    .build()
                v.vibrate(effect, attrs)
            } else {
                v.vibrate(effect)
            }
        } catch (_: Throwable) {
        }
    }

    private fun scheduleLowSteadyBuzz() {
        cancelPendingAndBuzz()
        val r = Runnable {
            if (Build.VERSION.SDK_INT >= 26) {
                val v = vibrator ?: return@Runnable
                val eff = if (v.hasAmplitudeControl()) {
                    // Hissedilen en dusuk sabit titresim
                    VibrationEffect.createWaveform(longArrayOf(0, 180), intArrayOf(0, 55), 0)
                } else {
                    VibrationEffect.createWaveform(longArrayOf(0, 10, 18), 0)
                }
                vibrateEffect(eff)
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(longArrayOf(0, 10, 18), 0)
            }
        }
        buzzPendingRunnable = r
        mainHandler.postDelayed(r, 2L)
    }

    private fun triggerStrongClickFeedback() {
        cancelPendingAndBuzz()
        // 1 mm kaydirinca guclu net vurus + titresim biter
        if (Build.VERSION.SDK_INT >= 26) {
            val v = vibrator
            if (v != null && v.hasVibrator()) {
                val eff = if (v.hasAmplitudeControl()) {
                    VibrationEffect.createOneShot(22L, 235)
                } else {
                    VibrationEffect.createOneShot(22L, VibrationEffect.DEFAULT_AMPLITUDE)
                }
                vibrateEffect(eff)
            }
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(22L)
        }
        playDomeClick()
    }

    private fun cancelPendingAndBuzz() {
        buzzPendingRunnable?.let { mainHandler.removeCallbacks(it) }
        buzzPendingRunnable = null
        try {
            vibrator?.cancel()
        } catch (_: Throwable) {
        }
    }

    private fun playDomeClick() {
        try {
            val t = clickTrack ?: return
            t.stop()
            t.reloadStaticData()
            t.play()
        } catch (_: Throwable) {
        }
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
    )

    private fun dpInt(v: Int): Int = dp(v.toFloat()).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // --- EN TEPE: DUZ SIYAH KAMERA/CENTIK ALANI + SOL UST ALTIN "Fuckerberg" ---
        topBezel = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setPadding(dpInt(16), dpInt(34), dpInt(16), dpInt(8))
        }
        val brandView = GoldBrandTextView(this, "Fuckerberg").apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.BOTTOM
            )
        }
        topBezel.addView(brandView)
        root.addView(topBezel)

        // Kamera deligi / centik yuksekligine gore tamamen siyah bosluk birak
        root.setOnApplyWindowInsetsListener { _, insets ->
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
            topBezel.setPadding(dpInt(16), safeTop + dpInt(4), dpInt(16), dpInt(8))
            insets
        }

        // --- BUYUTULMUS EKRAN (~%43) ---
        val screenBezel = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1B1E24"))
                cornerRadius = dp(18f)
            }
            setPadding(dpInt(3), dpInt(3), dpInt(3), dpInt(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.38f
            ).apply {
                setMargins(dpInt(8), 0, dpInt(8), dpInt(10))
            }
        }

        val screenInner = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(15f)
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

        // Ana ekran (renk filtresiz koyu tema)
        homeOverlay = RelativeLayout(this).apply {
            setBackgroundColor(Color.parseColor("#101216"))
            setPadding(dpInt(16), dpInt(12), dpInt(16), dpInt(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        operatorText = TextView(this).apply {
            text = "Şebeke"
            setTextColor(Color.parseColor("#CBD2DC"))
            textSize = 15f
        }
        homeOverlay.addView(
            operatorText,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_TOP)
                addRule(RelativeLayout.ALIGN_PARENT_START)
            }
        )

        batteryText = TextView(this).apply {
            text = "--%"
            setTextColor(Color.parseColor("#CBD2DC"))
            textSize = 15f
        }
        homeOverlay.addView(
            batteryText,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_TOP)
                addRule(RelativeLayout.ALIGN_PARENT_END)
            }
        )

        val centerClock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        clockText = TextView(this).apply {
            text = "12:00"
            setTextColor(Color.WHITE)
            textSize = 54f
            typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
        }
        dateText = TextView(this).apply {
            text = "22 Aralık Sal"
            setTextColor(Color.parseColor("#B4BCC8"))
            textSize = 17f
        }
        dialBufferText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#E5C45B"))
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            visibility = View.GONE
            setPadding(0, dpInt(8), 0, 0)
        }
        centerClock.addView(clockText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        centerClock.addView(dateText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        centerClock.addView(dialBufferText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        homeOverlay.addView(
            centerClock,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { addRule(RelativeLayout.CENTER_IN_PARENT) }
        )

        val leftSoftHint = TextView(this).apply {
            text = "Menü"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { setScreenState(ScreenState.MENU) }
        }
        homeOverlay.addView(
            leftSoftHint,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                addRule(RelativeLayout.ALIGN_PARENT_START)
            }
        )

        val rightSoftHint = TextView(this).apply {
            text = "Kişiler"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { openContacts() }
        }
        homeOverlay.addView(
            rightSoftHint,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                addRule(RelativeLayout.ALIGN_PARENT_END)
            }
        )
        screenInner.addView(homeOverlay)

        // Uygulama menusu (renk filtresiz)
        menuOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111317"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val menuHeader = TextView(this).apply {
            text = "  UYGULAMALAR"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1E222A"))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpInt(8), dpInt(8), dpInt(8), dpInt(8))
        }
        menuOverlay.addView(menuHeader)

        appListView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            dividerHeight = dpInt(1)
            choiceMode = ListView.CHOICE_MODE_SINGLE
            setOnItemClickListener { _, _, position, _ ->
                if (position in installedApps.indices) {
                    launchAppOnVirtualScreen(installedApps[position])
                }
            }
        }
        menuOverlay.addView(appListView)
        screenInner.addView(menuOverlay)

        statusPill = TextView(this).apply {
            text = "Shizuku..."
            setTextColor(Color.WHITE)
            textSize = 10f
            setPadding(dpInt(8), dpInt(3), dpInt(8), dpInt(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#99000000"))
                cornerRadius = dp(8f)
            }
            setOnClickListener { checkAndConnectShizuku() }
        }
        screenInner.addView(
            statusPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                setMargins(dpInt(8), dpInt(8), dpInt(8), dpInt(8))
            }
        )

        screenBezel.addView(screenInner)
        root.addView(screenBezel)

        // --- ALT TUS BOLGESI (~%57) ---
        val lowerArea = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setPadding(dpInt(8), 0, dpInt(8), dpInt(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.82f
            )
        }

        normalKeypad = buildNormalKeypad()
        typingContainer = buildTypingKeypad()
        typingContainer.visibility = View.GONE

        lowerArea.addView(normalKeypad, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        lowerArea.addView(typingContainer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        root.addView(lowerArea)
        setContentView(root)
        setScreenState(ScreenState.HOME)
    }

    private fun buildNormalKeypad(): LinearLayout {
        val keypad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // Hizli kontrol seridi: GERİ | ANA | BB/T9 (klavye) | MENÜ
        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.56f
            ).apply { bottomMargin = dpInt(3) }
        }
        utilRow.addView(makeKey("MENÜ", "", N73Icon.NONE, 1f, false, false, 12f) { onLeftSoftKey() })
        utilRow.addView(makeKey("GERİ", "", N73Icon.NONE, 1f, false, false, 12f) { onRightSoftKey() })
        utilRow.addView(makeKey("ANA", "", N73Icon.NONE, 1f, false, false, 12f) { goHome() })
        utilRow.addView(makeKey("⌨ BB/T9", "", N73Icon.NONE, 1.1f, false, false, 11f) {
            setKeypadMode(preferredTypingMode)
        })
        keypad.addView(utilRow)

        val topCluster = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.85f
            ).apply { bottomMargin = dpInt(4) }
        }

        val leftStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        leftStack.addView(makeKey("", "", N73Icon.DASH, 1f, true, true) { onLeftSoftKey() })
        leftStack.addView(makeKey("", "", N73Icon.CALL, 1f, true, true) { onCallKey() })
        topCluster.addView(leftStack)

        val dpad = N73DpadView(this) { keyCode -> handleDpadAction(keyCode) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1.08f
            ).apply { setMargins(dpInt(3), dpInt(3), dpInt(3), dpInt(3)) }
        }
        topCluster.addView(dpad)

        val rightStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        rightStack.addView(makeKey("", "", N73Icon.DASH, 1f, true, true) { onRightSoftKey() })
        rightStack.addView(makeKey("", "", N73Icon.END, 1f, true, true) { goHome() })
        topCluster.addView(rightStack)

        keypad.addView(topCluster)

        val numRows = listOf(
            listOf(Triple("1", "", '1'), Triple("2", "abc", '2'), Triple("3", "def", '3')),
            listOf(Triple("4", "ghi", '4'), Triple("5", "jkl", '5'), Triple("6", "mno", '6')),
            listOf(Triple("7", "pqrs", '7'), Triple("8", "tuv", '8'), Triple("9", "wxyz", '9')),
            listOf(Triple("*", "", '*'), Triple("0", "+", '0'), Triple("#", "", '#'))
        )
        for (r in numRows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            for ((main, sub, ch) in r) {
                row.addView(makeKey(main, sub, N73Icon.NONE, 1f) { handleNormalNumKey(ch) })
            }
            keypad.addView(row)
        }
        return keypad
    }

    private fun buildTypingKeypad(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // Ust kontrol seridi: GERİ | ANA | BB/T9 | BİTİR
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.72f
            )
        }
        topBar.addView(makeKey("GERİ", "", N73Icon.NONE, 1f, false, false, 12f) { onRightSoftKey() })
        topBar.addView(makeKey("ANA", "", N73Icon.NONE, 1f, false, false, 12f) { goHome() })
        val toggle = N73KeyView(this, "T9", "", N73Icon.NONE, false, 12f) {
            toggleTypingLayout()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(dpInt(2), dpInt(2), dpInt(2), dpInt(2))
            }
        }
        modeToggleView = toggle
        topBar.addView(toggle)
        topBar.addView(makeKey("BİTİR", "", N73Icon.NONE, 1f, false, false, 12f) {
            RetroImeService.instance?.hideIme()
            setKeypadMode(KeypadMode.NORMAL)
        })
        wrap.addView(topBar)

        // Ok tuslari seridi (BB ve T9 modlarinda hep kalir!)
        val arrowRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.78f
            ).apply { bottomMargin = dpInt(3) }
        }
        arrowRow.addView(makeKey("◄", "", N73Icon.NONE, 1f, false, false, 16f) { handleDpadAction(KeyEvent.KEYCODE_DPAD_LEFT) })
        arrowRow.addView(makeKey("▲", "", N73Icon.NONE, 1f, false, false, 16f) { handleDpadAction(KeyEvent.KEYCODE_DPAD_UP) })
        arrowRow.addView(makeKey("OK", "", N73Icon.NONE, 1.15f, false, false, 14f) { handleDpadAction(KeyEvent.KEYCODE_DPAD_CENTER) })
        arrowRow.addView(makeKey("▼", "", N73Icon.NONE, 1f, false, false, 16f) { handleDpadAction(KeyEvent.KEYCODE_DPAD_DOWN) })
        arrowRow.addView(makeKey("►", "", N73Icon.NONE, 1f, false, false, 16f) { handleDpadAction(KeyEvent.KEYCODE_DPAD_RIGHT) })
        wrap.addView(arrowRow)

        val boardsHolder = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 4.4f
            )
        }
        bbBoard = buildBlackBerryBoard()
        numBoard = buildSymbolBoard()
        t9Board = buildT9TypingBoard()
        numBoard.visibility = View.GONE
        t9Board.visibility = View.GONE

        boardsHolder.addView(bbBoard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        boardsHolder.addView(numBoard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        boardsHolder.addView(t9Board, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        wrap.addView(boardsHolder)
        return wrap
    }

    private fun buildBlackBerryBoard(): LinearLayout {
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun letterRow(chars: String, withEdges: Boolean = false) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            if (withEdges) {
                row.addView(makeKey("⇧", "", N73Icon.NONE, 1.25f, false, false, 15f) {
                    shiftUpper = !shiftUpper
                })
            }
            for (c in chars) {
                row.addView(makeKey(c.toString(), "", N73Icon.NONE, 1f, false, false, 16f) {
                    val out = if (shiftUpper) c.toString().uppercase(Locale("tr")) else c.toString()
                    commitTyped(out)
                    shiftUpper = false
                })
            }
            if (withEdges) {
                row.addView(makeKey("⌫", "", N73Icon.NONE, 1.3f, false, false, 15f) {
                    deleteTyped()
                })
            }
            board.addView(row)
        }

        letterRow("qwertyuıop")
        letterRow("asdfghjkl")
        letterRow("zxcvbnm", withEdges = true)
        letterRow("ğüşöç.,")

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        bottom.addView(makeKey("123", "", N73Icon.NONE, 1.2f, false, false, 13f) {
            showingSymbols = true
            updateTypingVisibility()
        })
        bottom.addView(makeKey("BOŞLUK", "", N73Icon.NONE, 3.0f, false, false, 13f) { commitTyped(" ") })
        bottom.addView(makeKey("↵", "", N73Icon.NONE, 1.3f, false, false, 17f) { sendEnterTyped() })
        board.addView(bottom)
        return board
    }

    private fun buildSymbolBoard(): LinearLayout {
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf("1234567890", "@#₺_&-+()/", "*\"':;!?")
        for ((idx, chars) in rows.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            for (c in chars) {
                row.addView(makeKey(c.toString(), "", N73Icon.NONE, 1f, false, false, 15f) {
                    commitTyped(c.toString())
                })
            }
            if (idx == 2) {
                row.addView(makeKey("⌫", "", N73Icon.NONE, 1.4f, false, false, 15f) { deleteTyped() })
            }
            board.addView(row)
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        bottom.addView(makeKey("ABC", "", N73Icon.NONE, 1.2f, false, false, 13f) {
            showingSymbols = false
            updateTypingVisibility()
        })
        bottom.addView(makeKey("BOŞLUK", "", N73Icon.NONE, 3.0f, false, false, 13f) { commitTyped(" ") })
        bottom.addView(makeKey("↵", "", N73Icon.NONE, 1.3f, false, false, 17f) { sendEnterTyped() })
        board.addView(bottom)
        return board
    }

    private fun buildT9TypingBoard(): LinearLayout {
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(
            listOf(Triple("1", ".,?!", '1'), Triple("2", "abcç", '2'), Triple("3", "def", '3')),
            listOf(Triple("4", "ghiığ", '4'), Triple("5", "jkl", '5'), Triple("6", "mnoö", '6')),
            listOf(Triple("7", "pqrsş", '7'), Triple("8", "tuvü", '8'), Triple("9", "wxyz", '9')),
            listOf(Triple("⇧", "", '*'), Triple("0", "boşluk", '0'), Triple("⌫", "", 'D'))
        )
        for (r in rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            for ((main, sub, code) in r) {
                row.addView(makeKey(main, sub, N73Icon.NONE, 1f, false, false, 20f) {
                    when (code) {
                        'D' -> {
                            lastT9Key = '\u0000'
                            deleteTyped()
                        }
                        '*' -> shiftUpper = !shiftUpper
                        else -> handleT9MultiTap(code)
                    }
                })
            }
            board.addView(row)
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.78f)
        }
        bottom.addView(makeKey("KLAVYE SEÇ", "", N73Icon.NONE, 1.3f, false, false, 12f) {
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showInputMethodPicker()
            } catch (_: Throwable) {
            }
        })
        bottom.addView(makeKey("↵ GÖNDER", "", N73Icon.NONE, 1.7f, false, false, 13f) {
            lastT9Key = '\u0000'
            sendEnterTyped()
        })
        board.addView(bottom)
        return board
    }

    private fun handleT9MultiTap(digit: Char) {
        val chars = t9Map[digit] ?: return
        val now = System.currentTimeMillis()
        if (digit == lastT9Key && (now - lastT9Time) < 850L) {
            lastT9Index = (lastT9Index + 1) % chars.length
            deleteTyped()
        } else {
            lastT9Key = digit
            lastT9Index = 0
        }
        lastT9Time = now
        val raw = chars[lastT9Index].toString()
        val out = if (shiftUpper && raw[0].isLetter()) raw.uppercase(Locale("tr")) else raw
        commitTyped(out)
    }

    private fun commitTyped(text: String) {
        val ime = RetroImeService.instance
        if (ime != null && ime.commitText(text)) return
        // IME henuz secilmediyse yedek olarak keyevent gonder
        for (ch in text) {
            val code = charToKeyCode(ch)
            if (code > 0) sendKeyAction(code)
        }
    }

    private fun deleteTyped() {
        val ime = RetroImeService.instance
        if (ime != null && ime.deleteChar()) return
        sendKeyAction(KeyEvent.KEYCODE_DEL)
    }

    private fun sendEnterTyped() {
        val ime = RetroImeService.instance
        if (ime != null && ime.sendEnter()) return
        sendKeyAction(KeyEvent.KEYCODE_ENTER)
    }

    private fun charToKeyCode(ch: Char): Int {
        return when (ch.lowercaseChar()) {
            in 'a'..'z' -> KeyEvent.KEYCODE_A + (ch.lowercaseChar() - 'a')
            in '0'..'9' -> KeyEvent.KEYCODE_0 + (ch - '0')
            ' ' -> KeyEvent.KEYCODE_SPACE
            '.' -> KeyEvent.KEYCODE_PERIOD
            ',' -> KeyEvent.KEYCODE_COMMA
            else -> -1
        }
    }

    private fun toggleTypingLayout() {
        showingSymbols = false
        preferredTypingMode = if (preferredTypingMode == KeypadMode.BLACKBERRY) {
            KeypadMode.T9_TYPING
        } else {
            KeypadMode.BLACKBERRY
        }
        setKeypadMode(preferredTypingMode)
    }

    private fun setKeypadMode(mode: KeypadMode) {
        keypadMode = mode
        if (mode == KeypadMode.NORMAL) {
            normalKeypad.visibility = View.VISIBLE
            typingContainer.visibility = View.GONE
        } else {
            normalKeypad.visibility = View.GONE
            typingContainer.visibility = View.VISIBLE
            updateTypingVisibility()
        }
    }

    private fun updateTypingVisibility() {
        if (keypadMode == KeypadMode.T9_TYPING) {
            bbBoard.visibility = View.GONE
            numBoard.visibility = View.GONE
            t9Board.visibility = View.VISIBLE
            modeToggleView.setLabel("BB")
        } else {
            t9Board.visibility = View.GONE
            bbBoard.visibility = if (showingSymbols) View.GONE else View.VISIBLE
            numBoard.visibility = if (showingSymbols) View.VISIBLE else View.GONE
            modeToggleView.setLabel("T9")
        }
    }

    private enum class N73Icon { NONE, DASH, CALL, END }

    private fun makeKey(
        mainLabel: String = "",
        subLabel: String = "",
        iconType: N73Icon = N73Icon.NONE,
        weight: Float = 1f,
        pill: Boolean = false,
        verticalParent: Boolean = false,
        fontSizeDp: Float = 22f,
        onTriggered: () -> Unit
    ): View {
        return N73KeyView(this, mainLabel, subLabel, iconType, pill, fontSizeDp, onTriggered).apply {
            layoutParams = if (verticalParent) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, weight)
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            }.apply {
                setMargins(dpInt(2), dpInt(2), dpInt(2), dpInt(2))
            }
        }
    }

    // Altin gradyan marka yazisi ("Fuckerberg")
    private inner class GoldBrandTextView(context: Context, private val label: String) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(20f)
            typeface = Typeface.create("serif", Typeface.BOLD_ITALIC)
            letterSpacing = 0.06f
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = (p.measureText(label) + dp(8f)).toInt()
            val h = (p.fontSpacing + dp(4f)).toInt()
            setMeasuredDimension(w, h)
        }

        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat()
            p.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(
                    Color.parseColor("#FFF0A8"),
                    Color.parseColor("#D4AF37"),
                    Color.parseColor("#8F6B14")
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            p.setShadowLayer(dp(2f), 0f, dp(1f), Color.parseColor("#66000000"))
            val baseY = h / 2f - (p.descent() + p.ascent()) / 2f
            canvas.drawText(label, dp(2f), baseY, p)
        }
    }

    // Fiziksel bas-1mm kaydir-vurus/tik tus bileseni
    private inner class N73KeyView(
        context: Context,
        private var mainLabel: String,
        private val subLabel: String,
        private val iconType: N73Icon,
        private val pill: Boolean,
        private val fontSizeDp: Float,
        private val onTriggered: () -> Unit
    ) : View(context) {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var startY = 0f
        private var holding = false
        private var clicked = false
        private var pressVisual = 0f

        fun setLabel(newLabel: String) {
            mainLabel = newLabel
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val radius = if (pill) min(w, h) * 0.44f else min(dp(10f), min(w, h) * 0.25f)
            val depth = dp(3.5f)
            val offset = pressVisual * depth

            rect.set(dp(1f), dp(1.5f) + depth, w - dp(1f), h - dp(1f))
            paint.shader = null
            paint.color = Color.parseColor("#060709")
            canvas.drawRoundRect(rect, radius, radius, paint)

            rect.set(dp(1f), dp(1f) + offset, w - dp(1f), h - depth + offset)
            val topCol = if (clicked) Color.parseColor("#16191F") else if (holding) Color.parseColor("#2B303A") else Color.parseColor("#252930")
            val botCol = if (clicked) Color.parseColor("#101216") else Color.parseColor("#16191F")
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, topCol, botCol, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, radius, radius, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1f)
            paint.color = if (clicked) Color.parseColor("#1F232A") else if (holding) Color.parseColor("#5C6472") else Color.parseColor("#3B404A")
            canvas.drawRoundRect(rect, radius, radius, paint)
            paint.style = Paint.Style.FILL

            if (!clicked) {
                paint.color = Color.parseColor("#28FFFFFF")
                paint.strokeWidth = dp(0.9f)
                canvas.drawLine(rect.left + radius * 0.6f, rect.top + dp(1.3f), rect.right - radius * 0.6f, rect.top + dp(1.3f), paint)
            }

            val cx = rect.centerX()
            val cy = rect.centerY()

            when (iconType) {
                N73Icon.DASH -> {
                    paint.color = Color.parseColor("#C2C7D0")
                    val dw = w * 0.30f
                    val dh = dp(4f)
                    canvas.drawRoundRect(RectF(cx - dw / 2f, cy - dh / 2f, cx + dw / 2f, cy + dh / 2f), dh / 2f, dh / 2f, paint)
                }
                N73Icon.CALL -> drawHandset(canvas, cx, cy, min(w, h) * 0.32f, Color.parseColor("#3BD16F"), false)
                N73Icon.END -> drawHandset(canvas, cx, cy, min(w, h) * 0.32f, Color.parseColor("#E34C48"), true)
                N73Icon.NONE -> {
                    paint.color = Color.WHITE
                    paint.textSize = dp(fontSizeDp)
                    paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    val mainW = paint.measureText(mainLabel)

                    val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#A5ACB8")
                        textSize = dp(min(fontSizeDp * 0.56f, 12.5f))
                    }
                    val subW = if (subLabel.isNotEmpty()) subPaint.measureText(subLabel) + dp(4f) else 0f
                    val totalW = mainW + subW
                    val xStart = cx - totalW / 2f
                    val baseY = cy - (paint.descent() + paint.ascent()) / 2f

                    canvas.drawText(mainLabel, xStart, baseY, paint)
                    if (subLabel.isNotEmpty()) {
                        canvas.drawText(subLabel, xStart + mainW + dp(4f), baseY + dp(0.5f), subPaint)
                    }
                }
            }
        }

        private fun drawHandset(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int, isEnd: Boolean) {
            canvas.save()
            canvas.translate(cx, cy + if (isEnd) size * 0.25f else 0f)
            if (!isEnd) canvas.rotate(-45f)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.STROKE
                strokeWidth = size * 0.34f
                strokeCap = Paint.Cap.ROUND
            }
            val arc = RectF(-size * 0.8f, -size * 0.55f, size * 0.8f, size * 0.85f)
            canvas.drawArc(arc, 210f, 120f, false, p)
            canvas.restore()
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    startY = ev.y
                    holding = true
                    clicked = false
                    pressVisual = 0.25f
                    scheduleLowSteadyBuzz()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (holding && !clicked) {
                        val dy = ev.y - startY
                        pressVisual = 0.25f + 0.75f * (dy / slideThresholdPx).coerceIn(0f, 1f)
                        if (dy >= slideThresholdPx) {
                            clicked = true
                            pressVisual = 1f
                            triggerStrongClickFeedback()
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
            return super.onTouchEvent(ev)
        }
    }

    private inner class N73DpadView(
        context: Context,
        private val onDirection: (Int) -> Unit
    ) : View(context) {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var startY = 0f
        private var activeKey = -1
        private var holding = false
        private var clicked = false
        private var pressVisual = 0f

        private fun hitKey(x: Float, y: Float): Int {
            val cx = width / 2f
            val cy = height / 2f
            val dx = x - cx
            val dy = y - cy
            val centerRadius = min(width, height) * 0.24f
            if (hypot(dx, dy) <= centerRadius) return KeyEvent.KEYCODE_DPAD_CENTER
            return if (abs(dx) > abs(dy)) {
                if (dx < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
            } else {
                if (dy < 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = dp(16f)
            val depth = dp(4.5f)
            val offset = pressVisual * depth

            rect.set(dp(1f), dp(2f) + depth, w - dp(1f), h - dp(1f))
            paint.shader = null
            paint.color = Color.parseColor("#060709")
            canvas.drawRoundRect(rect, r, r, paint)

            rect.set(dp(1f), dp(1f) + offset, w - dp(1f), h - depth + offset)
            val shiftX = if (clicked) {
                when (activeKey) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> -dp(2f)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> dp(2f)
                    else -> 0f
                }
            } else 0f
            val shiftY = if (clicked) {
                when (activeKey) {
                    KeyEvent.KEYCODE_DPAD_UP -> -dp(2f)
                    KeyEvent.KEYCODE_DPAD_DOWN -> dp(2f)
                    else -> 0f
                }
            } else 0f
            rect.offset(shiftX, shiftY)

            val topCol = if (clicked) Color.parseColor("#16191F") else if (holding) Color.parseColor("#2B303A") else Color.parseColor("#252930")
            val botCol = if (clicked) Color.parseColor("#101216") else Color.parseColor("#16191F")
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, topCol, botCol, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.1f)
            paint.color = if (holding) Color.parseColor("#5C6472") else Color.parseColor("#3B404A")
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL

            val cx = rect.centerX()
            val cy = rect.centerY()
            val spreadX = rect.width() * 0.34f
            val spreadY = rect.height() * 0.34f
            val tri = dp(8f)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(3.2f)
            paint.color = if (activeKey == KeyEvent.KEYCODE_DPAD_CENTER && holding) Color.WHITE else Color.parseColor("#9DA4B0")
            canvas.drawCircle(cx, cy, dp(15f), paint)
            paint.style = Paint.Style.FILL

            drawTriangle(canvas, cx, cy - spreadY, tri, 0f, activeKey == KeyEvent.KEYCODE_DPAD_UP && holding)
            drawTriangle(canvas, cx, cy + spreadY, tri, 180f, activeKey == KeyEvent.KEYCODE_DPAD_DOWN && holding)
            drawTriangle(canvas, cx - spreadX, cy, tri, 270f, activeKey == KeyEvent.KEYCODE_DPAD_LEFT && holding)
            drawTriangle(canvas, cx + spreadX, cy, tri, 90f, activeKey == KeyEvent.KEYCODE_DPAD_RIGHT && holding)
        }

        private fun drawTriangle(canvas: Canvas, cx: Float, cy: Float, size: Float, rot: Float, active: Boolean) {
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(rot)
            val path = Path().apply {
                moveTo(0f, -size)
                lineTo(-size * 0.9f, size * 0.65f)
                lineTo(size * 0.9f, size * 0.65f)
                close()
            }
            paint.color = if (active) Color.WHITE else Color.parseColor("#E3E6EC")
            canvas.drawPath(path, paint)
            canvas.restore()
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    activeKey = hitKey(ev.x, ev.y)
                    startY = ev.y
                    holding = true
                    clicked = false
                    pressVisual = 0.25f
                    scheduleLowSteadyBuzz()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (holding && !clicked) {
                        val dy = ev.y - startY
                        pressVisual = 0.25f + 0.75f * (dy / slideThresholdPx).coerceIn(0f, 1f)
                        if (dy >= slideThresholdPx) {
                            clicked = true
                            pressVisual = 1f
                            triggerStrongClickFeedback()
                            if (activeKey > 0) onDirection(activeKey)
                        }
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holding = false
                    clicked = false
                    activeKey = -1
                    pressVisual = 0f
                    cancelPendingAndBuzz()
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }
    }

    private fun updateHomeInfo() {
        val now = Date()
        clockText.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
        dateText.text = SimpleDateFormat("d MMMM E", Locale("tr")).format(now)
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        batteryText.text = if (pct in 0..100) "$pct%" else "--%"
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val op = tm?.networkOperatorName?.trim().orEmpty()
        operatorText.text = if (op.isNotEmpty()) op else "Şebeke"
    }

    private fun updateDialBufferUi() {
        if (dialBuffer.isEmpty()) {
            dialBufferText.visibility = View.GONE
            dialBufferText.text = ""
        } else {
            dialBufferText.visibility = View.VISIBLE
            dialBufferText.text = dialBuffer.toString()
        }
    }

    private fun handleNormalNumKey(ch: Char) {
        when (screenState) {
            ScreenState.HOME -> {
                dialBuffer.append(ch)
                updateDialBufferUi()
            }
            ScreenState.APP -> {
                val code = when (ch) {
                    '0' -> KeyEvent.KEYCODE_0
                    '1' -> KeyEvent.KEYCODE_1
                    '2' -> KeyEvent.KEYCODE_2
                    '3' -> KeyEvent.KEYCODE_3
                    '4' -> KeyEvent.KEYCODE_4
                    '5' -> KeyEvent.KEYCODE_5
                    '6' -> KeyEvent.KEYCODE_6
                    '7' -> KeyEvent.KEYCODE_7
                    '8' -> KeyEvent.KEYCODE_8
                    '9' -> KeyEvent.KEYCODE_9
                    '*' -> KeyEvent.KEYCODE_STAR
                    '#' -> KeyEvent.KEYCODE_POUND
                    else -> -1
                }
                if (code > 0) sendKeyAction(code)
            }
            ScreenState.MENU -> { /* Menüde sayi tusu */ }
        }
    }

    private fun onCallKey() {
        if (screenState == ScreenState.HOME && dialBuffer.isNotEmpty()) {
            val number = dialBuffer.toString()
            dialBuffer.clear()
            updateDialBufferUi()
            try {
                startActivity(Intent(Intent.ACTION_DIAL).apply {
                    data = android.net.Uri.parse("tel:$number")
                })
            } catch (_: Throwable) {
            }
            return
        }
        val dialer = installedApps.firstOrNull {
            it.pkg.contains("dialer") || it.pkg.contains("telecom") || it.pkg.contains("phone")
        }
        if (dialer != null) launchAppOnVirtualScreen(dialer) else sendKeyAction(KeyEvent.KEYCODE_CALL)
    }

    private fun goHome() {
        RetroImeService.instance?.hideIme()
        setKeypadMode(KeypadMode.NORMAL)
        setScreenState(ScreenState.HOME)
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
                    AppEntry(
                        label = ri.loadLabel(pm).toString(),
                        pkg = ri.activityInfo.packageName,
                        cls = ri.activityInfo.name
                    )
                }
                .sortedBy { it.label.lowercase() }

            installedApps = list
            runOnUiThread {
                appListView.adapter = object : ArrayAdapter<String>(
                    this,
                    android.R.layout.simple_list_item_1,
                    list.map { it.label }
                ) {
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val tv = super.getView(position, convertView, parent) as TextView
                        val selected = position == appListView.checkedItemPosition
                        tv.setTextColor(Color.WHITE)
                        tv.setBackgroundColor(if (selected) Color.parseColor("#2A3B52") else Color.TRANSPARENT)
                        tv.textSize = 15f
                        tv.setPadding(dpInt(14), dpInt(9), dpInt(14), dpInt(9))
                        return tv
                    }
                }
                if (list.isNotEmpty()) {
                    appListView.setItemChecked(0, true)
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
            statusPill.visibility = if (msg == "Hazır" && screenState == ScreenState.APP) View.GONE else View.VISIBLE
        }
    }

    private fun setScreenState(state: ScreenState) {
        screenState = state
        homeOverlay.visibility = if (state == ScreenState.HOME) View.VISIBLE else View.GONE
        menuOverlay.visibility = if (state == ScreenState.MENU) View.VISIBLE else View.GONE
        statusPill.visibility = if (state == ScreenState.APP && virtualDisplayId > 0) View.GONE else View.VISIBLE
        if (state == ScreenState.HOME) updateHomeInfo()
    }

    private fun onLeftSoftKey() {
        if (screenState == ScreenState.MENU) {
            setScreenState(if (hasOpenApp) ScreenState.APP else ScreenState.HOME)
        } else {
            setScreenState(ScreenState.MENU)
        }
    }

    private fun onRightSoftKey() {
        when (screenState) {
            ScreenState.APP -> {
                if (keypadMode != KeypadMode.NORMAL) {
                    RetroImeService.instance?.hideIme()
                    setKeypadMode(KeypadMode.NORMAL)
                } else {
                    sendKeyAction(KeyEvent.KEYCODE_BACK)
                }
            }
            ScreenState.MENU -> setScreenState(ScreenState.HOME)
            ScreenState.HOME -> {
                if (dialBuffer.isNotEmpty()) {
                    dialBuffer.deleteCharAt(dialBuffer.length - 1)
                    updateDialBufferUi()
                } else {
                    openContacts()
                }
            }
        }
    }

    private fun openContacts() {
        val contacts = installedApps.firstOrNull {
            it.pkg.contains("contacts") || it.label.lowercase().contains("kişi")
        }
        if (contacts != null) launchAppOnVirtualScreen(contacts)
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
        hasOpenApp = true
        setScreenState(ScreenState.APP)
        setKeypadMode(KeypadMode.NORMAL)
        io.execute {
            try {
                if (virtualDisplayId <= 0) {
                    val surf = displaySurface ?: return@execute
                    vdW = if (textureView.width > 0) textureView.width else 1120
                    vdH = if (textureView.height > 0) textureView.height else 1040
                    virtualDisplayId = svc.createDisplay(surf, vdW, vdH, vdDpi)
                }
                Thread.sleep(100)
                svc.launchAppOnDisplay(entry.pkg, entry.cls)
                runOnUiThread { setStatus("Hazır") }
            } catch (_: Throwable) {
                setStatus("Açma hatası")
            }
        }
    }

    private fun handleDpadAction(keyCode: Int) {
        when (screenState) {
            ScreenState.MENU -> {
                val pos = appListView.checkedItemPosition.coerceAtLeast(0)
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        val next = (pos - 1).coerceAtLeast(0)
                        appListView.setItemChecked(next, true)
                        appListView.smoothScrollToPosition(next)
                        (appListView.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val next = (pos + 1).coerceAtMost((installedApps.size - 1).coerceAtLeast(0))
                        appListView.setItemChecked(next, true)
                        appListView.smoothScrollToPosition(next)
                        (appListView.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER -> {
                        if (pos in installedApps.indices) launchAppOnVirtualScreen(installedApps[pos])
                    }
                }
            }
            ScreenState.HOME -> {
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER) setScreenState(ScreenState.MENU)
            }
            ScreenState.APP -> sendKeyAction(keyCode)
        }
    }

    private fun sendKeyAction(keyCode: Int) {
        val svc = shellService ?: return
        io.execute {
            try { svc.sendKey(keyCode) } catch (_: Throwable) {}
        }
    }

    private fun handleScreenTouch(ev: MotionEvent): Boolean {
        if (screenState != ScreenState.APP || virtualDisplayId <= 0) return false
        val svc = shellService ?: return false
        val vw = textureView.width.toFloat().coerceAtLeast(1f)
        val vh = textureView.height.toFloat().coerceAtLeast(1f)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.x
                touchDownY = ev.y
                isDraggingScreen = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.y - touchDownY) > dp(10f) || abs(ev.x - touchDownX) > dp(10f)) {
                    isDraggingScreen = true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!isDraggingScreen) {
                    val tx = ev.x * vdW / vw
                    val ty = ev.y * vdH / vh
                    io.execute {
                        try { svc.sendTap(tx, ty) } catch (_: Throwable) {}
                    }
                } else {
                    val x1 = touchDownX * vdW / vw
                    val y1 = touchDownY * vdH / vh
                    val x2 = ev.x * vdW / vw
                    val y2 = ev.y * vdH / vh
                    io.execute {
                        try { svc.sendSwipe(x1, y1, x2, y2, 180) } catch (_: Throwable) {}
                    }
                }
            }
        }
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
