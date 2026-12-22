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
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class MainActivity : Activity(), TextureView.SurfaceTextureListener {

    private data class AppEntry(
        val label: String,
        val pkg: String,
        val cls: String
    )

    private enum class ScreenState { HOME, MENU, APP }

    private val io = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reqCodeShizuku = 1001

    private var shellService: IShellService? = null
    private var virtualDisplayId: Int = -1
    private var displaySurface: Surface? = null

    private lateinit var textureView: TextureView
    private lateinit var homeOverlay: RelativeLayout
    private lateinit var menuOverlay: LinearLayout
    private lateinit var appListView: ListView
    private lateinit var statusPill: TextView

    private lateinit var clockText: TextView
    private lateinit var dateText: TextView
    private lateinit var operatorText: TextView
    private lateinit var batteryText: TextView

    private var installedApps: List<AppEntry> = emptyList()
    private var screenState = ScreenState.HOME
    private var hasOpenApp = false

    private var vdW = 1120
    private var vdH = 900
    private val vdDpi = 460

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var isDraggingScreen = false

    private var vibrator: Vibrator? = null
    private var clickTrack: AudioTrack? = null
    private var slideThresholdPx = 22f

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
            .version(2)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        slideThresholdPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_MM, 2.5f, resources.displayMetrics
        )
        initHapticsAndAudio()
        buildUi()
        loadApps()
        updateHomeInfo()
        mainHandler.post(clockTicker)

        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        checkAndConnectShizuku()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(clockTicker)
        stopBuzz()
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
            ScreenState.APP -> sendKeyAction(KeyEvent.KEYCODE_BACK)
            ScreenState.MENU -> setScreenState(if (hasOpenApp) ScreenState.APP else ScreenState.HOME)
            ScreenState.HOME -> { /* Ana ekrandan cikma */ }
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

        try {
            val sr = 22050
            val count = 240
            val pcm = ShortArray(count)
            for (i in 0 until count) {
                val t = i.toDouble() / sr
                val hi = sin(2.0 * PI * 2100.0 * t) * exp(-t * 520.0)
                val body = sin(2.0 * PI * 620.0 * t) * exp(-t * 280.0)
                val s = (hi * 0.55 + body * 0.45) * 0.55
                pcm[i] = (s.coerceIn(-1.0, 1.0) * 32767.0).toInt().toShort()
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

    private fun startLowContinuousBuzz() {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                if (v.hasAmplitudeControl()) {
                    v.vibrate(
                        VibrationEffect.createWaveform(
                            longArrayOf(0, 120),
                            intArrayOf(0, 28),
                            0
                        )
                    )
                } else {
                    v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 6, 26), 0))
                }
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(longArrayOf(0, 6, 26), 0)
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopBuzz() {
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

        val logo = TextView(this).apply {
            text = "N73"
            setTextColor(Color.parseColor("#ECEEEF"))
            textSize = 21f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
            setPadding(0, dpInt(10), 0, dpInt(8))
        }
        root.addView(logo)

        val screenBezel = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#181A1E"))
                cornerRadius = dp(20f)
            }
            setPadding(dpInt(4), dpInt(4), dpInt(4), dpInt(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.08f
            ).apply {
                setMargins(dpInt(10), 0, dpInt(10), dpInt(12))
            }
        }

        val screenInner = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(17f)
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
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
            textSize = 52f
            typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
        }
        dateText = TextView(this).apply {
            text = "22 Aralık Sal"
            setTextColor(Color.parseColor("#B4BCC8"))
            textSize = 17f
            typeface = Typeface.DEFAULT
        }
        centerClock.addView(clockText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        centerClock.addView(dateText, LinearLayout.LayoutParams(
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
            text = "  MENÜ"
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

        val keypad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dpInt(10), 0, dpInt(10), dpInt(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.92f
            )
        }

        val topCluster = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.95f
            ).apply { bottomMargin = dpInt(6) }
        }

        val leftStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        leftStack.addView(makeN73Key(iconType = N73Icon.DASH, weight = 1f, pill = true, verticalParent = true) {
            onLeftSoftKey()
        })
        leftStack.addView(makeN73Key(iconType = N73Icon.CALL, weight = 1f, pill = true, verticalParent = true) {
            openDialer()
        })
        topCluster.addView(leftStack)

        val dpad = N73DpadView(this) { keyCode ->
            handleDpadAction(keyCode)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1.05f
            ).apply {
                setMargins(dpInt(4), dpInt(3), dpInt(4), dpInt(3))
            }
        }
        topCluster.addView(dpad)

        val rightStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        rightStack.addView(makeN73Key(iconType = N73Icon.DASH, weight = 1f, pill = true, verticalParent = true) {
            onRightSoftKey()
        })
        rightStack.addView(makeN73Key(iconType = N73Icon.END, weight = 1f, pill = true, verticalParent = true) {
            setScreenState(ScreenState.HOME)
        })
        topCluster.addView(rightStack)

        keypad.addView(topCluster)

        val numRows = listOf(
            listOf(Triple("1", "", KeyEvent.KEYCODE_1), Triple("2", "abc", KeyEvent.KEYCODE_2), Triple("3", "def", KeyEvent.KEYCODE_3)),
            listOf(Triple("4", "ghi", KeyEvent.KEYCODE_4), Triple("5", "jkl", KeyEvent.KEYCODE_5), Triple("6", "mno", KeyEvent.KEYCODE_6)),
            listOf(Triple("7", "pqrs", KeyEvent.KEYCODE_7), Triple("8", "tuv", KeyEvent.KEYCODE_8), Triple("9", "wxyz", KeyEvent.KEYCODE_9)),
            listOf(Triple("*", "", KeyEvent.KEYCODE_STAR), Triple("0", "+", KeyEvent.KEYCODE_0), Triple("#", "", KeyEvent.KEYCODE_POUND))
        )

        for (r in numRows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            for ((main, sub, code) in r) {
                row.addView(makeN73Key(mainLabel = main, subLabel = sub, weight = 1f) {
                    sendKeyAction(code)
                })
            }
            keypad.addView(row)
        }

        root.addView(keypad)
        setContentView(root)
        setScreenState(ScreenState.HOME)
    }

    private enum class N73Icon { NONE, DASH, CALL, END }

    private fun makeN73Key(
        mainLabel: String = "",
        subLabel: String = "",
        iconType: N73Icon = N73Icon.NONE,
        weight: Float = 1f,
        pill: Boolean = false,
        verticalParent: Boolean = false,
        onTriggered: () -> Unit
    ): View {
        return N73KeyView(this, mainLabel, subLabel, iconType, pill, onTriggered).apply {
            layoutParams = if (verticalParent) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, weight)
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            }.apply {
                setMargins(dpInt(3), dpInt(3), dpInt(3), dpInt(3))
            }
        }
    }

    private inner class N73KeyView(
        context: Context,
        private val mainLabel: String,
        private val subLabel: String,
        private val iconType: N73Icon,
        private val pill: Boolean,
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
            val radius = if (pill) min(w, h) * 0.44f else dp(12f)
            val depth = dp(4f)
            val offset = pressVisual * depth

            rect.set(dp(1f), dp(2f) + depth, w - dp(1f), h - dp(1f))
            paint.shader = null
            paint.color = Color.parseColor("#08090C")
            canvas.drawRoundRect(rect, radius, radius, paint)

            rect.set(dp(1f), dp(1f) + offset, w - dp(1f), h - depth + offset)
            val topCol = if (clicked) Color.parseColor("#181B21") else if (holding) Color.parseColor("#2A2F38") else Color.parseColor("#252930")
            val botCol = if (clicked) Color.parseColor("#121418") else Color.parseColor("#171A20")
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, topCol, botCol, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, radius, radius, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.2f)
            paint.color = if (clicked) Color.parseColor("#22262E") else if (holding) Color.parseColor("#545B68") else Color.parseColor("#3D424C")
            canvas.drawRoundRect(rect, radius, radius, paint)
            paint.style = Paint.Style.FILL

            if (!clicked) {
                paint.color = Color.parseColor("#30FFFFFF")
                paint.strokeWidth = dp(1f)
                canvas.drawLine(rect.left + radius * 0.6f, rect.top + dp(1.6f), rect.right - radius * 0.6f, rect.top + dp(1.6f), paint)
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
                    paint.textSize = dp(24f)
                    paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    val mainW = paint.measureText(mainLabel)

                    val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#A5ACB8")
                        textSize = dp(14f)
                    }
                    val subW = if (subLabel.isNotEmpty()) subPaint.measureText(subLabel) + dp(5f) else 0f
                    val totalW = mainW + subW
                    val xStart = cx - totalW / 2f
                    val baseY = cy - (paint.descent() + paint.ascent()) / 2f

                    canvas.drawText(mainLabel, xStart, baseY, paint)
                    if (subLabel.isNotEmpty()) {
                        canvas.drawText(subLabel, xStart + mainW + dp(5f), baseY + dp(1f), subPaint)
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
                    pressVisual = 0.28f
                    startLowContinuousBuzz()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (holding && !clicked) {
                        val dy = ev.y - startY
                        pressVisual = 0.28f + 0.72f * (dy / slideThresholdPx).coerceIn(0f, 1f)
                        if (dy >= slideThresholdPx) {
                            clicked = true
                            pressVisual = 1f
                            stopBuzz()
                            playDomeClick()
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
                    stopBuzz()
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
            val r = dp(18f)
            val depth = dp(5f)
            val offset = pressVisual * depth

            rect.set(dp(1f), dp(2f) + depth, w - dp(1f), h - dp(1f))
            paint.shader = null
            paint.color = Color.parseColor("#08090C")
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

            val topCol = if (clicked) Color.parseColor("#181B21") else if (holding) Color.parseColor("#2A2F38") else Color.parseColor("#252930")
            val botCol = if (clicked) Color.parseColor("#121418") else Color.parseColor("#171A20")
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, topCol, botCol, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.2f)
            paint.color = if (holding) Color.parseColor("#545B68") else Color.parseColor("#3D424C")
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL

            val cx = rect.centerX()
            val cy = rect.centerY()
            val spreadX = rect.width() * 0.34f
            val spreadY = rect.height() * 0.35f
            val tri = dp(8.5f)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(3.5f)
            paint.color = if (activeKey == KeyEvent.KEYCODE_DPAD_CENTER && holding) Color.WHITE else Color.parseColor("#9DA4B0")
            canvas.drawCircle(cx, cy, dp(16f), paint)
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
                    pressVisual = 0.28f
                    startLowContinuousBuzz()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (holding && !clicked) {
                        val dy = ev.y - startY
                        pressVisual = 0.28f + 0.72f * (dy / slideThresholdPx).coerceIn(0f, 1f)
                        if (dy >= slideThresholdPx) {
                            clicked = true
                            pressVisual = 1f
                            stopBuzz()
                            playDomeClick()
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
                    stopBuzz()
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
            ScreenState.APP -> sendKeyAction(KeyEvent.KEYCODE_BACK)
            ScreenState.MENU -> setScreenState(ScreenState.HOME)
            ScreenState.HOME -> openContacts()
        }
    }

    private fun openDialer() {
        val dialer = installedApps.firstOrNull {
            it.pkg.contains("dialer") || it.pkg.contains("telecom") || it.pkg.contains("phone")
        }
        if (dialer != null) launchAppOnVirtualScreen(dialer) else sendKeyAction(KeyEvent.KEYCODE_CALL)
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
                if (id > 0) {
                    setStatus("Hazır")
                } else {
                    setStatus(if (err.isNotEmpty()) err.take(28) else "Ekran hatası")
                }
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
        io.execute {
            try {
                if (virtualDisplayId <= 0) {
                    val surf = displaySurface ?: return@execute
                    vdW = if (textureView.width > 0) textureView.width else 1120
                    vdH = if (textureView.height > 0) textureView.height else 900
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
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                    setScreenState(ScreenState.MENU)
                }
            }
            ScreenState.APP -> sendKeyAction(keyCode)
        }
    }

    private fun sendKeyAction(keyCode: Int) {
        val svc = shellService ?: return
        io.execute {
            try {
                svc.sendKey(keyCode)
            } catch (_: Throwable) {
            }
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
                try {
                    shellService?.resizeDisplay(vdW, vdH, vdDpi)
                } catch (_: Throwable) {
                }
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
