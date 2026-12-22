
package com.tuslutelefon.app

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Process
import android.os.SystemClock
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method
import kotlin.system.exitProcess

class ShellService(private val passedContext: Context?) : IShellService.Stub() {

    constructor() : this(null)

    private var virtualDisplay: VirtualDisplay? = null
    private var displayId: Int = -1
    private var lastErr: String = ""
    private var landscapeAppliedForId: Int = -1
    private var activeDownTime: Long = 0L

    // Onbelleklenmis hizli enjeksiyon (her dokunus/tus ~1-3 ms)
    private var imInstance: Any? = null
    private var injectMethod: Method? = null
    private var setDisplayIdMethod: Method? = null

    private val ctx: Context by lazy { obtainSystemContext() }

    private val shellCtx: Context by lazy {
        val ownerPkg = if (Process.myUid() == 0) "android" else "com.android.shell"
        object : ContextWrapper(ctx) {
            override fun getPackageName(): String = ownerPkg
            override fun getOpPackageName(): String = ownerPkg
        }
    }

    init {
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (_: Throwable) {
        }
        cacheInputMethods()
    }

    private fun cacheInputMethods() {
        try {
            setDisplayIdMethod = InputEvent::class.java.getMethod(
                "setDisplayId", Int::class.javaPrimitiveType
            )
            imInstance = try {
                Class.forName("android.hardware.input.InputManagerGlobal")
                    .getMethod("getInstance").invoke(null)
            } catch (_: Throwable) {
                Class.forName("android.hardware.input.InputManager")
                    .getMethod("getInstance").invoke(null)
            }
            injectMethod = imInstance?.javaClass?.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
        } catch (_: Throwable) {
        }
    }

    private fun obtainSystemContext(): Context {
        val atClass = Class.forName("android.app.ActivityThread")
        val current = try {
            atClass.getMethod("currentActivityThread").invoke(null)
        } catch (_: Throwable) {
            null
        } ?: try {
            atClass.getMethod("systemMain").invoke(null)
        } catch (_: Throwable) {
            null
        }
        val sys = current?.let {
            try {
                atClass.getMethod("getSystemContext").invoke(it) as? Context
            } catch (_: Throwable) {
                null
            }
        }
        return sys ?: passedContext ?: throw IllegalStateException("Context yok")
    }

    private fun obtainShellDisplayManager(): DisplayManager {
        return try {
            val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            ctor.isAccessible = true
            ctor.newInstance(shellCtx)
        } catch (_: Throwable) {
            shellCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        }
    }

    private fun execQuiet(vararg cmd: String) {
        try {
            Runtime.getRuntime().exec(cmd).waitFor()
        } catch (_: Throwable) {
        }
    }

    private fun forceLandscapeAsync(id: Int) {
        if (id <= 0 || landscapeAppliedForId == id) return
        landscapeAppliedForId = id
        Thread {
            try { Thread.sleep(60) } catch (_: Throwable) {}
            val idStr = id.toString()
            execQuiet("cmd", "window", "set-ignore-orientation-request", "-d", idStr, "true")
            execQuiet("cmd", "window", "set-fix-to-user-rotation", "-d", idStr, "enabled")
            execQuiet("cmd", "window", "user-rotation", "-d", idStr, "lock", "0")
        }.start()
    }

    override fun createDisplay(surface: Surface?, width: Int, height: Int, densityDpi: Int): Int {
        releaseDisplay()
        if (surface == null) {
            lastErr = "Surface null"
            return -1
        }
        val dm = obtainShellDisplayManager()
        val base = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val touch = 1 shl 6
        val trusted = 1 shl 10
        val ownGroup = 1 shl 11
        val alwaysUnlocked = 1 shl 12

        val flagCandidates = intArrayOf(
            base or touch or trusted or ownGroup or alwaysUnlocked,
            base or touch or trusted,
            base or touch,
            base
        )

        for (flags in flagCandidates) {
            try {
                val vd = dm.createVirtualDisplay(
                    "FuckerbergQ10",
                    width,
                    height,
                    densityDpi,
                    surface,
                    flags
                )
                if (vd != null) {
                    virtualDisplay = vd
                    displayId = vd.display.displayId
                    lastErr = ""
                    landscapeAppliedForId = -1
                    forceLandscapeAsync(displayId)
                    return displayId
                }
            } catch (t: Throwable) {
                lastErr = "${t.javaClass.simpleName}: ${t.message}"
            }
        }
        return -1
    }

