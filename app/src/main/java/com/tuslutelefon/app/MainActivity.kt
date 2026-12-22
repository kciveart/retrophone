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
import android.graphics.drawable.Drawable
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
import android.os.SystemClock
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
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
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
        val cls: String,
        val icon: Drawable
    )

    private data class Q10KeySpec(
        val main: String,
        val alt: String = "",
        val weight: Float = 1f,
        val role: KeyRole = KeyRole.CHAR
    )

    private enum class KeyRole { CHAR, ALT, SHIFT, SYM, T9_TOGGLE, BACKSPACE, ENTER, SPACE }
    private enum class ScreenState { HOME, APP }
    private enum class KeyboardLayer { QWERTY, SYM_TR, T9 }

    // Ayri thread'ler: dokunma/touchpad asla uygulama acilisini beklemez
    private val io = Executors.newSingleThreadExecutor()
    private val touchIo = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reqCodeShizuku = 1001

    private var shellService: IShellService? = null
    private var virtualDisplayId: Int = -1
    private var displaySurface: Surface? = null

    private lateinit var topBezel: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var cursorOverlay: CursorOverlayView
    private lateinit var homeOverlay: LinearLayout
    private lateinit var appGrid: GridView
    private lateinit var clockText: TextView
    private lateinit var batteryText: TextView
    private lateinit var dialText: TextView
    private lateinit var statusPill: TextView

    private lateinit var qwertyBoard: LinearLayout
    private lateinit var symBoard: LinearLayout
    private lateinit var t9Board: LinearLayout

    private var installedApps: List<AppEntry> = emptyList()
    private var screenState = ScreenState.HOME
    private var kbLayer = KeyboardLayer.QWERTY
    private var altActive = false
    private var shiftActive = false
    private var dialBuffer = StringBuilder()

    // T9 coklu basis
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

    private var screenDownX = 0f
    private var screenDownY = 0f
    private var screenDragging = false

    private var vibrator: Vibrator? = null
    private var buzzPending: Runnable? = null
    private var clickTrack: AudioTrack? = null
    private var slideThresholdPx = 4f

    private val clockTicker = object : Runnable {
        override fun run() {
            updateHomeHeader()
            mainHandler.postDelayed(this, 15_000L)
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
            .version(4)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        // En kisik kaydirma esigi (~0.35 mm)
        slideThresholdPx = max(
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, 0.35f, resources.displayMetrics),
            4f
        )
        initHapticsAndAudio()
        buildUi()
        loadApps()
        updateHomeHeader()
        mainHandler.post(clockTicker)

        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        checkAndConnectShizuku()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(clockTicker)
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
        if (screenState == ScreenState.APP) {
            sendKeyAction(KeyEvent.KEYCODE_BACK)
        } else if (dialBuffer.isNotEmpty()) {
            dialBuffer.clear()
            updateDialUi()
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

        // Kısık analog BlackBerry mekanik tikirtisi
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
        } catch (_: Throwable) {
        }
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
            } catch (_: Throwable) {
            }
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
        } catch (_: Throwable) {
        }
        if (Build.VERSION.SDK_INT >= 26) {
            vibrateDirect(VibrationEffect.createOneShot(25L, 255))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(25L)
        }
        try {
            clickTrack?.let {
                it.stop()
                it.reloadStaticData()
                it.play()
            }
        } catch (_: Throwable) {
        }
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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // --- EN TEPE: DUZ SIYAH KAMERA/CENTIK + SOL UST ALTIN "Fuckerberg" ---
        topBezel = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setPadding(dpInt(14), dpInt(34), dpInt(14), dpInt(6))
        }
        topBezel.addView(
            GoldBrandTextView(this, "Fuckerberg"),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.BOTTOM
            )
        )
        root.addView(topBezel)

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
            topBezel.setPadding(dpInt(14), safeTop + dpInt(4), dpInt(14), dpInt(6))
            insets
        }

        // --- Q10 EKRAN ALANI (Renk filtresiz, buyuk, kareye yakin) ---
        val screenFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#16181C"))
                cornerRadius = dp(12f)
            }
            setPadding(dpInt(2), dpInt(2), dpInt(2), dpInt(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.48f
            ).apply {
                setMargins(dpInt(6), 0, dpInt(6), 0)
            }
        }

        val screenInner = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(10f)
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

        // Q10 OS10 Tarzi Ikonlu Ana Ekran (Renk filtresiz)
        homeOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#14171D"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val statusBar = RelativeLayout(this).apply {
            setPadding(dpInt(12), dpInt(6), dpInt(12), dpInt(4))
        }
        clockText = TextView(this).apply {
            text = "12:00"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        }
        statusBar.addView(
            clockText,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { addRule(RelativeLayout.CENTER_IN_PARENT) }
        )
        batteryText = TextView(this).apply {
            text = "--%"
            setTextColor(Color.parseColor("#C7CDD6"))
            textSize = 11.5f
        }
        statusBar.addView(
            batteryText,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { addRule(RelativeLayout.ALIGN_PARENT_END) }
        )
        homeOverlay.addView(statusBar)

        dialText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#E5C45B"))
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, dpInt(2), 0, dpInt(4))
        }
        homeOverlay.addView(dialText)

        appGrid = GridView(this).apply {
            numColumns = 4
            verticalSpacing = dpInt(6)
            horizontalSpacing = dpInt(4)
            setPadding(dpInt(6), dpInt(2), dpInt(6), dpInt(4))
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setOnItemClickListener { _, _, position, _ ->
                if (position in installedApps.indices) {
                    launchAppOnVirtualScreen(installedApps[position])
                }
            }
        }
        homeOverlay.addView(appGrid)

        // Q10 alt dock cubugu: Telefon | nokta gostergesi | Kamera
        val dock = RelativeLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F13"))
            setPadding(dpInt(18), dpInt(6), dpInt(18), dpInt(7))
        }
        val phoneBtn = TextView(this).apply {
            text = "☎"
            setTextColor(Color.parseColor("#E2E6EC"))
            textSize = 19f
            setOnClickListener { openDialerOrCall() }
        }
        dock.addView(
            phoneBtn,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_START)
                addRule(RelativeLayout.CENTER_VERTICAL)
            }
        )
        val dotHint = TextView(this).apply {
            text = "•  ○"
            setTextColor(Color.parseColor("#9DA4B0"))
            textSize = 11f
        }
        dock.addView(
            dotHint,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { addRule(RelativeLayout.CENTER_IN_PARENT) }
        )
        val camBtn = TextView(this).apply {
            text = "◎"
            setTextColor(Color.parseColor("#E2E6EC"))
            textSize = 19f
            setOnClickListener { openCamera() }
        }
        dock.addView(
            camBtn,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_END)
                addRule(RelativeLayout.CENTER_VERTICAL)
            }
        )
        homeOverlay.addView(dock)
        screenInner.addView(homeOverlay)

        // Mouse imleci katmani (touchpad'e basili tutunca gorunur)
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
            textSize = 10f
            setPadding(dpInt(7), dpInt(2), dpInt(7), dpInt(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#A8000000"))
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

        screenFrame.addView(screenInner)
        root.addView(screenFrame)

        // --- Q10 ORTA SERIT: GERI | SESSIZ OPTIK TOUCHPAD | ANA ---
        val padStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0A0B0E"))
            setPadding(dpInt(6), dpInt(6), dpInt(6), dpInt(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dpInt(68)
            )
        }

        val backBtn = Q10ActionChip(this, "◄", "Geri") {
            if (screenState == ScreenState.APP) sendKeyAction(KeyEvent.KEYCODE_BACK)
            else if (dialBuffer.isNotEmpty()) {
                dialBuffer.deleteCharAt(dialBuffer.length - 1)
                updateDialUi()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.72f)
                .apply { marginEnd = dpInt(6) }
        }
        padStrip.addView(backBtn)

        val touchpad = OpticalTouchpadView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2.56f)
        }
        padStrip.addView(touchpad)

        val homeBtn = Q10ActionChip(this, "⌂", "Ana") {
            RetroImeService.instance?.hideIme()
            setScreenState(ScreenState.HOME)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.72f)
                .apply { marginStart = dpInt(6) }
        }
        padStrip.addView(homeBtn)
        root.addView(padStrip)

        // --- BLACKBERRY Q10 4 SATIRLI FIZIKSEL KLAVYE ---
        val kbHolder = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#07080A"))
            setPadding(dpInt(4), dpInt(2), dpInt(4), dpInt(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.48f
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
        root.addView(kbHolder)

        setContentView(root)
        setScreenState(ScreenState.HOME)
    }

    private fun makeFretLine(): View = View(this).apply {
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(
                Color.parseColor("#2B2F36"),
                Color.parseColor("#9DA5B2"),
                Color.parseColor("#C7CDD6"),
                Color.parseColor("#9DA5B2"),
                Color.parseColor("#2B2F36")
            )
        )
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dpInt(2)
        ).apply {
            setMargins(dpInt(2), dpInt(1), dpInt(2), dpInt(1))
        }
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
                Q10KeySpec("⌫", "", 1f, KeyRole.BACKSPACE)
            ),
            listOf(
                Q10KeySpec("alt", "", 1f, KeyRole.ALT),
                Q10KeySpec("Z", "7"), Q10KeySpec("X", "8"), Q10KeySpec("C", "9"),
                Q10KeySpec("V", "?"), Q10KeySpec("B", "!"), Q10KeySpec("N", "₺"),
                Q10KeySpec("M", "."), Q10KeySpec(",", ","),
                Q10KeySpec("↵", "", 1f, KeyRole.ENTER)
            ),
            listOf(
                Q10KeySpec("⇧", "", 1.1f, KeyRole.SHIFT),
                Q10KeySpec("0", "🎤", 1.1f, KeyRole.CHAR),
                Q10KeySpec("␣", "", 3.6f, KeyRole.SPACE),
                Q10KeySpec("sym", "", 1.25f, KeyRole.SYM),
                Q10KeySpec("T9", "", 1.15f, KeyRole.T9_TOGGLE)
            )
        )
        rows.forEachIndexed { idx, specs ->
            board.addView(makeFretLine())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, if (idx == 3) 0.92f else 1.05f
                )
            }
            for (s in specs) {
                row.addView(Q10KeyView(this, s) { handleQ10Key(s) }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, s.weight
                    ).apply { setMargins(dpInt(1), dpInt(1), dpInt(1), dpInt(1)) }
                })
            }
            board.addView(row)
        }
        return board
    }

    private fun buildQ10SymTrBoard(): LinearLayout {
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0").map { Q10KeySpec(it) },
            listOf("ğ", "ü", "ş", "ı", "ö", "ç", "@", "#", "₺", "⌫").map {
                Q10KeySpec(it, "", 1f, if (it == "⌫") KeyRole.BACKSPACE else KeyRole.CHAR)
            },
            listOf("(", ")", "-", "_", "/", ":", ";", "!", "?", "↵").map {
                Q10KeySpec(it, "", 1f, if (it == "↵") KeyRole.ENTER else KeyRole.CHAR)
            },
            listOf(
                Q10KeySpec("⇧", "", 1.1f, KeyRole.SHIFT),
                Q10KeySpec("+", "", 1.0f, KeyRole.CHAR),
                Q10KeySpec("␣", "", 3.5f, KeyRole.SPACE),
                Q10KeySpec("ABC", "", 1.35f, KeyRole.SYM),
                Q10KeySpec("T9", "", 1.15f, KeyRole.T9_TOGGLE)
            )
        )
        rows.forEachIndexed { idx, specs ->
            board.addView(makeFretLine())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, if (idx == 3) 0.92f else 1.05f
                )
            }
            for (s in specs) {
                row.addView(Q10KeyView(this, s) { handleQ10Key(s) }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, s.weight
                    ).apply { setMargins(dpInt(1), dpInt(1), dpInt(1), dpInt(1)) }
                })
            }
            board.addView(row)
        }
        return board
    }

    private fun buildQ10T9Board(): LinearLayout {
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(
            listOf(Q10KeySpec("1", ".,?!"), Q10KeySpec("2", "abcç"), Q10KeySpec("3", "def")),
            listOf(Q10KeySpec("4", "ghiığ"), Q10KeySpec("5", "jkl"), Q10KeySpec("6", "mnoö")),
            listOf(Q10KeySpec("7", "pqrsş"), Q10KeySpec("8", "tuvü"), Q10KeySpec("9", "wxyz")),
            listOf(
                Q10KeySpec("⇧", "", 1f, KeyRole.SHIFT),
                Q10KeySpec("0", "␣"),
                Q10KeySpec("⌫", "", 0.8f, KeyRole.BACKSPACE),
                Q10KeySpec("Q10", "", 0.9f, KeyRole.T9_TOGGLE),
                Q10KeySpec("↵", "", 0.8f, KeyRole.ENTER)
            )
        )
        rows.forEach { specs ->
            board.addView(makeFretLine())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            for (s in specs) {
                row.addView(Q10KeyView(this, s) { handleT9Key(s) }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, s.weight
                    ).apply { setMargins(dpInt(1), dpInt(1), dpInt(1), dpInt(1)) }
                })
            }
            board.addView(row)
        }
        return board
    }

    private fun handleQ10Key(s: Q10KeySpec) {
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
            KeyRole.SPACE -> commitOrDial(" ")
            KeyRole.BACKSPACE -> deleteText()
            KeyRole.ENTER -> enterText()
            KeyRole.CHAR -> {
                val raw = if (altActive && s.alt.isNotEmpty()) {
                    altActive = false
                    s.alt
                } else {
                    s.main
                }
                val out = if (raw.length == 1 && raw[0].isLetter()) {
                    if (shiftActive) {
                        shiftActive = false
                        raw.uppercase(Locale("tr"))
                    } else raw.lowercase(Locale("tr"))
                } else raw
                commitOrDial(out)
            }
        }
    }

    private fun handleT9Key(s: Q10KeySpec) {
        when (s.role) {
            KeyRole.SHIFT -> shiftActive = !shiftActive
            KeyRole.BACKSPACE -> {
                lastT9Key = '\u0000'
                deleteText()
            }
            KeyRole.ENTER -> {
                lastT9Key = '\u0000'
                enterText()
            }
            KeyRole.T9_TOGGLE -> {
                kbLayer = KeyboardLayer.QWERTY
                updateKeyboardLayer()
            }
            else -> {
                val d = s.main.firstOrNull() ?: return
                if (screenState == ScreenState.HOME && d.isDigit()) {
                    dialBuffer.append(d)
                    updateDialUi()
                    return
                }
                val chars = t9Map[d] ?: return
                val now = System.currentTimeMillis()
                if (d == lastT9Key && now - lastT9Time < 800L) {
                    lastT9Index = (lastT9Index + 1) % chars.length
                    deleteText()
                } else {
                    lastT9Key = d
                    lastT9Index = 0
                }
                lastT9Time = now
                val raw = chars[lastT9Index].toString()
                val out = if (shiftActive && raw[0].isLetter()) raw.uppercase(Locale("tr")) else raw
                commitOrDial(out)
            }
        }
    }

    private fun updateKeyboardLayer() {
        qwertyBoard.visibility = if (kbLayer == KeyboardLayer.QWERTY) View.VISIBLE else View.GONE
        symBoard.visibility = if (kbLayer == KeyboardLayer.SYM_TR) View.VISIBLE else View.GONE
        t9Board.visibility = if (kbLayer == KeyboardLayer.T9) View.VISIBLE else View.GONE
    }

    private fun commitOrDial(text: String) {
        if (screenState == ScreenState.HOME) {
            if (text.length == 1 && (text[0].isDigit() || text[0] in "*#+")) {
                dialBuffer.append(text)
                updateDialUi()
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

    private fun deleteText() {
        if (screenState == ScreenState.HOME) {
            if (dialBuffer.isNotEmpty()) {
                dialBuffer.deleteCharAt(dialBuffer.length - 1)
                updateDialUi()
            }
            return
        }
        val ime = RetroImeService.instance
        if (ime != null && ime.deleteChar()) return
        sendKeyAction(KeyEvent.KEYCODE_DEL)
    }

    private fun enterText() {
        if (screenState == ScreenState.HOME) {
            openDialerOrCall()
            return
        }
        val ime = RetroImeService.instance
        if (ime != null && ime.sendEnter()) return
        sendKeyAction(KeyEvent.KEYCODE_ENTER)
    }

    // --- ALTIN MARKA ---
    private inner class GoldBrandTextView(context: Context, private val label: String) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(18.5f)
            typeface = Typeface.create("serif", Typeface.BOLD_ITALIC)
            letterSpacing = 0.05f
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension((p.measureText(label) + dp(6f)).toInt(), (p.fontSpacing + dp(2f)).toInt())
        }

        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat()
            p.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(Color.parseColor("#FFF0A8"), Color.parseColor("#D4AF37"), Color.parseColor("#8C6712")),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawText(label, dp(1f), h / 2f - (p.descent() + p.ascent()) / 2f, p)
        }
    }

    // --- SESSIZ OPTIK TOUCHPAD + BASILI TUTUNCA MOUSE IMLECI ---
    private inner class OpticalTouchpadView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var downTime = 0L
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
                if (inCursorMode) Color.parseColor("#2B313C") else Color.parseColor("#1B1E25"),
                if (inCursorMode) Color.parseColor("#1A1F28") else Color.parseColor("#101216"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null

            // Ince optik doku noktalari
            paint.color = Color.parseColor("#1EFFFFFF")
            val step = dp(10f)
            var y = rect.top + dp(10f)
            while (y < rect.bottom - dp(8f)) {
                var x = rect.left + dp(14f)
                while (x < rect.right - dp(12f)) {
                    canvas.drawCircle(x, y, dp(0.75f), paint)
                    x += step
                }
                y += step
            }

            // Kenarlik
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.2f)
            paint.color = if (inCursorMode) Color.parseColor("#D4AF37") else Color.parseColor("#474E5A")
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL

            // Ortada cok ince yatay odak cizgisi
            paint.color = Color.parseColor("#55FFFFFF")
            canvas.drawRoundRect(
                RectF(w / 2f - dp(14f), h / 2f - dp(1f), w / 2f + dp(14f), h / 2f + dp(1f)),
                dp(1f), dp(1f), paint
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
                    downTime = SystemClock.uptimeMillis()
                    inCursorMode = false
                    inScrollMode = false
                    mainHandler.postDelayed(enterCursorRunnable, 260L)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - lastX
                    val dy = ev.y - lastY
                    lastX = ev.x
                    lastY = ev.y

                    if (inCursorMode) {
                        // Mouse imleci modu: EKRAN KAYMAZ, sadece imlec hareket eder
                        cursorOverlay.moveBy(dx * 2.3f, dy * 2.3f)
                    } else if (!inScrollMode && hypot(ev.x - downX, ev.y - downY) > dp(4f)) {
                        // Scroll modu: gercek zamanli yag gibi kaydirma
                        mainHandler.removeCallbacks(enterCursorRunnable)
                        inScrollMode = true
                        if (screenState == ScreenState.APP && virtualDisplayId > 0) {
                            virtualScrollX = vdW * 0.5f
                            virtualScrollY = vdH * 0.5f
                            streamTouch(MotionEvent.ACTION_DOWN, virtualScrollX, virtualScrollY)
                        }
                    } else if (inScrollMode && screenState == ScreenState.APP && virtualDisplayId > 0) {
                        // Dogal touchpad kaydirma (yukari itince sayfa asagi gider)
                        virtualScrollX = (virtualScrollX + dx * 2.4f).coerceIn(8f, vdW - 8f)
                        virtualScrollY = (virtualScrollY + dy * 2.8f).coerceIn(8f, vdH - 8f)
                        streamTouch(MotionEvent.ACTION_MOVE, virtualScrollX, virtualScrollY)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(enterCursorRunnable)
                    if (inCursorMode) {
                        // Mouse birakildigi noktaya TIKLAR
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
            setShadowLayer(dp(2f), 0f, dp(1f), Color.BLACK)
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D4AF37")
            style = Paint.Style.STROKE
            strokeWidth = dp(2.2f)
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
            rippleAlpha = 230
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
            val s = dp(16f)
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

    private inner class Q10ActionChip(
        context: Context,
        private val icon: String,
        private val sub: String,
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
                if (clicked) Color.parseColor("#181B22") else Color.parseColor("#242830"),
                Color.parseColor("#121418"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, dp(9f), dp(9f), paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1f)
            paint.color = if (holding) Color.parseColor("#6A7382") else Color.parseColor("#3D434F")
            canvas.drawRoundRect(rect, dp(9f), dp(9f), paint)
            paint.style = Paint.Style.FILL

            paint.color = Color.WHITE
            paint.textSize = dp(15f)
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(icon, w / 2f, h * 0.46f + off, paint)
            paint.color = Color.parseColor("#9DA4B0")
            paint.textSize = dp(9.5f)
            canvas.drawText(sub, w / 2f, h * 0.78f + off, paint)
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

    // --- BLACKBERRY Q10 SEKILLI TUS (EN KISIK KAYDIRMA + TITRESIM + MEKANIK TIKIRTI) ---
    private inner class Q10KeyView(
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
            val depth = dp(3f)
            val off = pressVisual * depth

            rect.set(dp(0.5f), dp(1.5f) + depth, w - dp(0.5f), h - dp(0.5f))
            paint.shader = null
            paint.color = Color.parseColor("#040507")
            canvas.drawRoundRect(rect, r, r, paint)

            rect.set(dp(0.5f), dp(0.5f) + off, w - dp(0.5f), h - depth + off)
            val isToggleOn = (spec.role == KeyRole.ALT && altActive) ||
                (spec.role == KeyRole.SHIFT && shiftActive)
            val topCol = when {
                clicked -> Color.parseColor("#111318")
                isToggleOn -> Color.parseColor("#3B3420")
                holding -> Color.parseColor("#282D37")
                else -> Color.parseColor("#1F232A")
            }
            val botCol = when {
                clicked -> Color.parseColor("#0A0C0F")
                isToggleOn -> Color.parseColor("#262010")
                else -> Color.parseColor("#0E1014")
            }
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, topCol, botCol, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(0.9f)
            paint.color = when {
                isToggleOn -> Color.parseColor("#D4AF37")
                holding -> Color.parseColor("#6A7384")
                else -> Color.parseColor("#353A44")
            }
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL

            if (spec.role == KeyRole.SPACE) {
                paint.color = Color.parseColor("#C2C7D0")
                val bw = w * 0.28f
                canvas.drawRoundRect(
                    RectF(rect.centerX() - bw / 2f, rect.centerY() - dp(1.5f), rect.centerX() + bw / 2f, rect.centerY() + dp(1.5f)),
                    dp(1.5f), dp(1.5f), paint
                )
                return
            }

            if (spec.alt.isNotEmpty() && kbLayer == KeyboardLayer.QWERTY) {
                // Q10 sol ust alt karakter (# 1 2 3...)
                paint.color = Color.parseColor("#8D96A4")
                paint.textSize = dp(9.5f)
                paint.typeface = Typeface.DEFAULT_BOLD
                paint.textAlign = Paint.Align.LEFT
                canvas.drawText(spec.alt, rect.left + dp(4f), rect.top + dp(12f), paint)

                paint.color = Color.WHITE
                paint.textSize = dp(17f)
                paint.textAlign = Paint.Align.RIGHT
                canvas.drawText(spec.main, rect.right - dp(4.5f), rect.bottom - dp(7f), paint)
            } else {
                // T9 / sym / ozel tuslar
                paint.color = if (spec.role == KeyRole.CHAR) Color.WHITE else Color.parseColor("#DCE1E9")
                paint.textSize = if (spec.main.length > 2) dp(11.5f) else dp(16.5f)
                paint.typeface = Typeface.DEFAULT_BOLD
                paint.textAlign = Paint.Align.CENTER
                if (spec.alt.isNotEmpty()) {
                    canvas.drawText(spec.main, rect.centerX(), rect.centerY() - dp(2f), paint)
                    paint.color = Color.parseColor("#8D96A4")
                    paint.textSize = dp(9.5f)
                    canvas.drawText(spec.alt, rect.centerX(), rect.centerY() + dp(12f), paint)
                } else {
                    val baseY = rect.centerY() - (paint.descent() + paint.ascent()) / 2f
                    canvas.drawText(spec.main, rect.centerX(), baseY, paint)
                }
            }
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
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
        if (screenState == ScreenState.HOME) {
            // Ana ekranda imlecle ikonlara tiklama
            val pos = appGrid.pointToPosition(vx.toInt(), (vy - appGrid.top).toInt())
            if (pos in installedApps.indices) {
                launchAppOnVirtualScreen(installedApps[pos])
            }
            return
        }
        val svc = shellService ?: return
        val vw = textureView.width.toFloat().coerceAtLeast(1f)
        val vh = textureView.height.toFloat().coerceAtLeast(1f)
        val tx = (vx * vdW / vw).coerceIn(0f, vdW.toFloat())
        val ty = (vy * vdH / vh).coerceIn(0f, vdH.toFloat())
        touchIo.execute {
            try { svc.sendTap(tx, ty) } catch (_: Throwable) {}
        }
    }

    private fun updateHomeHeader() {
        clockText.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        batteryText.text = if (pct in 0..100) "$pct%" else "--%"
    }

    private fun updateDialUi() {
        if (dialBuffer.isEmpty()) {
            dialText.visibility = View.GONE
            dialText.text = ""
        } else {
            dialText.visibility = View.VISIBLE
            dialText.text = dialBuffer.toString()
        }
    }

    private fun openDialerOrCall() {
        if (dialBuffer.isNotEmpty()) {
            val num = dialBuffer.toString()
            dialBuffer.clear()
            updateDialUi()
            try {
                startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num")))
            } catch (_: Throwable) {}
            return
        }
        val dialer = installedApps.firstOrNull {
            it.pkg.contains("dialer") || it.pkg.contains("telecom") || it.pkg.contains("phone")
        }
        if (dialer != null) launchAppOnVirtualScreen(dialer) else sendKeyAction(KeyEvent.KEYCODE_CALL)
    }

    private fun openCamera() {
        val cam = installedApps.firstOrNull {
            it.pkg.contains("camera") || it.label.lowercase().contains("kamera")
        }
        if (cam != null) launchAppOnVirtualScreen(cam)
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
                        cls = ri.activityInfo.name,
                        icon = ri.loadIcon(pm)
                    )
                }
                .sortedBy { it.label.lowercase() }

            installedApps = list
            runOnUiThread {
                appGrid.adapter = object : BaseAdapter() {
                    override fun getCount(): Int = list.size
                    override fun getItem(pos: Int): Any = list[pos]
                    override fun getItemId(pos: Int): Long = pos.toLong()
                    override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
                        val item = list[pos]
                        val cell = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER
                            setPadding(dpInt(4), dpInt(4), dpInt(4), dpInt(4))
                        }
                        val iv = ImageView(this@MainActivity).apply {
                            setImageDrawable(item.icon)
                            layoutParams = LinearLayout.LayoutParams(dpInt(42), dpInt(42))
                        }
                        val tv = TextView(this@MainActivity).apply {
                            text = item.label
                            setTextColor(Color.WHITE)
                            textSize = 10.5f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            gravity = Gravity.CENTER
                            setPadding(0, dpInt(2), 0, 0)
                        }
                        cell.addView(iv)
                        cell.addView(tv)
                        return cell
                    }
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
        statusPill.visibility = if (state == ScreenState.APP && virtualDisplayId > 0) View.GONE else View.VISIBLE
        if (state == ScreenState.HOME) updateHomeHeader()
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
        if (screenState != ScreenState.APP || virtualDisplayId <= 0) return false
        val vw = textureView.width.toFloat().coerceAtLeast(1f)
        val vh = textureView.height.toFloat().coerceAtLeast(1f)
        val tx = (ev.x * vdW / vw).coerceIn(0f, vdW.toFloat())
        val ty = (ev.y * vdH / vh).coerceIn(0f, vdH.toFloat())

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                screenDownX = ev.x
                screenDownY = ev.y
                screenDragging = false
                streamTouch(MotionEvent.ACTION_DOWN, tx, ty)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.y - screenDownY) > dp(4f) || abs(ev.x - screenDownX) > dp(4f)) {
                    screenDragging = true
                }
                streamTouch(MotionEvent.ACTION_MOVE, tx, ty)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                streamTouch(ev.actionMasked, tx, ty)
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
