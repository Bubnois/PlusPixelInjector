package eu.hxreborn.pixelinjector.xposed.hook.systemui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.TextView
import eu.hxreborn.pixelinjector.Target
import eu.hxreborn.pixelinjector.prefs.Prefs
import eu.hxreborn.pixelinjector.util.optionalField
import eu.hxreborn.pixelinjector.util.optionalMethod
import eu.hxreborn.pixelinjector.util.reason
import eu.hxreborn.pixelinjector.util.signature
import eu.hxreborn.pixelinjector.xposed.Logger
import eu.hxreborn.pixelinjector.xposed.Switch
import eu.hxreborn.pixelinjector.xposed.Tweak
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.WeakHashMap

private const val TWEAK = "NotificationFooter"
private const val FOOTER_CLASS =
    "com.android.systemui.statusbar.notification.footer.ui.view.FooterView"
private const val OLD_FOOTER_CLASS =
    "com.android.systemui.statusbar.notification.row.FooterView"
private const val SECTION_CLASS =
    "com.android.systemui.statusbar.notification.stack.SectionHeaderView"
private const val STACK_CLASS = "NotificationStackScrollLayout"
private const val KEY_CONTAINER = "container"
private const val KEY_BUTTONS = "buttons"
private const val KEY_SILENT = "silent"

private val transparentFilter =
    PorterDuffColorFilter(Color.TRANSPARENT, PorterDuff.Mode.SRC_ATOP)

private enum class FooterButton {
    CLEAR,
    HISTORY,
    SETTINGS,
}

private inline fun <T> guarded(
    action: String,
    default: T,
    block: () -> T,
): T =
    try {
        block()
    } catch (e: Exception) {
        Logger.warn("$action failed tweak=$TWEAK reason=${e.reason()}", e)
        default
    } catch (e: LinkageError) {
        Logger.warn("$action failed tweak=$TWEAK reason=${e.reason()}", e)
        default
    }

@Volatile private var current: FooterBindings? = null

private val switch = Switch(Prefs.NOTIFICATION_FOOTER) { current?.apply() }
private val hideClear = Switch(Prefs.NOTIFICATION_FOOTER_HIDE_CLEAR) { current?.apply() }
private val hideHistory = Switch(Prefs.NOTIFICATION_FOOTER_HIDE_HISTORY) { current?.apply() }
private val hideSettings = Switch(Prefs.NOTIFICATION_FOOTER_HIDE_SETTINGS) { current?.apply() }
private val hideSilent = Switch(Prefs.NOTIFICATION_FOOTER_HIDE_SILENT) { current?.apply() }

internal val notificationFooter =
    Tweak(
        key = TWEAK,
        targets = setOf(Target.SYSTEMUI),
        prefs = listOf(switch, hideClear, hideHistory, hideSettings, hideSilent),
        saveState = { current?.carry() },
        restoreState = { current?.restoreLive(it) },
        install = XposedModule::installNotificationFooter,
    )