    override fun resizeDisplay(width: Int, height: Int, densityDpi: Int) {
        try {
            virtualDisplay?.resize(width, height, densityDpi)
        } catch (t: Throwable) {
            lastErr = "resize: ${t.message}"
        }
    }

    override fun releaseDisplay() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        displayId = -1
        landscapeAppliedForId = -1
    }

    override fun launchAppOnDisplay(packageName: String, className: String) {
        val targetId = displayId
        if (targetId <= 0) {
            lastErr = "Sanal ekran hazir degil"
            return
        }
        try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(packageName, className)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            val opts = ActivityOptions.makeBasic()
            opts.launchDisplayId = targetId
            shellCtx.startActivity(intent, opts.toBundle())
            lastErr = ""
        } catch (t: Throwable) {
            try {
                Runtime.getRuntime().exec(
                    arrayOf(
                        "cmd", "activity", "start-activity",
                        "--display", targetId.toString(),
                        "-n", "$packageName/$className"
                    )
                )
                lastErr = ""
            } catch (e: Throwable) {
                lastErr = "launch: ${t.message} / ${e.message}"
            }
        }
    }

    private fun injectEvent(event: InputEvent): Boolean {
        val im = imInstance
        val inj = injectMethod
        if (im == null || inj == null) {
            cacheInputMethods()
        }
        return try {
            if (displayId > 0) {
                setDisplayIdMethod?.invoke(event, displayId)
            }
            (injectMethod?.invoke(imInstance, event, 0) as? Boolean) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    override fun sendTouch(action: Int, x: Float, y: Float, downTime: Long) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) {
            activeDownTime = now
        }
        val dt = if (activeDownTime in 1..now) activeDownTime else now
        val ev = MotionEvent.obtain(dt, now, action, x, y, 0)
        injectEvent(ev)
        ev.recycle()
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            activeDownTime = 0L
        }
    }

    override fun sendKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, now + 12, KeyEvent.ACTION_UP, keyCode, 0)
        if (!injectEvent(down) || !injectEvent(up)) {
            try {
                Runtime.getRuntime().exec(
                    arrayOf("input", "-d", displayId.toString(), "keyevent", keyCode.toString())
                )
            } catch (_: Throwable) {
            }
        }
    }

    override fun sendTap(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 18, MotionEvent.ACTION_UP, x, y, 0)
        val ok = injectEvent(down) && injectEvent(up)
        down.recycle()
        up.recycle()
        if (!ok) {
            try {
                Runtime.getRuntime().exec(
                    arrayOf("input", "-d", displayId.toString(), "tap", x.toInt().toString(), y.toInt().toString())
                )
            } catch (_: Throwable) {
            }
        }
    }

    override fun sendSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int) {
        val start = SystemClock.uptimeMillis()
        val steps = 8
        val down = MotionEvent.obtain(start, start, MotionEvent.ACTION_DOWN, x1, y1, 0)
        var ok = injectEvent(down)
        down.recycle()
        if (ok) {
            for (i in 1..steps) {
                val frac = i.toFloat() / steps
                val t = start + (durationMs * frac).toLong()
                val ev = MotionEvent.obtain(
                    start, t, MotionEvent.ACTION_MOVE,
                    x1 + (x2 - x1) * frac,
                    y1 + (y2 - y1) * frac,
                    0
                )
                ok = injectEvent(ev)
                ev.recycle()
            }
            val up = MotionEvent.obtain(start, start + durationMs, MotionEvent.ACTION_UP, x2, y2, 0)
            ok = injectEvent(up) && ok
            up.recycle()
        }
    }

    override fun getLastError(): String = lastErr

    override fun destroy() {
        releaseDisplay()
        exitProcess(0)
    }
}
