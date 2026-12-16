package dev.freefall.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.text.InputType

/** No event history, no server and no exported command receiver. Only the
 * active foreground session can request input after its local approval UI. */
class TouchService : AccessibilityService() {
    companion object {
        var instance: TouchService? = null
            private set
    }

    data class Window(val pkg: String, val id: Int, val revision: Long, val field: Node?)
    private var revision = 0L

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() != packageName) revision++
    }
    override fun onInterrupt() { revision++ }
    override fun onDestroy() {
        if (instance === this) {
            instance = null
            SessionService.current?.touchLost()
        }
        super.onDestroy()
    }

    fun target(action: Action): Window? {
        if (SessionService.current?.allowTouch != true ||
            getSystemService(KeyguardManager::class.java).isDeviceLocked) return null
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString() ?: return null
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui" ||
            pkg.endsWith(".permissioncontroller") || pkg.endsWith(".packageinstaller") ||
            pkg.endsWith(".settings") || pkg.endsWith(".systemui")) return null
        // Touch dispatch uses screen coordinates. Decline a target outside the
        // foreground app, including the other half of a split-screen layout.
        val bounds = Rect().also { root.getBoundsInScreen(it) }
        fun outside(point: Point) = !bounds.contains(point.x, point.y)
        if (action is Action.Tap && outside(action.at) ||
            action is Action.Swipe && (outside(action.from) || outside(action.to))) return null
        val focus = root.findFocus(Node.FOCUS_INPUT)
        val input = focus?.inputType ?: 0
        val variation = input and InputType.TYPE_MASK_VARIATION
        if (focus?.isPassword == true || when (input and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }) return null
        val needsField = action is Action.Type || action is Action.Key && action.key in setOf("backspace","enter","return")
        if (needsField && (focus == null || focus.packageName?.toString() != pkg ||
            !focus.isVisibleToUser || !focus.isEditable || !focus.isEnabled)) return null
        return Window(pkg, root.windowId, revision, if (needsField) focus else null)
    }

    fun applyApproved(action: Action, approval: Approval<Window>, screen: Screen, done: (Boolean) -> Unit) {
        val now = target(action)
        if (!approval.accept(instance === this, now, SystemClock.elapsedRealtime()) || now == null) return done(false)
        when (action) {
            is Action.Tap -> gesture(action.at, null, screen, done)
            is Action.Swipe -> gesture(action.from, action.to, screen, done)
            is Action.Type -> done(edit(now.field ?: return done(false), action.value))
            is Action.Key -> done(when (action.key) {
                "back", "escape" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                "enter", "return" -> Build.VERSION.SDK_INT >= 30 &&
                    now.field?.performAction(Node.AccessibilityAction.ACTION_IME_ENTER.id) == true
                "backspace" -> now.field?.let { edit(it, null) } ?: false
                else -> false
            })
        }
    }

    private fun edit(field: Node, insert: String?): Boolean {
        if (field.isPassword || !field.isEditable || !field.isFocused) return false
        val text = field.text?.toString().orEmpty().takeUnless { field.isShowingHintText }.orEmpty()
        var start = field.textSelectionStart
        val end = field.textSelectionEnd
        if (start !in 0..text.length || end !in start..text.length) {
            return text.isEmpty() && insert != null && setText(field, insert, insert.length)
        }
        if (insert == null && start == end) {
            if (start == 0) return false
            start = text.offsetByCodePoints(start, -1)
        }
        return setText(field, text.replaceRange(start, end, insert.orEmpty()), start + insert.orEmpty().length)
    }

    private fun setText(field: Node, value: String, cursor: Int): Boolean {
        val changed = field.performAction(Node.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        })
        if (changed) field.performAction(Node.ACTION_SET_SELECTION, Bundle().apply {
            putInt(Node.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(Node.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        })
        return changed
    }

    private fun gesture(a: Point, b: Point?, screen: Screen, done: (Boolean) -> Unit) {
        val top = (resources.displayMetrics.density * 32).toInt()
        val bottom = screen.height - (resources.displayMetrics.density * 48).toInt()
        if (a.y !in top until bottom || b != null && b.y !in top until bottom) return done(false)
        val path = Path().apply {
            moveTo(a.x.toFloat(), a.y.toFloat())
            if (b != null) lineTo(b.x.toFloat(), b.y.toFloat())
        }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(
            path, 0L, if (b == null) 65 else 360)).build()
        if (!dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) { done(true) }
            override fun onCancelled(gestureDescription: GestureDescription) { done(false) }
        }, null)) done(false)
    }
}