// Same hiding method as Iconify: zero the size, force INVISIBLE and pin it on
// every draw, because SystemUI rebinds the footer and resets the views.
private class ViewHider(
    val view: View,
) {
    private var hidden = false
    private var captured = false
    private var width = 0
    private var height = 0
    private var visibility = View.VISIBLE
    private var textColors: ColorStateList? = null
    private var colorFilter: ColorFilter? = null
    private var drawAdded = false

    private val drawListener = ViewTreeObserver.OnDrawListener { if (hidden) applyHidden() }
    private val layoutListener =
        View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (hidden) applyHidden() }
    private val attachListener =
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                guarded("attach", Unit) {
                    v.post { if (hidden && v.isAttachedToWindow) addDrawListener() }
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                removeDrawListener()
            }
        }

    fun apply(hide: Boolean) {
        guarded("post", Unit) {
            view.post {
                if (hide == hidden) {
                    if (hide) applyHidden()
                    return@post
                }
                hidden = hide
                if (hide) {
                    capture()
                    addListeners()
                    applyHidden()
                } else {
                    removeListeners()
                    restore()
                }
            }
        }
    }

    private fun capture() {
        if (captured) return
        captured = true
        view.layoutParams?.let {
            width = it.width
            height = it.height
        }
        visibility = view.visibility
        if (view is TextView) textColors = view.textColors
        if (view is ImageView) colorFilter = view.colorFilter
    }

    private fun applyHidden() =
        guarded("hide", Unit) {
            view.layoutParams?.let { params ->
                if (params.width != 0 || params.height != 0) {
                    params.width = 0
                    params.height = 0
                    view.layoutParams = params
                }
            }
            if (view.visibility != View.INVISIBLE) view.visibility = View.INVISIBLE
            if (view is TextView) view.setTextColor(Color.TRANSPARENT)
            if (view is ImageView && view.colorFilter !== transparentFilter) {
                view.colorFilter = transparentFilter
            }
        }

    private fun restore() =
        guarded("restore", Unit) {
            if (!captured) return@guarded
            view.layoutParams?.let { params ->
                params.width = width
                params.height = height
                view.layoutParams = params
            }
            if (view.visibility != visibility) view.visibility = visibility
            if (view is TextView) textColors?.let { view.setTextColor(it) }
            if (view is ImageView) view.colorFilter = colorFilter
            captured = false
        }

    private fun addListeners() =
        guarded("listen", Unit) {
            view.addOnLayoutChangeListener(layoutListener)
            view.addOnAttachStateChangeListener(attachListener)
            if (view.isAttachedToWindow) view.post { if (hidden) addDrawListener() }
        }

    private fun removeListeners() =
        guarded("unlisten", Unit) {
            view.removeOnLayoutChangeListener(layoutListener)
            view.removeOnAttachStateChangeListener(attachListener)
            removeDrawListener()
        }

    private fun addDrawListener() =
        guarded("attach-draw", Unit) {
            if (drawAdded) return@guarded
            val observer = view.viewTreeObserver
            if (!observer.isAlive) return@guarded
            observer.addOnDrawListener(drawListener)
            drawAdded = true
        }

    private fun removeDrawListener() =
        guarded("detach-draw", Unit) {
            if (!drawAdded) return@guarded
            val observer = view.viewTreeObserver
            if (observer.isAlive) observer.removeOnDrawListener(drawListener)
            drawAdded = false
        }
}

// Iconify's silent-header setting: GONE and an OnDrawListener that pins it.
private class SectionHider(
    val view: View,
) {
    private var applied = false
    private var original = View.VISIBLE
    private var drawAdded = false

    private val drawListener = ViewTreeObserver.OnDrawListener { if (applied) applyGone() }
    private val attachListener =
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                guarded("section-attach", Unit) {
                    v.post { if (applied && v.isAttachedToWindow) addDrawListener() }
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                removeDrawListener()
            }
        }

    fun apply(hide: Boolean) {
        guarded("section-post", Unit) {
            view.post {
                if (hide == applied) {
                    if (hide) applyGone()
                    return@post
                }
                applied = hide
                if (hide) {
                    original = view.visibility
                    guarded("section-listen", Unit) {
                        view.addOnAttachStateChangeListener(attachListener)
                    }
                    if (view.isAttachedToWindow) view.post { if (applied) addDrawListener() }
                    applyGone()
                } else {
                    removeDrawListener()
                    guarded("section-unlisten", Unit) {
                        view.removeOnAttachStateChangeListener(attachListener)
                    }
                    if (view.visibility != original) view.visibility = original
                }
            }
        }
    }

    private fun applyGone() =
        guarded("section-hide", Unit) {
            if (view.visibility != View.GONE) view.visibility = View.GONE
        }

    private fun addDrawListener() =
        guarded("section-draw", Unit) {
            if (drawAdded) return@guarded
            val observer = view.viewTreeObserver
            if (!observer.isAlive) return@guarded
            observer.addOnDrawListener(drawListener)
            drawAdded = true
        }

    private fun removeDrawListener() =
        guarded("section-undraw", Unit) {
            if (!drawAdded) return@guarded
            val observer = view.viewTreeObserver
            if (observer.isAlive) observer.removeOnDrawListener(drawListener)
            drawAdded = false
        }
}

