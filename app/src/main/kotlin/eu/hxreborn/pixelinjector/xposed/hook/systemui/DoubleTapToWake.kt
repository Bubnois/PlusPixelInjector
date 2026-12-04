package eu.hxreborn.pixelinjector.xposed.hook.systemui

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import eu.hxreborn.pixelinjector.Target
import eu.hxreborn.pixelinjector.prefs.Prefs
import eu.hxreborn.pixelinjector.util.detail
import eu.hxreborn.pixelinjector.util.findFieldUpward
import eu.hxreborn.pixelinjector.util.orNullIfMissing
import eu.hxreborn.pixelinjector.util.signature
import eu.hxreborn.pixelinjector.xposed.Logger
import eu.hxreborn.pixelinjector.xposed.Switch
import eu.hxreborn.pixelinjector.xposed.Tweak
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method

private const val TWEAK = "DoubleTapToWake"
private const val PULSING_LISTENER = "com.android.systemui.shade.PulsingGestureListener"
private const val DOZE_TRIGGERS = "com.android.systemui.doze.DozeTriggers"
private const val TRIGGER_SENSOR = "com.android.systemui.doze.DozeSensors\$TriggerSensor"
private const val REASON_SENSOR_TAP = 9

// A 400 ms window is too tight after the touch controller wakes from its
// low-power state: the second tap arrives later, is treated as a new first tap
// and swallowed, so the device needs several taps before it finally wakes.
private const val DOUBLE_TAP_WINDOW_MS = 1_500L

// A real GestureDetector double tap can be seen before the second hardware tap
// sensor event arrives. Keep the window open longer in that case, like PixelXpert.
private const val DOUBLE_TAP_EXTENDED_MS = 2_000L

// Re-check the sensor shortly after swallowing a tap. A doze state transition
// can unregister the trigger between our re-arm and the second tap.
private const val REARM_RETRY_MS = 150L

@Volatile private var touchTrigger: Any? = null

@Volatile private var pulseReasonField: Field? = null

@Volatile private var updateListening: Method? = null

@Volatile private var warnNoTrigger = false

// onSingleTapUp(MotionEvent) delegates to onSingleTapUp(float, float); both are
// hooked, so guard the nested call and count one physical tap only once.
@Volatile private var dispatchingGesture = false

private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

// A physical tap can reach SystemUI through two independent paths: the pulsing
// gesture listener and the doze tap sensor. Keep a separate window per path so
// one physical tap observed by both paths is not mistaken for a pair.
private val sensorGate = TapGate("sensor")
private val gestureGate = TapGate("gesture")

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
): List<Method> =
    orNullIfMissing { cl.loadClass(className) }
        ?.declaredMethods
        ?.filter { it.name == methodName }
        ?.onEach { it.isAccessible = true }
        .orEmpty()

