package com.mdmesh.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Path
import android.os.SystemClock
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

internal data class InputWindow(val activity: String, val id: Int)

/** A new foreground window cannot inherit the previous window's grant. */
internal class WindowGrant {
    private var approvedAt: Long? = null
    private var target: InputWindow? = null

    fun reset(now: Long?) {
        target = null
        approvedAt = now
    }

    fun observe(window: InputWindow?, eventTime: Long): Boolean {
        val start = approvedAt
        if (start == null || eventTime < start) return true
        if (target == null && window != null && window.id >= 0) target = window
        val same = target == null || target == window
        if (!same) reset(null)
        return same
    }

    fun allowsInput() = target != null
}

/** No accessibility tree, text, key logging or screen capture. Only an approved live session may send a stroke. */
class InputInjectionService : AccessibilityService() {
    private val grant = WindowGrant()

    override fun onServiceConnected() {
        current = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        val name = event?.className?.toString()
        val external = pkg != null && pkg != packageName
        val window = if (event?.displayId == Display.DEFAULT_DISPLAY && external && name != null
        ) ordinaryWindow(ComponentName(pkg, name), event.windowId) else null
        if (!grant.observe(window, event?.eventTime ?: SystemClock.uptimeMillis())) SupportService.revoke()
    }

    private fun ordinaryWindow(component: ComponentName, id: Int): InputWindow? = runCatching {
        val pkg = component.packageName
        val activity = packageManager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
        val flags = activity.applicationInfo.flags
        val system = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        if (flags and system == 0 && packageManager.getLaunchIntentForPackage(pkg) != null) {
            InputWindow(component.flattenToString(), id)
        } else null
    }.getOrNull()

    override fun onInterrupt() {
        grant.reset(null)
        SupportService.revoke()
    }

    override fun onDestroy() {
        if (current === this) {
            current = null
            onInterrupt()
        }
        super.onDestroy()
    }

    private fun stroke(packet: JSONObject) {
        if (!grant.allowsInput()) return
        val metrics = getSystemService(WindowManager::class.java).maximumWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or
                WindowInsets.Type.mandatorySystemGestures(),
        )
        fun axis(key: String, extent: Int): Float {
            val value = packet.getDouble(key)
            require(value in 0.0..1.0)
            return (value * (extent - 1)).toFloat()
        }
        val duration = packet.getLong("duration")
        require(duration in MIN_STROKE_MS..MAX_STROKE_MS)
        val x = axis("x", bounds.width())
        val y = axis("y", bounds.height())
        val toX = axis("toX", bounds.width())
        val toY = axis("toY", bounds.height())
        val insideX = minOf(x, toX) >= insets.left && maxOf(x, toX) < bounds.width() - insets.right
        val insideY = minOf(y, toY) >= insets.top && maxOf(y, toY) < bounds.height() - insets.bottom
        if (!insideX || !insideY) return
        val path = Path().apply { moveTo(x, y); lineTo(toX, toY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        dispatchGesture(gesture, null, null)
    }

    internal companion object {
        private const val MIN_STROKE_MS = 50L
        private const val MAX_STROKE_MS = 800L
        private var current: InputInjectionService? = null
        fun ready() = current != null
        fun resetWindow(approved: Boolean = false) {
            current?.grant?.reset(if (approved) SystemClock.uptimeMillis() else null)
        }
        fun perform(packet: JSONObject) = current?.stroke(packet)
    }
}
