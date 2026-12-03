package eu.hxreborn.pixelinjector.xposed.hook.systemui

import android.os.Build
import android.os.Handler
import android.os.Looper
import eu.hxreborn.pixelinjector.Target
import eu.hxreborn.pixelinjector.prefs.Prefs
import eu.hxreborn.pixelinjector.util.detail
import eu.hxreborn.pixelinjector.util.optionalField
import eu.hxreborn.pixelinjector.util.optionalMethod
import eu.hxreborn.pixelinjector.util.orNullIfMissing
import eu.hxreborn.pixelinjector.util.signature
import eu.hxreborn.pixelinjector.xposed.Logger
import eu.hxreborn.pixelinjector.xposed.Switch
import eu.hxreborn.pixelinjector.xposed.Tweak
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method

private const val TWEAK = "DoubleTapToWake"
private const val PULSING_LISTENER = "com.android.systemui.shade.PulsingGestureListener"
private const val DOZE_TRIGGERS = "com.android.systemui.doze.DozeTriggers"
private const val TRIGGER_SENSOR = "com.android.systemui.doze.DozeSensors\$TriggerSensor"
private const val REASON_SENSOR_TAP = 9
private const val DOUBLE_TAP_WINDOW_MS = 400L

// A real GestureDetector double tap can be seen before the second hardware tap
// sensor event arrives. Keep the window open longer in that case, like PixelXpert.
private const val DOUBLE_TAP_EXTENDED_MS = 1_000L

@Volatile private var touchTrigger: Any? = null

@Volatile private var pulseReasonField: Field? = null

@Volatile private var updateListening: Method? = null

@Volatile private var doubleTap = false

private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

@Volatile private var reset: Runnable? = null

private val switch =
    Switch(Prefs.DOUBLE_TAP_TO_WAKE) { enabled ->
        if (!enabled) resetDoubleTap()
    }

internal val doubleTapToWake =
    Tweak(
        key = TWEAK,
        targets = setOf(Target.SYSTEMUI),
        prefs = listOf(switch),
        saveState = { touchTrigger },
        restoreState = { saved ->
            touchTrigger = saved
            resetDoubleTap()
        },
        install = XposedModule::installDoubleTapToWake,
    )

private fun resolveMethods(
    cl: ClassLoader,
    className: String,
    methodName: String,
): List<Method> =
    orNullIfMissing { cl.loadClass(className) }
        ?.declaredMethods
        ?.filter { it.name == methodName }
        ?.onEach { it.isAccessible = true }
        .orEmpty()

private fun XposedModule.installDoubleTapToWake(cl: ClassLoader): Boolean {
    val singleTap = resolveMethods(cl, PULSING_LISTENER, "onSingleTapUp")
    val doubleTapEvent = resolveMethods(cl, PULSING_LISTENER, "onDoubleTapEvent")
    // PixelXpert hooks every onSensor overload. ROMs add overloads of this
    // callback, and hooking only the first one loses taps intermittently.
    val onSensor = resolveMethods(cl, DOZE_TRIGGERS, "onSensor")
    if (singleTap.isEmpty() || onSensor.isEmpty()) {
        Logger.error(
            "target not found tweak=$TWEAK member=PulsingGestureListener/DozeTriggers " +
                "build=${Build.ID} reason=no-method",
        )
        return false
    }
    val sensor = orNullIfMissing { cl.loadClass(TRIGGER_SENSOR) }
    pulseReasonField = sensor?.optionalField("mPulseReason")
    updateListening = sensor?.optionalMethod("updateListening", 0)
    Logger.info(
        "resolved tweak=$TWEAK members=" +
            (
                singleTap.map { it.signature() } +
                    doubleTapEvent.map { it.signature() } +
                    onSensor.map { it.signature() }
            ).joinToString(","),
    )
    singleTap.forEach { method ->
        hook(method).intercept { chain ->
            if (switch.enabled) false else chain.proceed()
        }
    }
    doubleTapEvent.forEach { method ->
        hook(method).intercept { chain ->
            if (switch.enabled && doubleTap) {
                cancelReset()
                scheduleReset(DOUBLE_TAP_EXTENDED_MS)
            }
            chain.proceed()
        }
    }
    // Hook EVERY onSensor overload — not just the first one found.
    // Some ROMs add extra overloads, and hooking only the first one loses taps intermittently (the original bug that PixelXpert fixed).
    onSensor.forEach { method ->
        hook(method).intercept { chain ->
            chain.proceed()
            chain.handleSensor(chain.thisObject, (chain.getArg(0) as? Number)?.toInt() ?: REASON_SENSOR_TAP)
        }
    }
    if (sensor != null && pulseReasonField != null) hookTriggerSensor(sensor)
    return true
}

private fun XposedInterface.Chain.handleSensor(view: Any?, reason: Int): Any? {
    if (!switch.enabled) return proceed()
    if (reason != REASON_SENSOR_TAP) return proceed()
    captureTrigger(view)
    if (!doubleTap) {
        listenAgain()
        doubleTap = true
        scheduleReset(DOUBLE_TAP_WINDOW_MS)
        return null
    }
    cancelReset()
    doubleTap = false
    return proceed()
}

private fun matchesTrigger(value: Any?): Boolean {
    val field = pulseReasonField ?: return false
    return runCatching { field.getInt(value) == REASON_SENSOR_TAP }.getOrDefault(false)
}

private fun captureTrigger(source: Any?) {
    if (touchTrigger != null || source == null) return
    val values = ArrayList<Any?>()
    generateSequence(source.javaClass) { it.superclass }.forEach { type ->
        type.declaredFields.forEach { field ->
            field.isAccessible = true
            values += runCatching { field.get(source) }.getOrDefault(null)
        }
    }
    values.forEach { value ->
        if (matchesTrigger(value)) {
            touchTrigger = value
            return
        }
        if (value is Collection<*>) {
            value.firstOrNull(::matchesTrigger)?.let {
                touchTrigger = it
                return
            }
        }
    }
}

private fun XposedModule.hookTriggerSensor(sensor: Class<*>) {
    for (constructor in sensor.declaredConstructors) {
        hook(constructor).intercept { chain ->
            val result = chain.proceed()
            chain.thisObject?.let { instance ->
                if (matchesTrigger(instance)) touchTrigger = instance
            }
            result
        }
    }
}

private fun listenAgain() {
    val trigger = touchTrigger ?: return
    val method = updateListening ?: return
    try {
        method.invoke(trigger)
    } catch (e: Exception) {
        Logger.warn("listen failed tweak=$TWEAK reason=${e.detail()}", e)
    } catch (e: LinkageError) {
        Logger.warn("listen failed tweak=$TWEAK reason=${e.detail()}", e)
    }
}

private fun scheduleReset(delay: Long) {
    val runnable =
        Runnable {
            doubleTap = false
            reset = null
        }
    reset?.let(mainHandler::removeCallbacks)
    reset = runnable
    mainHandler.postDelayed(runnable, delay)
}

private fun cancelReset() {
    reset?.let(mainHandler::removeCallbacks)
    reset = null
}

private fun resetDoubleTap() {
    mainHandler.post {
        cancelReset()
        doubleTap = false
    }
}