private fun XposedModule.installDoubleTapToWake(cl: ClassLoader): Boolean {
    resetDoubleTap()
    warnNoTrigger = false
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
    pulseReasonField = sensor?.findFieldUpward("mPulseReason")
    updateListening = sensor?.methodUpward("updateListening", 0)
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
            if (!switch.enabled) return@intercept chain.proceed()
            if (dispatchingGesture) return@intercept chain.proceed()
            // The first tap only opens the window; the second one wakes.
            // A slow double tap is reported as two single taps, and the doze
            // sensor path may not see it, so count the gesture taps as well.
            if (!gestureGate.acceptTap()) return@intercept false
            dispatchingGesture = true
            try {
                chain.proceed()
            } finally {
                dispatchingGesture = false
            }
        }
    }
    doubleTapEvent.forEach { method ->
        hook(method).intercept { chain ->
            if (switch.enabled) {
                // The gesture listener already saw a real double tap; drop its
                // window and keep the sensor window open until the delayed
                // second hardware event arrives.
                gestureGate.clear()
                sensorGate.extend(DOUBLE_TAP_EXTENDED_MS)
            }
            chain.proceed()
        }
    }
    // Decide before the original method runs: the first tap must not reach
    // DozeTriggers, otherwise a single tap already wakes the device.
    onSensor.forEach { method ->
        hook(method).intercept { chain ->
            if (!switch.enabled) return@intercept chain.proceed()
            val reason = (chain.getArg(0) as? Number)?.toInt() ?: return@intercept chain.proceed()
            if (reason != REASON_SENSOR_TAP) return@intercept chain.proceed()
            if (!sensorGate.acceptTap()) {
                // Resolve the live TriggerSensor from the DozeTriggers instance that
                // delivered this event. DozeSensors (and its TriggerSensor array) can be
                // rebuilt on SystemUI restart or hot reload, and a stale reference makes
                // updateListening a no-op, so the sensor would never deliver the second
                // tap again.
                captureTrigger(chain.thisObject)
                val rearmed = listenAgain()
                Logger.info(
                    "tap path=sensor phase=first trigger=${touchTrigger != null} rearmed=$rearmed",
                )
                if (!rearmed) {
                    // Never swallow a tap we cannot re-arm: otherwise a single tap would
                    // disable tap-to-wake until the next SystemUI restart.
                    sensorGate.clear()
                    Logger.warn("tap path=sensor rearm failed action=pass-through")
                    return@intercept chain.proceed()
                }
                scheduleRearmCheck()
                null
            } else {
                Logger.info("tap path=sensor phase=second trigger=${touchTrigger != null}")
                chain.proceed()
            }
        }
    }
    if (sensor != null) hookTriggerSensor(sensor)
    return true
}

private fun Class<*>.methodUpward(
    name: String,
    argCount: Int,
): Method? =
    generateSequence(this) { it.superclass }
        .firstNotNullOfOrNull { type ->
            type.declaredMethods
                .firstOrNull { it.name == name && it.parameterCount == argCount }
                ?.apply { isAccessible = true }
        }

private fun matchesTrigger(value: Any?): Boolean {
    if (value == null) return false
    val field =
        pulseReasonField
            ?: runCatching {
                value.javaClass.findFieldUpward("mPulseReason")?.also { pulseReasonField = it }
            }.getOrNull()
            ?: return false
    return runCatching { field.getInt(value) == REASON_SENSOR_TAP }.getOrDefault(false)
}

private fun captureTrigger(source: Any?) {
    val trigger = findTrigger(source)
    if (trigger == null) {
        if (!warnNoTrigger) {
            warnNoTrigger = true
            Logger.warn(
                "touch trigger not found tweak=$TWEAK" +
                    Logger.field("source", source?.javaClass?.simpleName),
            )
        }
        return
    }
    if (touchTrigger !== trigger) {
        Logger.info("touch trigger refreshed tweak=$TWEAK source=doze")
    }
    touchTrigger = trigger
    warnNoTrigger = false
}

// DozeTriggers -> mDozeSensors -> mTriggerSensors[]. Walking the live graph keeps
// the reference valid across DozeSensors rebuilds and module hot reloads, where a
// constructor hook may have run for an object that is already gone.
private fun findTrigger(source: Any?): Any? {
    if (source == null) return null
    if (matchesTrigger(source)) return source
    val candidateArrays =
        listOf(
            readField(source, "mTriggerSensors"),
            readField(readField(source, "mDozeSensors"), "mTriggerSensors"),
        )
    return candidateArrays.firstNotNullOfOrNull { sensors ->
        when (sensors) {
            is Array<*> -> sensors.firstOrNull(::matchesTrigger)
            is Iterable<*> -> sensors.firstOrNull(::matchesTrigger)
            else -> null
        }
    }
}

private fun readField(
    instance: Any?,
    name: String,
): Any? =
    if (instance == null) {
        null
    } else {
        runCatching {
            instance.javaClass.findFieldUpward(name)?.get(instance)
        }.getOrNull()
    }