private class FooterBindings(
    footerClass: Class<*>,
) {
    private val buttons = WeakHashMap<View, FooterButton>()
    private val silent = WeakHashMap<View, SectionHider>()
    private val hiders = WeakHashMap<View, ViewHider>()
    private val fields = buttonFields(footerClass)
    private var container: View? = null
    private var containerHider: ViewHider? = null

    fun onFooterInflated(footer: View) {
        val found = ArrayList<Pair<View, FooterButton>>()
        scanButtons(footer, found)
        fields.forEach { (field, button) ->
            guarded("field", Unit) {
                (field.get(footer) as? View)?.let { found.add(it to button) }
            }
        }
        val distinct = found.distinctBy { it.first }
        if (distinct.isEmpty()) {
            Logger.warn("footer buttons not found tweak=$TWEAK")
        }
        if (container == null) {
            val parent = distinct.firstOrNull()?.first?.parent as? View
            val safe = parent?.takeUnless { STACK_CLASS in it.javaClass.name } ?: footer
            container = safe
            containerHider = ViewHider(safe)
        }
        distinct.forEach { (view, button) ->
            buttons[view] = button
            hiders.getOrPut(view) { ViewHider(view) }
        }
        apply()
    }

    fun onFooterUpdated(footer: View) {
        val found = ArrayList<Pair<View, FooterButton>>()
        scanButtons(footer, found)
        fields.forEach { (field, button) ->
            guarded("field", Unit) {
                (field.get(footer) as? View)?.let { found.add(it to button) }
            }
        }
        found.distinctBy { it.first }.forEach { (view, button) ->
            buttons[view] = button
            hiders.getOrPut(view) { ViewHider(view) }
        }
        if (container == null) {
            container = footer
            containerHider = ViewHider(footer)
        }
        apply()
    }

    fun onSectionInflated(section: View) {
        silent.getOrPut(section) { SectionHider(section) }
        apply()
    }

    private fun scanButtons(
        root: View,
        found: MutableList<Pair<View, FooterButton>>,
    ) {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            val name =
                guarded("resource-name", "") {
                    view.resources.getResourceEntryName(view.id)
                }
            val label =
                when (view) {
                    is TextView -> view.text?.toString().orEmpty()
                    else -> view.contentDescription?.toString().orEmpty()
                }
            val button =
                when {
                    "dismiss" in name ||
                        "clear" in name ||
                        label.contains("clear all", true) -> FooterButton.CLEAR

                    "history" in name ||
                        "manage" in name ||
                        label.contains("history", true) ||
                        label.contains("manage", true) -> FooterButton.HISTORY

                    "settings" in name ||
                        label.equals("settings", true) -> FooterButton.SETTINGS

                    else -> null
                }
            if (button != null) found.add(view to button)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
    }

    fun apply() {
        val enabled = switch.enabled
        val allSelected =
            hideClear.enabled && hideHistory.enabled && hideSettings.enabled
        // Default path is the proven Iconify one: hide the whole button row.
        val hideContainer = enabled && (allSelected || buttons.isEmpty())
        containerHider?.apply(hideContainer)
        val allowIndividual = enabled && !hideContainer
        hiders.forEach { (view, hider) ->
            val button = buttons[view] ?: return@forEach
            hider.apply(allowIndividual && shouldHide(button))
        }
        silent.values.forEach { it.apply(enabled && hideSilent.enabled) }
    }

    private fun shouldHide(button: FooterButton): Boolean =
        when (button) {
            FooterButton.CLEAR -> hideClear.enabled
            FooterButton.HISTORY -> hideHistory.enabled
            FooterButton.SETTINGS -> hideSettings.enabled
        }

    // Only JDK/framework types here: a custom class would be loaded by the old
    // module classloader and break hot reload on restore.
    fun carry(): Any? {
        val view = container ?: return null
        val state = HashMap<String, Any?>()
        state[KEY_CONTAINER] = view
        state[KEY_BUTTONS] = HashMap(buttons.mapValues { it.value.name })
        state[KEY_SILENT] = ArrayList<View>(silent.keys)
        return state
    }

    fun restoreLive(saved: Any?) {
        val state = saved as? Map<*, *> ?: return
        container = state[KEY_CONTAINER] as? View
        container?.let { containerHider = ViewHider(it) }
        (state[KEY_BUTTONS] as? Map<*, *>)?.forEach { (key, value) ->
            val view = key as? View ?: return@forEach
            val name = value as? String ?: return@forEach
            val button = runCatching { FooterButton.valueOf(name) }.getOrNull() ?: return@forEach
            buttons[view] = button
            hiders.getOrPut(view) { ViewHider(view) }
        }
        (state[KEY_SILENT] as? List<*>)?.forEach { entry ->
            (entry as? View)?.let { silent.getOrPut(it) { SectionHider(it) } }
        }
        apply()
    }
}

