package eu.hxreborn.pixelinjector.xposed.hook.systemui

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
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
import eu.hxreborn.pixelinjector.xposed.hook.SleepTrigger
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

private const val TWEAK = "DoubleTapSleepLockscreen"
private const val PULSING_LISTENER = "com.android.systemui.shade.PulsingGestureListener"
private const val PANEL = "com.android.systemui.shade.NotificationPanelViewController"
private const val SCENE_ROOT = "com.android.systemui.scene.ui.view.SceneWindowRootView"
private const val SHADE_ROOT = "com.android.systemui.shade.NotificationShadeWindowView"
private const val SLEEP_DEBOUNCE_MS = 500L

@Volatile private var current: SleepBindings? = null

@Volatile private var panel: Any? = null

private val trigger = SleepTrigger(TWEAK, viaRoot = false, haptic = false)
private val switch = Switch(Prefs.DOUBLE_TAP_SLEEP_LOCKSCREEN)

internal val doubleTapSleepLockscreen =
    Tweak(
        key = TWEAK,
        targets = setOf(Target.SYSTEMUI),
        prefs = listOf(switch),
        install = XposedModule::installDoubleTapSleepLockscreen,
    )

private class SleepBindings(
    private val controllerField: Field?,
    private val isDozing: Method?,
    private val panelExpanded: Method?,
    private val panelBouncer: Field?,
) {
    private val detectors = WeakHashMap<View, GestureDetector>()

    @Volatile private var lastSleepAt = 0L

    fun shouldSleep(listener: Any?): Boolean {
        if (isDozing(listener)) return false
        if (panelBlocking()) return false
        val context = applicationContext() ?: return false
        if (context.getSystemService(PowerManager::class.java)?.isInteractive != true) return false
        return context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    }

    fun sleep(
        listener: Any? = null,
        context: Context? = null,
    ) {
        val target = context ?: (listener as? View)?.context ?: applicationContext() ?: return
        val now = SystemClock.uptimeMillis()
        if (now - lastSleepAt < SLEEP_DEBOUNCE_MS) return
        lastSleepAt = now
        trigger.sleep(target)
    }

    fun handleTouch(
        view: View,
        event: MotionEvent,
    ) {
        val detector = detectors.getOrPut(view) { detector(view.context) }
        detector.onTouchEvent(event)
    }

    private fun detector(context: Context): GestureDetector =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (current?.shouldSleep(null) == true) sleep(context = context)
                    return true
                }
            },
        )

    private fun isDozing(listener: Any?): Boolean {
        val controller =
            controllerField?.let { field ->
                listener?.let { value -> runCatching { field.get(value) }.getOrNull() }
            } ?: return false
        return isDozing?.let { runCatching { it.invoke(controller) }.getOrNull() as? Boolean }
            ?: false
    }

    private fun panelBlocking(): Boolean {
        val value = panel ?: return false
        val expanded =
            panelExpanded?.let { runCatching { it.invoke(value) }.getOrNull() as? Boolean } ?: false
        val bouncer =
            panelBouncer?.let { runCatching { it.getBoolean(value) }.getOrNull() } ?: false
        return expanded || bouncer
    }
}

private fun XposedModule.installDoubleTapSleepLockscreen(cl: ClassLoader): Boolean {
    val listener = orNullIfMissing { cl.loadClass(PULSING_LISTENER) }
    val doubleTapEvent = listener?.optionalMethod("onDoubleTapEvent", 0)
    val controllerField =
        listener?.optionalField(
            "statusBarStateController",
            "mStatusBarStateController",
        )
    val isDozing = controllerField?.type?.optionalMethod("isDozing", 0)
    val panelClass = orNullIfMissing { cl.loadClass(PANEL) }
    val panelExpanded = panelClass?.optionalMethod("isShadeFullyExpanded", 0)
    val panelBouncer = panelClass?.optionalField("mBouncerShowing")
    val rootClass =
        orNullIfMissing { cl.loadClass(SCENE_ROOT) }
            ?: orNullIfMissing { cl.loadClass(SHADE_ROOT) }
    val rootDispatch =
        rootClass?.optionalMethod("dispatchTouchEvent", 1)?.takeIf {
            it.parameterTypes.contentEquals(arrayOf(MotionEvent::class.java))
        }
    if (doubleTapEvent == null && rootDispatch == null) {
        Logger.error(
            "target not found tweak=$TWEAK member=PulsingGestureListener/ShadeWindow " +
                "build=${Build.ID} reason=no-method",
        )
        return false
    }
    val bindings = SleepBindings(controllerField, isDozing, panelExpanded, panelBouncer)
    current = bindings
    Logger.info(
        "resolved tweak=$TWEAK members=" +
            listOfNotNull(doubleTapEvent?.signature(), rootDispatch?.signature()).joinToString(","),
    )
    if (doubleTapEvent != null) {
        hook(doubleTapEvent).intercept { chain ->
            if (switch.enabled && bindings.shouldSleep(chain.thisObject)) {
                bindings.sleep(chain.thisObject)
            }
            chain.proceed()
        }
    }
    if (rootDispatch != null && doubleTapEvent == null) {
        hook(rootDispatch).intercept { chain ->
            val view = chain.thisObject as? View ?: return@intercept chain.proceed()
            if (switch.enabled) {
                runCatching {
                    bindings.handleTouch(view, chain.getArg(0) as MotionEvent)
                }.onFailure {
                    Logger.error("gesture failed tweak=$TWEAK reason=${it.detail()}", it)
                }
            }
            chain.proceed()
        }
    }
    if (panelClass != null) {
        for (constructor in panelClass.declaredConstructors) {
            hook(constructor).intercept { chain ->
                val result = chain.proceed()
                chain.thisObject?.let { panel = it }
                result
            }
        }
    }
    return true
}

private fun applicationContext(): Context? =
    runCatching {
        Class
            .forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()