private fun XposedModule.hookTriggerSensor(sensor: Class<*>) {
    for (constructor in sensor.declaredConstructors) {
        hook(constructor).intercept { chain ->
            val result = chain.proceed()
            chain.thisObject?.let { instance ->
                if (matchesTrigger(instance)) {
                    touchTrigger = instance
                    warnNoTrigger = false
                    Logger.info("touch trigger captured tweak=$TWEAK source=ctor")
                }
            }
            result
        }
    }
}

private fun listenAgain(): Boolean {
    val trigger = touchTrigger
    val method = updateListening
    if (trigger == null || method == null) {
        if (!warnNoTrigger) {
            warnNoTrigger = true
            Logger.warn(
                "listen skipped tweak=$TWEAK reason=no-trigger" +
                    Logger.field("trigger", trigger != null) +
                    Logger.field("method", method != null),
            )
        }
        return false
    }
    return try {
        method.invoke(trigger)
        // updateListening() only registers the sensor when it is requested and enabled.
        // If the sensor is not actually listening after the call, swallowing this tap
        // would make tap-to-wake dead until the next SystemUI restart.
        val registered = readBooleanField(trigger, "mRegistered") ?: true
        if (!registered) {
            Logger.warn("listen skipped tweak=$TWEAK reason=not-registered trigger=$trigger")
        }
        registered
    } catch (e: Exception) {
        Logger.warn("listen failed tweak=$TWEAK reason=${e.detail()}", e)
        false
    } catch (e: LinkageError) {
        Logger.warn("listen failed tweak=$TWEAK reason=${e.detail()}", e)
        false
    }
}

private fun scheduleRearmCheck() {
    val check =
        Runnable {
            if (!switch.enabled || !sensorGate.pending) return@Runnable
            val trigger = touchTrigger ?: return@Runnable
            val registered = readBooleanField(trigger, "mRegistered") ?: return@Runnable
            if (registered) return@Runnable
            Logger.warn("rearm retry tweak=$TWEAK trigger=$trigger")
            listenAgain()
        }
    mainHandler.postDelayed(check, REARM_RETRY_MS)
}

private fun readBooleanField(
    instance: Any,
    name: String,
): Boolean? =
    runCatching {
        instance.javaClass.findFieldUpward(name)?.getBoolean(instance)
    }.getOrNull()

private fun resetDoubleTap() {
    mainHandler.post {
        sensorGate.clear()
        gestureGate.clear()
    }
}

// Tracks a two-tap sequence on one input path. The first tap is swallowed and
// the window opens; a tap inside the window is allowed through. elapsedRealtime
// is used instead of uptime so a window that spans a suspend expires correctly.
private class TapGate(
    private val path: String,
) {
    @Volatile private var since = 0L

    @Volatile private var window = DOUBLE_TAP_WINDOW_MS

    private var reset: Runnable? = null

    val pending: Boolean
        get() = since != 0L

    /** @return true when this tap completes a double tap and must be handled normally. */
    fun acceptTap(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (since != 0L) {
            val age = now - since
            if (age in 0..window) {
                Logger.info("tap path=$path phase=second age=${age}ms")
                clear()
                return true
            }
            Logger.info("tap path=$path phase=expired age=${age}ms window=${window}ms")
            clear()
        }
        since = now
        window = DOUBLE_TAP_WINDOW_MS
        val runnable =
            Runnable {
                Logger.info("tap path=$path phase=timeout window=$window")
                since = 0L
                reset = null
            }
        reset?.let(mainHandler::removeCallbacks)
        reset = runnable
        mainHandler.postDelayed(runnable, window)
        Logger.info("tap path=$path phase=first window=${window}ms")
        return false
    }

    fun extend(ms: Long) {
        if (since == 0L) return
        window = ms
        val runnable = reset ?: return
        mainHandler.removeCallbacks(runnable)
        mainHandler.postDelayed(runnable, ms)
        Logger.info("tap path=$path phase=extended window=${ms}ms")
    }

    fun clear() {
        reset?.let(mainHandler::removeCallbacks)
        reset = null
        since = 0L
    }
}