private fun buttonFields(footerClass: Class<*>): List<Pair<Field, FooterButton>> =
    listOf(
        footerClass.upwardField("mClearAllButton", "mDismissButton") to FooterButton.CLEAR,
        footerClass.upwardField(
            "mHistoryButton",
            "mManageOrHistoryButton",
            "mManageButton",
        ) to FooterButton.HISTORY,
        footerClass.upwardField("mSettingsButton") to FooterButton.SETTINGS,
    ).mapNotNull { (field, button) -> field?.to(button) }

private fun Class<*>.upwardField(vararg names: String): Field? =
    generateSequence(this) { it.superclass }
        .firstNotNullOfOrNull { it.optionalField(*names) }

private fun Class<*>.inflateMethod(name: String = "onFinishInflate"): Method? =
    generateSequence(this) { it.superclass }
        .firstNotNullOfOrNull { it.optionalMethod(name, 0) }

private fun XposedModule.installNotificationFooter(cl: ClassLoader): Boolean {
    val footerClass =
        listOf(FOOTER_CLASS, OLD_FOOTER_CLASS).firstNotNullOfOrNull { name ->
            try {
                cl.loadClass(name)
            } catch (_: ClassNotFoundException) {
                null
            }
        }
    if (footerClass == null) {
        Logger.error(
            "target not found tweak=$TWEAK member=FooterView build=${Build.ID} reason=no-class",
        )
        return false
    }
    val inflate =
        footerClass.inflateMethod().also {
            if (it == null) {
                Logger.error(
                    "target not found tweak=$TWEAK member=onFinishInflate " +
                        "build=${Build.ID} reason=no-method",
                )
            }
        } ?: return false
    val sectionClass =
        try {
            cl.loadClass(SECTION_CLASS)
        } catch (_: ClassNotFoundException) {
            null
        }
    val sectionInflate = sectionClass?.inflateMethod()
    // SystemUI rebinds and recolours the footer on every shade update. Reapply
    // the per-button state there too, otherwise the buttons reappear later.
    val updateColors =
        footerClass.declaredMethods
            .filter { it.name.startsWith("updateColors") }
            .onEach { it.isAccessible = true }
    val bindings = FooterBindings(footerClass)
    current = bindings
    hook(inflate).intercept { chain ->
        chain.proceed()
        (chain.thisObject as? View)?.let(bindings::onFooterInflated)
    }
    updateColors.forEach { method ->
        hook(method).intercept { chain ->
            chain.proceed()
            (chain.thisObject as? View)?.let(bindings::onFooterUpdated)
        }
    }
    if (sectionInflate != null) {
        hook(sectionInflate).intercept { chain ->
            chain.proceed()
            (chain.thisObject as? View)?.let(bindings::onSectionInflated)
        }
    }
    Logger.info(
        "resolved tweak=$TWEAK members=" +
            (
                listOf(inflate.signature()) +
                    updateColors.map { it.signature() } +
                    listOfNotNull(sectionInflate?.signature())
            ).joinToString(","),
    )
    return true
}
