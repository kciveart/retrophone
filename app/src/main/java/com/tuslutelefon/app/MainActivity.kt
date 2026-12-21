package com.tuslutelefon.app

import android.app.Activity
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : Activity(), TextureView.SurfaceTextureListener {

    private data class AppEntry(
        val label: String,
        val pkg: String,
        val cls: String,
        val forcePortraitZoom: Boolean
    )

    private val io = Executors.newSingleThreadExecutor()
    private val reqCodeShizuku = 1001

    private var shellService: IShellService? = null
    private var virtualDisplayId: Int = -1
    private var displaySurface: Surface? = null

    private lateinit var textureView: TextureView
    private lateinit var menuOverlay: LinearLayout
    private lateinit var appListView: ListView
    private lateinit var statusPill: TextView

    private var installedApps: List<AppEntry> = emptyList()
    private var menuVisible = true

    // Ekran / Zoom durumu (otomatik degisir)
    private var isPortraitZoomMode = false
    private var vdW = 1200
    private var vdH = 888
    private var vdDpi = 500
    private var panY = 0f

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var lastMoveY = 0f
    private var isDragging = false

    private val portraitKeywords = listOf(
        "instagram", "tiktok", "musically", "twitter", "snapchat",
        "pinterest", "reddit", "youtube", "threads", "bank", "garanti",
        "akbank", "isbank", "yapikredi", "ziraat", "qnb", "enpara", "papara"
    )

    private val binderListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { checkAndConnectShizuku() }
    }

    private val permListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == reqCodeShizuku) {
            runOnUiThread {
                if (result == PackageManager.PERMISSION_GRANTED) {
                    bindShizukuService()
                } else {
                    setStatus("Shizuku izni reddedildi")
                }
            }
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            shellService = IShellService.Stub.asInterface(service)
            setStatus("Hazır • MENÜ")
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
            .version(1)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadApps()

        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        checkAndConnectShizuku()
    }

    override fun onDestroy() {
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

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun roundedBg(fill: Int, stroke: Int = Color.parseColor("#3A404A"), radiusDp: Int = 14): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), stroke)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0E1013"))
        }

        // --- UST 1/3 SANAL EKRAN ---
        val screenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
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
        screenContainer.addView(textureView)

        // Dahili Retro Uygulama Menusu
        menuOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A1A0E"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val header = TextView(this).apply {
            text = "  UYGULAMALAR"
            setTextColor(Color.parseColor("#9CFF9A"))
            setBackgroundColor(Color.parseColor("#13301A"))
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        menuOverlay.addView(header)

        appListView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setBackgroundColor(Color.parseColor("#0A1A0E"))
            choiceMode = ListView.CHOICE_MODE_SINGLE
            setOnItemClickListener { _, _, position, _ ->
                if (position in installedApps.indices) {
                    launchAppAuto(installedApps[position])
                }
            }
        }
        menuOverlay.addView(appListView)
        screenContainer.addView(menuOverlay)

        // Kucuk durum gostergesi
        statusPill = TextView(this).apply {
            text = "Shizuku bekleniyor"
            setTextColor(Color.parseColor("#E6FFE6"))
            textSize = 10f
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = roundedBg(Color.parseColor("#B0102514"), Color.parseColor("#44804B"), 8)
            setOnClickListener { checkAndConnectShizuku() }
        }
        screenContainer.addView(
            statusPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                setMargins(dp(6), dp(6), dp(6), dp(6))
            }
        )

        root.addView(screenContainer)

        // Ince ayirici cizgi
        root.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#2B3038"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2))
        })

        // --- ALT 2/3 TUS TAKIMI ---
        val keypad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#16191F"))
            setPadding(dp(12), dp(10), dp(12), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f
            )
        }

        // Ust kontrol satiri
        val softRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.9f
            )
        }
        softRow.addView(makeKey("MENÜ", Color.parseColor("#262C36"), Color.WHITE, 13f) {
            toggleMenu()
        })
        softRow.addView(makeKey("ARA", Color.parseColor("#165B33"), Color.WHITE, 13f) {
            val dialer = installedApps.firstOrNull {
                it.pkg.contains("dialer") || it.pkg.contains("telecom") || it.pkg.contains("contacts")
            }
            if (dialer != null) launchAppAuto(dialer) else sendKeyAction(KeyEvent.KEYCODE_CALL)
        })
        softRow.addView(makeKey("GERİ", Color.parseColor("#262C36"), Color.WHITE, 13f) {
            if (menuVisible) {
                if (virtualDisplayId > 0) setMenuVisible(false)
            } else {
                sendKeyAction(KeyEvent.KEYCODE_BACK)
            }
        })
        softRow.addView(makeKey("ANA", Color.parseColor("#7A1E22"), Color.WHITE, 13f) {
            setMenuVisible(true)
        })
        keypad.addView(softRow)

        // D-PAD bolumu
        val dpadRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 2.2f
            ).apply { topMargin = dp(8); bottomMargin = dp(8) }
        }

        dpadRow.addView(makeKey("◄", Color.parseColor("#232832"), Color.WHITE, 22f, 1f) {
            handleDpad(KeyEvent.KEYCODE_DPAD_LEFT)
        })

        val midCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.35f)
        }
        midCol.addView(makeKey("▲", Color.parseColor("#232832"), Color.WHITE, 20f, 1f) {
            handleDpad(KeyEvent.KEYCODE_DPAD_UP)
        })
        midCol.addView(makeKey("OK", Color.parseColor("#2F5A88"), Color.WHITE, 18f, 1.15f) {
            handleOk()
        })
        midCol.addView(makeKey("▼", Color.parseColor("#232832"), Color.WHITE, 20f, 1f) {
            handleDpad(KeyEvent.KEYCODE_DPAD_DOWN)
        })
        dpadRow.addView(midCol)

        dpadRow.addView(makeKey("►", Color.parseColor("#232832"), Color.WHITE, 22f, 1f) {
            handleDpad(KeyEvent.KEYCODE_DPAD_RIGHT)
        })
        keypad.addView(dpadRow)

        // 0-9 / * / #
        val rows = listOf(
            listOf("1" to KeyEvent.KEYCODE_1, "2 ABC" to KeyEvent.KEYCODE_2, "3 DEF" to KeyEvent.KEYCODE_3),
            listOf("4 GHI" to KeyEvent.KEYCODE_4, "5 JKL" to KeyEvent.KEYCODE_5, "6 MNO" to KeyEvent.KEYCODE_6),
            listOf("7 PQRS" to KeyEvent.KEYCODE_7, "8 TUV" to KeyEvent.KEYCODE_8, "9 WXYZ" to KeyEvent.KEYCODE_9),
            listOf("*" to KeyEvent.KEYCODE_STAR, "0 +" to KeyEvent.KEYCODE_0, "#" to KeyEvent.KEYCODE_POUND)
        )

        for (r in rows) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f
                )
            }
            for ((label, code) in r) {
                val btn = makeKey(label, Color.parseColor("#20242D"), Color.WHITE, 15f) {
                    sendKeyAction(code)
                }
                if (code == KeyEvent.KEYCODE_STAR) {
                    btn.setOnLongClickListener {
                        btn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        toggleZoomMode()
                        true
                    }
                }
                rowLayout.addView(btn)
            }
            keypad.addView(rowLayout)
        }

        root.addView(keypad)
        setContentView(root)
    }

    private fun makeKey(
        label: String,
        bgColor: Int,
        textColor: Int,
        sizeSp: Float,
        weight: Float = 1f,
        onClick: () -> Unit
    ): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(textColor)
            textSize = sizeSp
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(bgColor)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                weight
            ).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun loadApps() {
        io.execute {
            val pm = packageManager
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            }
            val list = pm.queryIntentActivities(intent, 0)
                .filter { it.activityInfo.packageName != packageName }
                .map { ri ->
                    val ai = ri.activityInfo
                    val pkg = ai.packageName
                    val lower = pkg.lowercase()
                    val fixedPortrait = ai.screenOrientation in listOf(
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
                        ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
                        ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
                        ActivityInfo.SCREEN_ORIENTATION_LOCKED
                    )
                    val isFeedApp = portraitKeywords.any { lower.contains(it) }
                    AppEntry(
                        label = ri.loadLabel(pm).toString(),
                        pkg = pkg,
                        cls = ai.name,
                        forcePortraitZoom = fixedPortrait || isFeedApp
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
                        tv.setTextColor(Color.parseColor("#B6FFB3"))
                        tv.textSize = 15f
                        tv.typeface = Typeface.MONOSPACE
                        tv.setPadding(dp(12), dp(8), dp(12), dp(8))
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
                setStatus("İzin veriliyor...")
                Shizuku.requestPermission(reqCodeShizuku)
            }
        } catch (t: Throwable) {
            setStatus("Shizuku yok")
        }
    }

    private fun bindShizukuService() {
        try {
            setStatus("Bağlanıyor...")
            Shizuku.bindUserService(userServiceArgs, serviceConn)
        } catch (t: Throwable) {
            setStatus("Bağlantı hatası")
        }
    }

    private fun setStatus(msg: String) {
        runOnUiThread { statusPill.text = msg }
    }

    private fun setMenuVisible(show: Boolean) {
        menuVisible = show
        menuOverlay.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun toggleMenu() {
        if (!menuVisible) {
            setMenuVisible(true)
        } else if (virtualDisplayId > 0) {
            setMenuVisible(false)
        }
    }

    private fun ensureVirtualDisplay() {
        val svc = shellService ?: return
        val surf = displaySurface ?: return
        if (textureView.width == 0 || textureView.height == 0) return

        applyModeDimensions(isPortraitZoomMode)
        io.execute {
            val id = try {
                svc.createDisplay(surf, vdW, vdH, vdDpi)
            } catch (_: Throwable) {
                -1
            }
            virtualDisplayId = id
            val err = try { svc.lastError } catch (_: Throwable) { "" }
            runOnUiThread {
                applyTransformMatrix()
                if (id > 0) {
                    setStatus("Hazır (#$id)")
                } else {
                    setStatus(if (err.isNotEmpty()) err.take(36) else "Ekran açılamadı")
                }
            }
        }
    }

    private fun applyModeDimensions(portraitZoom: Boolean) {
        isPortraitZoomMode = portraitZoom
        panY = 0f
        if (portraitZoom) {
            vdW = 1080
            vdH = 1920
            vdDpi = 480
        } else {
            vdW = if (textureView.width > 0) textureView.width else 1200
            vdH = if (textureView.height > 0) textureView.height else 888
            vdDpi = 500
        }
    }

    private fun applyTransformMatrix() {
        val vw = textureView.width.toFloat()
        val vh = textureView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        val m = Matrix()
        if (isPortraitZoomMode) {
            val targetH = vw * vdH.toFloat() / vdW.toFloat()
            val maxPan = (targetH - vh).coerceAtLeast(0f)
            panY = panY.coerceIn(0f, maxPan)
            m.setScale(1f, targetH / vh)
            m.postTranslate(0f, -panY)
        } else {
            panY = 0f
        }
        textureView.setTransform(m)
    }

    private fun toggleZoomMode() {
        applyModeDimensions(!isPortraitZoomMode)
        val svc = shellService ?: return
        io.execute {
            try {
                svc.resizeDisplay(vdW, vdH, vdDpi)
            } catch (_: Throwable) {
            }
            runOnUiThread {
                applyTransformMatrix()
                setStatus(if (isPortraitZoomMode) "Zoom Modu" else "Sığdır Modu")
            }
        }
    }

    private fun launchAppAuto(entry: AppEntry) {
        val svc = shellService
        if (svc == null) {
            checkAndConnectShizuku()
            return
        }
        setMenuVisible(false)
        val needsSwitch = (entry.forcePortraitZoom != isPortraitZoomMode) || (virtualDisplayId <= 0)
        if (entry.forcePortraitZoom != isPortraitZoomMode) {
            applyModeDimensions(entry.forcePortraitZoom)
        }
        io.execute {
            try {
                if (virtualDisplayId <= 0) {
                    val surf = displaySurface ?: return@execute
                    virtualDisplayId = svc.createDisplay(surf, vdW, vdH, vdDpi)
                } else if (needsSwitch) {
                    svc.resizeDisplay(vdW, vdH, vdDpi)
                }
                Thread.sleep(150)
                svc.launchAppOnDisplay(entry.pkg, entry.cls)
                runOnUiThread {
                    applyTransformMatrix()
                    setStatus(if (isPortraitZoomMode) "Zoom • ${entry.label.take(12)}" else entry.label.take(16))
                }
            } catch (t: Throwable) {
                setStatus("Açma hatası")
            }
        }
    }

    private fun handleDpad(keyCode: Int) {
        if (menuVisible) {
            val pos = appListView.checkedItemPosition.coerceAtLeast(0)
            val next = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> (pos - 1).coerceAtLeast(0)
                KeyEvent.KEYCODE_DPAD_DOWN -> (pos + 1).coerceAtMost((installedApps.size - 1).coerceAtLeast(0))
                else -> pos
            }
            appListView.setItemChecked(next, true)
            appListView.smoothScrollToPosition(next)
        } else {
            sendKeyAction(keyCode)
        }
    }

    private fun handleOk() {
        if (menuVisible) {
            val pos = appListView.checkedItemPosition
            if (pos in installedApps.indices) {
                launchAppAuto(installedApps[pos])
            }
        } else {
            sendKeyAction(KeyEvent.KEYCODE_DPAD_CENTER)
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

    private fun mapToVirtualCoords(vx: Float, vy: Float): Pair<Float, Float> {
        val vw = textureView.width.toFloat().coerceAtLeast(1f)
        val vh = textureView.height.toFloat().coerceAtLeast(1f)
        return if (isPortraitZoomMode) {
            Pair(vx * vdW / vw, (vy + panY) * vdW / vw)
        } else {
            Pair(vx * vdW / vw, vy * vdH / vh)
        }
    }

    private fun handleScreenTouch(ev: MotionEvent): Boolean {
        if (menuVisible || virtualDisplayId <= 0) return false
        val svc = shellService ?: return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.x
                touchDownY = ev.y
                lastMoveY = ev.y
                isDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = lastMoveY - ev.y
                if (abs(ev.y - touchDownY) > dp(10) || abs(ev.x - touchDownX) > dp(10)) {
                    isDragging = true
                }
                if (isPortraitZoomMode && isDragging) {
                    panY += dy
                    applyTransformMatrix()
                }
                lastMoveY = ev.y
            }
            MotionEvent.ACTION_UP -> {
                if (!isDragging) {
                    val (tx, ty) = mapToVirtualCoords(ev.x, ev.y)
                    io.execute {
                        try { svc.sendTap(tx, ty) } catch (_: Throwable) {}
                    }
                } else if (!isPortraitZoomMode) {
                    val (x1, y1) = mapToVirtualCoords(touchDownX, touchDownY)
                    val (x2, y2) = mapToVirtualCoords(ev.x, ev.y)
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
        ensureVirtualDisplay()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        applyTransformMatrix()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        displaySurface?.release()
        displaySurface = null
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
}
