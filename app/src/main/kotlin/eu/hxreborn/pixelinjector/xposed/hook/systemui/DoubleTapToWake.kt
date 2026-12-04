package eu.hxreborn.pixelinjector.xposed.hook.systemui

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import eu.hxreborn.pixelinjector.Target
import eu.hxreborn.pixelinjector.prefs.Prefs
import eu.hxreborn.pixelinjector.util.orNullIfMissing
import eu.hxreborn.pixelinjector.util.signature
import eu.hxreborn.pixelinjector.xposed.Logger
import eu.hxreborn.pixelinjector.xposed.Switch
import eu.hxreborn.pixelinjector.xposed.Tweak
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

private const val TWEAK = "DoubleTapToWake"
private const val PULSING_LISTENER = "com.android.systemui.shade.PulsingGestureListener"
private const val POWER_INTERACTOR = "com.android.systemui.power.domain.interactor.PowerInteractor"
private const val DOZE_TRIGGERS = "com.android.systemui.doze.DozeTriggers"
private const val DOZE_MACHINE = "com.android.systemui.doze.DozeMachine"
private const val DOZE_SERVICE = "com.android.systemui.doze.DozeService"

// DozeLog.REASON_SENSOR_DOUBLE_TAP / DozeLog.REASON_SENSOR_TAP.
private const val REASON_SENSOR_DOUBLE_TAP = 4
private const val REASON_SENSOR_TAP = 9

// A second tap inside this window turns two single-tap events into a double
// tap. elapsedRealtime keeps running across suspend, unlike uptimeMillis.
private const val DOUBLE_TAP_WINDOW_MS = 1_500L

private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

// The two wake paths are independent, so they get one window each. A single
// physical tap is never counted twice across paths.
private val gestureWindow = TapWindow("gesture")
private val dozeWindow = TapWindow("doze")

// AOSP nests the doze wake chain:
// DozeTriggers.gentleWakeUp -> DozeMachine.wakeUp -> DozeService.requestWakeUp.
// Count the event once and let the rest of the chain pass through untouched.
@Volatile private var dispatchingWake = false

private val switch =
    Switch(Prefs.DOUBLE_TAP_TO_WAKE) { enabled ->
        if (!enabled) resetDoubleTap()
    }

internal val doubleTapToWake =
    Tweak(
        key = TWEAK,
        targets = setOf(Target.SYSTEMUI),
        prefs = listOf(switch),
        install = XposedModule::installDoubleTapToWake,
    )

private fun resolveMethods(
    cl: ClassLoader,
    className: String,
    methodName: String,
    argCount: Int? = null,
): List<Method> =
    orNullIfMissing { cl.loadClass(className) }
        ?.declaredMethods
        ?.filter { it.name == methodName && (argCount == null || it.parameterCount == argCount) }
        ?.onEach { it.isAccessible = true }
        .orEmpty()

