package com.applicationvizhi.taplock

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Region
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Double-tap to **lock** or **wake** using one gesture—no shake/volume shortcuts.
 *
 * **Android 11+:** System gesture [GESTURE_DOUBLE_TAP] with touch-exploration passthrough so the
 * launcher still receives touches.
 *
 * **Android 9–10:** A **1×1 px** overlay with [FLAG_WATCH_OUTSIDE_TOUCH] on the home launcher
 * (screen **on**) detects double-tap via [MotionEvent.ACTION_OUTSIDE] without blocking nav.
 * When the screen is **off**, a separate foreground service is unreliable (Android 12+ blocks
 * [startForegroundService] from many [SCREEN_OFF] broadcasts)—so this service holds a
 * [PowerManager.PARTIAL_WAKE_LOCK] and registers the accelerometer **here** until [SCREEN_ON].
 *
 * **Lock** (display on): only on the default launcher. [DevicePolicyManager.lockNow] if device
 * admin; else [GLOBAL_ACTION_LOCK_SCREEN] (API 28+).
 *
 * **Wake (API 28–29):** two knock/tap impulses on the accelerometer (linear acceleration when
 * available) → [SCREEN_BRIGHT_WAKE_LOCK] with [ACQUIRE_CAUSES_WAKEUP] + [WakeActivity].
 */
class DoubleTapAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private val deviceAdmin by lazy {
        ComponentName(this, TapLockDeviceAdminReceiver::class.java)
    }

    private var windowManager: WindowManager? = null
    private var homeLauncherPackage: String? = null

    private var legacyTouchOverlay: LegacyTouchOverlay? = null

    private var legacyTapCount = 0
    private var lastLegacyTapWallMs = 0L

    private var lastToggleElapsed = 0L

    private var isLegacyTouchOverlayAdded = false

    private var configCallbacks: ComponentCallbacks? = null
    private var legacyConfigCallbacks: ComponentCallbacks? = null

    // —— Knock wake (API 28–29, screen off) — runs in this process; no separate FGS. ——

    private var knockScreenReceiver: BroadcastReceiver? = null
    private var knockSensorManager: SensorManager? = null
    private var knockImpulseSensor: Sensor? = null
    private var knockUseLinearImpulse: Boolean = false
    private var knockListening: Boolean = false

    @Suppress("DEPRECATION")
    private var knockCpuWakeLock: PowerManager.WakeLock? = null

    @Suppress("DEPRECATION")
    private var knockScreenWakeLock: PowerManager.WakeLock? = null

    private val releaseKnockScreenWakeRunnable = Runnable {
        knockScreenWakeLock?.let { if (it.isHeld) it.release() }
        knockScreenWakeLock = null
    }

    private val goHomeAfterWakeRunnable = Runnable { nudgeLauncherHome() }

    private var knockTapCount = 0
    private var knockLastTapMs = 0L
    private var knockLastWakeDispatchElapsed = 0L

    private val knockSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || !knockListening) return

            val impulse = if (knockUseLinearImpulse && event.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION) {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                sqrt(x * x + y * y + z * z)
            } else if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                abs(sqrt(x * x + y * y + z * z) - SensorManager.GRAVITY_EARTH)
            } else {
                return
            }

            val threshold = if (knockUseLinearImpulse) KNOCK_LINEAR_THRESHOLD else KNOCK_ACCEL_THRESHOLD
            if (impulse <= threshold) return

            val now = System.currentTimeMillis()
            if (now - knockLastTapMs < KNOCK_COOLDOWN_MS && knockLastTapMs != 0L) return

            val gap = if (knockLastTapMs == 0L) Long.MAX_VALUE else now - knockLastTapMs

            if (gap < KNOCK_DOUBLE_WINDOW_MS && knockTapCount >= 1) {
                knockTapCount = 0
                knockLastTapMs = 0L
                dispatchKnockWake()
            } else {
                knockTapCount = 1
                knockLastTapMs = now
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        homeLauncherPackage = resolveDefaultHomePackage()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            registerPassthroughConfigCallbacks()
            applyTouchExplorationPassthroughFullScreen()
        } else {
            legacyTouchOverlay = LegacyTouchOverlay(this)
            registerLegacyLayoutCallbacks()
            registerKnockScreenReceiver()
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isInteractive) {
                mainHandler.post { startKnockWakeListening() }
            }
        }

        postSyncOverlays()
    }

    private fun registerKnockScreenReceiver() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || knockScreenReceiver != null) return
        knockScreenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> mainHandler.post { startKnockWakeListening() }
                    Intent.ACTION_SCREEN_ON -> mainHandler.post { stopKnockWakeListening() }
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(knockScreenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(knockScreenReceiver, filter)
        }
    }

    private fun unregisterKnockScreenReceiver() {
        knockScreenReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
            knockScreenReceiver = null
        }
    }

    private fun startKnockWakeListening() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || knockListening) return

        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val linear = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val sensor = if (linear != null) {
            knockUseLinearImpulse = true
            linear
        } else {
            knockUseLinearImpulse = false
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        } ?: return

        knockSensorManager = sm
        knockImpulseSensor = sensor

        @Suppress("DEPRECATION")
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        knockCpuWakeLock?.let { if (it.isHeld) it.release() }
        knockCpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:KnockCpu")
        knockCpuWakeLock?.acquire(KNOCK_CPU_WAKE_MAX_MS)

        sm.registerListener(knockSensorListener, sensor, SensorManager.SENSOR_DELAY_FASTEST)
        knockListening = true
        knockTapCount = 0
        knockLastTapMs = 0L
    }

    private fun stopKnockWakeListening() {
        if (knockListening) {
            knockSensorManager?.unregisterListener(knockSensorListener)
            knockSensorManager = null
            knockImpulseSensor = null
            knockListening = false
            knockTapCount = 0
            knockLastTapMs = 0L
        }
        knockCpuWakeLock?.let { if (it.isHeld) it.release() }
        knockCpuWakeLock = null
        mainHandler.removeCallbacks(releaseKnockScreenWakeRunnable)
        knockScreenWakeLock?.let { if (it.isHeld) it.release() }
        knockScreenWakeLock = null
    }

    private fun dispatchKnockWake() {
        val now = SystemClock.elapsedRealtime()
        if (now - knockLastWakeDispatchElapsed < KNOCK_WAKE_DEBOUNCE_MS) return
        knockLastWakeDispatchElapsed = now
        mainHandler.post { performKnockWake() }
    }

    @Suppress("DEPRECATION")
    private fun performKnockWake() {
        if (!TapLockPreferences.isWakeEnabled(this)) return
        mainHandler.removeCallbacks(releaseKnockScreenWakeRunnable)
        knockScreenWakeLock?.let { if (it.isHeld) it.release() }

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        knockScreenWakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "$packageName:KnockScreenWake"
        ).apply {
            setReferenceCounted(false)
            acquire(KNOCK_SCREEN_WAKE_HOLD_MS)
        }
        mainHandler.postDelayed(releaseKnockScreenWakeRunnable, KNOCK_SCREEN_WAKE_RELEASE_AFTER_MS)

        tryWakeActivityForKnock()
        mainHandler.postDelayed({ tryWakeActivityForKnock() }, 200L)
        scheduleGoHomeAfterWake()
    }

    /** After [WakeActivity] fires CATEGORY_HOME, nudge again from accessibility (some OEMs). */
    private fun scheduleGoHomeAfterWake() {
        mainHandler.removeCallbacks(goHomeAfterWakeRunnable)
        mainHandler.postDelayed(goHomeAfterWakeRunnable, GO_HOME_AFTER_WAKE_DELAY_MS)
    }

    private fun nudgeLauncherHome() {
        try {
            performGlobalAction(GLOBAL_ACTION_HOME)
        } catch (_: Exception) {
        }
        try {
            startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
        } catch (_: Exception) {
        }
    }

    private fun tryWakeActivityForKnock() {
        try {
            startActivity(
                Intent(this, WakeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
            )
        } catch (_: Exception) {
        }
    }

    private fun postSyncOverlays() {
        mainHandler.post { syncLegacyOverlayVisibility() }
        mainHandler.postDelayed({ syncLegacyOverlayVisibility() }, 320)
    }

    private fun resolveDefaultHomePackage(): String? {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            @Suppress("DEPRECATION")
            val ri = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ri?.activityInfo?.packageName
        } catch (_: Exception) {
            null
        }
    }

    private fun isFocusedOnHomeLauncher(): Boolean {
        val home = homeLauncherPackage ?: return false
        val pkg = rootInActiveWindow?.packageName?.toString() ?: return false
        return pkg == home
    }

    /**
     * Android 11+: wake from accessibility when display is off; lock only on home when on.
     * Android 9–10: overlay only when interactive on home; knock wake when display is off.
     */
    private fun shouldAcceptDoubleTapForToggle(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!pm.isInteractive) return true
            return isFocusedOnHomeLauncher()
        }
        return pm.isInteractive && isFocusedOnHomeLauncher()
    }

    private fun shouldShowLegacyOverlay(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return false
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isInteractive && isFocusedOnHomeLauncher()
    }

    private fun syncLegacyOverlayVisibility() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return
        }
        if (shouldShowLegacyOverlay()) ensureLegacyTouchOverlay() else removeLegacyTouchOverlay()
    }

    private fun applyTouchExplorationPassthroughFullScreen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val displayId = display?.displayId ?: return
        val wm = getSystemService(WindowManager::class.java) ?: return
        val b = wm.maximumWindowMetrics.bounds
        val region = Region(b.left, b.top, b.right, b.bottom)
        setTouchExplorationPassthroughRegion(displayId, region)
    }

    private fun registerPassthroughConfigCallbacks() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || configCallbacks != null) return
        configCallbacks = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                applyTouchExplorationPassthroughFullScreen()
            }

            override fun onLowMemory() {}
        }
        registerComponentCallbacks(configCallbacks!!)
    }

    private fun unregisterPassthroughConfigCallbacks() {
        configCallbacks?.let {
            unregisterComponentCallbacks(it)
            configCallbacks = null
        }
    }

    private fun unregisterLegacyLayoutCallbacks() {
        legacyConfigCallbacks?.let {
            unregisterComponentCallbacks(it)
            legacyConfigCallbacks = null
        }
    }

    private fun registerLegacyLayoutCallbacks() {
        if (legacyConfigCallbacks != null) return
        legacyConfigCallbacks = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                refreshLegacyTouchLayout()
            }

            override fun onLowMemory() {}
        }
        registerComponentCallbacks(legacyConfigCallbacks!!)
    }

    private fun legacyOverlayType(): Int {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        }
    }

    private fun buildLegacyTouchLayoutParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            LEGACY_OVERLAY_SIZE_PX,
            LEGACY_OVERLAY_SIZE_PX,
            legacyOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = 0
        params.y = 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return params
    }

    private fun ensureLegacyTouchOverlay() {
        val wm = windowManager ?: return
        val overlay = legacyTouchOverlay ?: return
        if (isLegacyTouchOverlayAdded) {
            refreshLegacyTouchLayout()
            return
        }
        try {
            wm.addView(overlay, buildLegacyTouchLayoutParams())
            isLegacyTouchOverlayAdded = true
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun refreshLegacyTouchLayout() {
        if (!isLegacyTouchOverlayAdded) return
        val wm = windowManager ?: return
        val overlay = legacyTouchOverlay ?: return
        try {
            wm.updateViewLayout(overlay, buildLegacyTouchLayoutParams())
        } catch (_: Exception) {
        }
    }

    private fun removeLegacyTouchOverlay() {
        if (!isLegacyTouchOverlayAdded) return
        val wm = windowManager ?: return
        val overlay = legacyTouchOverlay ?: return
        try {
            wm.removeView(overlay)
        } catch (_: Exception) {
        } finally {
            isLegacyTouchOverlayAdded = false
        }
    }

    @Suppress("DEPRECATION")
    override fun onGesture(gestureId: Int): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && gestureId == GESTURE_DOUBLE_TAP) {
            if (!shouldAcceptDoubleTapForToggle()) return super.onGesture(gestureId)
            val handled = tryScheduleToggle()
            return handled || super.onGesture(gestureId)
        }
        return super.onGesture(gestureId)
    }

    private fun resetLegacyTapChain() {
        legacyTapCount = 0
        lastLegacyTapWallMs = 0L
    }

    private fun onLegacyOutsideDoubleTapPulse() {
        val now = System.currentTimeMillis()
        val delta = now - lastLegacyTapWallMs

        if (lastLegacyTapWallMs != 0L && delta < LEGACY_OUTSIDE_COOLDOWN_MS) return

        if (lastLegacyTapWallMs != 0L && delta <= LEGACY_DOUBLE_TAP_TIMEOUT_MS) {
            legacyTapCount++
            if (legacyTapCount >= REQUIRED_TAPS_LEGACY) {
                resetLegacyTapChain()
                if (shouldAcceptDoubleTapForToggle()) {
                    tryScheduleToggle()
                }
            } else {
                lastLegacyTapWallMs = now
            }
        } else {
            legacyTapCount = 1
            lastLegacyTapWallMs = now
        }
    }

    private fun tryScheduleToggle(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastToggleElapsed < TOGGLE_DEBOUNCE_MS) return false
        lastToggleElapsed = now
        toggleScreen()
        return true
    }

    private fun toggleScreen() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isInteractive) {
            if (!TapLockPreferences.isLockEnabled(this)) return
            lockDevice()
        } else {
            if (!TapLockPreferences.isWakeEnabled(this)) return
            wakeScreen()
        }
    }

    private fun lockDevice() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (dpm.isAdminActive(deviceAdmin)) {
            try {
                dpm.lockNow()
                return
            } catch (_: SecurityException) {
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        }
    }

    private fun wakeScreen() {
        tryWakeLockFallback()
        tryWakeActivity()
        scheduleGoHomeAfterWake()
    }

    private fun tryWakeActivity() {
        try {
            startActivity(
                Intent(this, WakeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
            )
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun tryWakeLockFallback() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE
            pm.newWakeLock(flags, "$packageName:TapLockWake").apply {
                setReferenceCounted(false)
                acquire(1500L)
                release()
            }
        } catch (_: Exception) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED ->
                mainHandler.post { syncLegacyOverlayVisibility() }
        }
    }

    override fun onInterrupt() {
        stopKnockWakeListening()
        removeLegacyTouchOverlay()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        unregisterPassthroughConfigCallbacks()
        unregisterLegacyLayoutCallbacks()
        unregisterKnockScreenReceiver()
        stopKnockWakeListening()
        removeLegacyTouchOverlay()
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class LegacyTouchOverlay(context: Context) : View(context) {
        init {
            setWillNotDraw(true)
            isClickable = false
            isFocusable = false
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    onLegacyOutsideDoubleTapPulse()
                }
                false
            }
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            super.onTouchEvent(ev)
            return false
        }
    }

    companion object {
        private const val LEGACY_OVERLAY_SIZE_PX = 1
        private const val LEGACY_DOUBLE_TAP_TIMEOUT_MS = 350L
        private const val LEGACY_OUTSIDE_COOLDOWN_MS = 50L
        private const val TOGGLE_DEBOUNCE_MS = 550L
        private const val REQUIRED_TAPS_LEGACY = 2

        private const val KNOCK_LINEAR_THRESHOLD = 1.6f
        private const val KNOCK_ACCEL_THRESHOLD = 1.3f
        private const val KNOCK_DOUBLE_WINDOW_MS = 900L
        private const val KNOCK_COOLDOWN_MS = 70L
        private const val KNOCK_CPU_WAKE_MAX_MS = 4 * 60 * 60 * 1000L
        private const val KNOCK_WAKE_DEBOUNCE_MS = 550L
        private const val KNOCK_SCREEN_WAKE_HOLD_MS = 5000L
        private const val KNOCK_SCREEN_WAKE_RELEASE_AFTER_MS = 1500L
        /** After [WakeActivity] completes, nudge launcher (keyguard/OEM timing). */
        private const val GO_HOME_AFTER_WAKE_DELAY_MS = 450L
    }
}
