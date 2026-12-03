package eu.hxreborn.pixelinjector.xposed.hook.systemui

import android.os.Build
import android.widget.TextView
import eu.hxreborn.pixelinjector.Target
import eu.hxreborn.pixelinjector.prefs.Prefs
import eu.hxreborn.pixelinjector.util.detail
import eu.hxreborn.pixelinjector.util.findFieldUpward
import eu.hxreborn.pixelinjector.util.optionalField
import eu.hxreborn.pixelinjector.util.optionalMethod
import eu.hxreborn.pixelinjector.util.resolving
import eu.hxreborn.pixelinjector.util.signature
import eu.hxreborn.pixelinjector.xposed.Logger
import eu.hxreborn.pixelinjector.xposed.Switch
import eu.hxreborn.pixelinjector.xposed.Tweak
import eu.hxreborn.pixelinjector.xposed.module
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method

private const val TWEAK = "HideCarrierText"
private const val CONTROLLER = "com.android.keyguard.CarrierTextController"

@Volatile private var current: CarrierBindings? = null

@Volatile private var controller: Any? = null

@Volatile private var hookedUpdate: Method? = null

private val switch = Switch(Prefs.HIDE_CARRIER_TEXT) { applyEnabled() }

internal val hideCarrierText =
    Tweak(
        key = TWEAK,
        targets = setOf(Target.SYSTEMUI),
        prefs = listOf(switch),
        install = XposedModule::installHideCarrierText,
        saveState = { controller },
        restoreState = { saved -> current?.onControllerReady(saved) },
    )

private class CarrierBindings(
    private val viewField: Field,
    private val callbackField: Field?,
    private val managerField: Field?,
    val readyMethods: List<Method>,
) {
    fun onControllerReady(value: Any?) {
        if (value == null) return
        controller = value
        hookCallback(value)
        applyEnabled()
    }

    fun apply() {
        val value = controller ?: return
        val view = runCatching { viewField.get(value) as? TextView }.getOrNull() ?: return
        view.post {
            if (switch.enabled) {
                if (view.text.isNotEmpty()) view.text = ""
            } else {
                refresh(value)
            }
        }
    }

    private fun hookCallback(value: Any) {
        val callback = callbackField?.let { runCatching { it.get(value) }.getOrNull() } ?: return
        val update = callback.javaClass.optionalMethod("updateCarrierInfo") ?: return
        if (update == hookedUpdate) return
        val hook =
            runCatching { module.hook(update) }.getOrElse {
                Logger.warn("callback hook failed tweak=$TWEAK reason=${it.detail()}", it)
                return
            }
        hook.intercept { chain ->
            if (switch.enabled) null else chain.proceed()
        }
        hookedUpdate = update
    }

    private fun refresh(value: Any) {
        val manager = managerField?.let { runCatching { it.get(value) }.getOrNull() } ?: return
        try {
            manager.javaClass.optionalMethod("updateCarrierText", 0)?.invoke(manager)
        } catch (e: Exception) {
            Logger.warn("refresh failed tweak=$TWEAK reason=${e.detail()}", e)
        } catch (e: LinkageError) {
            Logger.warn("refresh failed tweak=$TWEAK reason=${e.detail()}", e)
        }
    }

    companion object {
        fun resolve(cl: ClassLoader): CarrierBindings {
            val type = cl.loadClass(CONTROLLER)
            val view =
                type.findFieldUpward("mView")
                    ?: throw NoSuchFieldException("$CONTROLLER.mView")
            val callback = type.optionalField("mCarrierTextCallback", "carrierTextCallback")
            val manager = type.optionalField("mCarrierTextManager", "carrierTextManager")
            val ready =
                type.declaredMethods
                    .filter { it.name == "onInit" || it.name == "onViewAttached" }
                    .filter { it.parameterCount == 0 }
                    .onEach { it.isAccessible = true }
            return CarrierBindings(view, callback, manager, ready)
        }
    }
}

private fun applyEnabled() {
    current?.apply()
}

private fun XposedModule.installHideCarrierText(cl: ClassLoader): Boolean {
    val bindings =
        resolving { CarrierBindings.resolve(cl) }.getOrElse {
            Logger.error(
                "target not found tweak=$TWEAK member=$CONTROLLER build=${Build.ID} " +
                    "reason=${it.detail()}",
            )
            return false
        }
    Logger.info(
        "resolved tweak=$TWEAK members=" +
            (bindings.readyMethods.map { it.signature() } + CONTROLLER).joinToString(","),
    )
    hookedUpdate = null
    current = bindings
    if (bindings.readyMethods.isEmpty()) {
        Logger.warn("ready hooks missing tweak=$TWEAK member=$CONTROLLER")
    }
    bindings.readyMethods.forEach { method ->
        hook(method).intercept { chain ->
            val result = chain.proceed()
            bindings.onControllerReady(chain.thisObject)
            result
        }
    }
    cl.loadClass(CONTROLLER).declaredConstructors.forEach { constructor ->
        hook(constructor).intercept { chain ->
            val result = chain.proceed()
            bindings.onControllerReady(chain.thisObject)
            result
        }
    }
    return true
}