private fun XposedModule.installDoubleTapToWake(cl: ClassLoader): Boolean {
    resetDoubleTap()
    val singleTap = resolveMethods(cl, PULSING_LISTENER, "onSingleTapUp")
    val doubleTap = resolveMethods(cl, PULSING_LISTENER, "onDoubleTapEvent")
    val gestureWake = resolveMethods(cl, POWER_INTERACTOR, "wakeUpIfDozing", 2)
    val dozeWake =
        (
            resolveMethods(cl, DOZE_TRIGGERS, "gentleWakeUp", 1) +
                resolveMethods(cl, DOZE_MACHINE, "wakeUp", 1) +
                resolveMethods(cl, DOZE_SERVICE, "requestWakeUp", 1)
        )
    if (singleTap.isEmpty() && gestureWake.isEmpty() && dozeWake.isEmpty()) {
        Logger.error(
            "target not found tweak=$TWEAK member=PulsingGestureListener/PowerInteractor/Doze " +
                "build=${Build.ID} reason=no-method",
        )
        return false
    }
    Logger.info(
        "resolved tweak=$TWEAK members=" +
            (
                singleTap.map { it.signature() } +
                    doubleTap.map { it.signature() } +
                    gestureWake.map { it.signature() } +
                    dozeWake.map { it.signature() }
            ).joinToString(","),
    )

    // Never swallow gesture callbacks: some ROMs run their own double-tap
    // detection inside them. Only observe the taps for diagnostics.
    singleTap.forEach { method ->
        hook(method).intercept { chain ->
            if (switch.enabled) Logger.info("tap path=gesture event=single")
            chain.proceed()
        }
    }
    doubleTap.forEach { method ->
        hook(method).intercept { chain ->
            if (switch.enabled) {
                gestureWindow.clear()
                dozeWindow.clear()
                Logger.info("tap path=gesture event=double")
            }
            chain.proceed()
        }
    }

    // Gesture path: PulsingGestureListener asks PowerInteractor to wake. Block
    // the first single tap, let a confirmed double tap through. The callback
    // itself is untouched, so the system's gesture detector keeps working.
    // The parameter order differs between Android releases
    // ((String, int) upstream, (int, String) on newer builds), so look up the
    // reason string by type instead of by position.
    gestureWake.forEach { method ->
        hook(method).intercept { chain ->
            if (!switch.enabled) return@intercept chain.proceed()
            val why =
                (chain.getArg(0) as? String)
                    ?: (chain.getArg(1) as? String)
                    ?: return@intercept chain.proceed()
            val isDouble = why.contains("DOUBLE")
            val isSingle = !isDouble && why.contains("TAP")
            if (!isSingle) {
                if (isDouble) {
                    gestureWindow.clear()
                    Logger.info("wake path=gesture reason=$why action=double-tap")
                }
                return@intercept chain.proceed()
            }
            if (!gestureWindow.acceptTap()) {
                Logger.info("wake path=gesture reason=$why action=suppress")
                return@intercept null
            }
            Logger.info("wake path=gesture reason=$why action=pass")
            chain.proceed()
        }
    }

    // Doze sensor path: true AoD. AOSP processes the event and re-arms the
    // trigger sensor itself; only the wake call is filtered here.
    dozeWake.forEach { method -> hookDozeWake(method) }
    return true
}

private fun XposedModule.hookDozeWake(method: Method) {
    hook(method).intercept { chain ->
        if (!switch.enabled) return@intercept chain.proceed()
        if (dispatchingWake) return@intercept chain.proceed()
        val reason = (chain.getArg(0) as? Number)?.toInt() ?: return@intercept chain.proceed()
        if (reason == REASON_SENSOR_DOUBLE_TAP) {
            dozeWindow.clear()
            Logger.info("wake path=doze reason=$reason action=double-tap")
            return@intercept chain.proceed()
        }
        if (reason != REASON_SENSOR_TAP) {
            Logger.info("wake path=doze reason=$reason action=pass")
            return@intercept chain.proceed()
        }
        if (!dozeWindow.acceptTap()) {
            Logger.info("wake path=doze reason=$reason action=suppress")
            return@intercept null
        }
        Logger.info("wake path=doze reason=$reason action=pass")
        dispatchingWake = true
        try {
            chain.proceed()
        } finally {
            dispatchingWake = false
        }
    }
}

private fun resetDoubleTap() {
    mainHandler.post {
        gestureWindow.clear()
        dozeWindow.clear()
    }
}

// Remembers the first single tap of a sequence. A second tap inside the window
// is a double tap and may wake the device.
private class TapWindow(
    private val path: String,
) {
    @Volatile private var since = 0L

    private var reset: Runnable? = null

    /** @return true when this tap completes a double tap. */
    fun acceptTap(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (since != 0L && now - since in 0..DOUBLE_TAP_WINDOW_MS) {
            Logger.info("tap path=$path window=completed age=${now - since}ms")
            clear()
            return true
        }
        since = now
        val runnable =
            Runnable {
                since = 0L
                reset = null
                Logger.info("tap path=$path window=expired")
            }
        reset?.let(mainHandler::removeCallbacks)
        reset = runnable
        mainHandler.postDelayed(runnable, DOUBLE_TAP_WINDOW_MS)
        Logger.info("tap path=$path window=opened")
        return false
    }

    fun clear() {
        reset?.let(mainHandler::removeCallbacks)
        reset = null
        since = 0L
    }
}