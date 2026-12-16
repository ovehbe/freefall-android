package dev.freefall.android

import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.WindowManager.LayoutParams as W
import android.widget.*
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min

private class Marks(context: Context, private val screen: Screen) : View(context) {
    private val lines = mutableListOf<Pair<Path, Paint>>()
    private val pos = IntArray(2)
    var target: Action? = null
        set(value) { field = value; invalidate() }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xffffcf67.toInt()
        strokeWidth = context.dp(3).toFloat()
        strokeCap = Paint.Cap.ROUND
    }

    fun clear() { lines.clear(); invalidate() }
    fun drawCommand(cmd: JSONObject) {
        val tool = cmd.getString("tool")
        require(tool.matches(Regex("pen[1-7]?|eraser")))
        val points = cmd.getJSONArray("points")
        require(points.length() in 1..6000)
        val path = Path()
        for (i in 0 until points.length()) {
            val pair = points.getString(i).split(',')
            val p = screen.project(Point(pair[0].trim().toInt(), pair[1].trim().toInt()))
            if (i == 0) path.moveTo(p.x.toFloat(), p.y.toFloat())
            else path.lineTo(p.x.toFloat(), p.y.toFloat())
        }
        if (lines.size == 100) lines.removeAt(0)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = cmd.optInt("size", 4).coerceIn(1,80) * screen.width.toFloat() / screen.videoWidth
            color = when (cmd.optString("color")) {
                "red" -> errorRed
                "yellow" -> Color.YELLOW
                "green" -> cyan
                "blue" -> accent
                "white" -> white
                "orange" -> 0xffff9640.toInt()
                else -> Color.CYAN
            }
            if (tool == "eraser") blendMode = BlendMode.CLEAR
        }
        lines.add(path to ink)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(pos)
        canvas.translate(-pos[0].toFloat(), -pos[1].toFloat())
        lines.forEach { (path, ink) -> canvas.drawPath(path, ink) }
        fun ring(p: Point) = canvas.drawCircle(p.x.toFloat(),p.y.toFloat(),context.dp(14).toFloat(),marker)
        when (val a = target) {
            is Action.Tap -> ring(a.at)
            is Action.Swipe -> {
                ring(a.from)
                canvas.drawLine(a.from.x.toFloat(),a.from.y.toFloat(),a.to.x.toFloat(),a.to.y.toFloat(),marker)
                canvas.drawCircle(a.to.x.toFloat(), a.to.y.toFloat(), context.dp(5).toFloat(), marker)
            }
            else -> Unit
        }
    }
}

class FloatingPanel(private val host: Context, private val screen: Screen, private val session: SessionService) {
    private val windows = host.getSystemService(WindowManager::class.java)
    private val type = if (host is TouchService) W.TYPE_ACCESSIBILITY_OVERLAY else W.TYPE_APPLICATION_OVERLAY
    private val marks = Marks(host, screen)
    private val edge = host.dp(8)
    private val timer = Handler(Looper.getMainLooper())
    private val card = host.line(true)
    private val width = min(310, (screen.width / host.resources.displayMetrics.density).toInt() - 24)
    private val layout = W(WRAP, WRAP, type,
        W.FLAG_NOT_FOCUSABLE or W.FLAG_NOT_TOUCH_MODAL or (if (session.local) 0 else W.FLAG_SECURE), PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        x = host.dp(12)
        y = host.dp(56)
        title = "Freefall controls"
    }
    private var expanded = true
    private var pending: ((Boolean) -> Unit)? = null
    private var message = "Preparing the screen…"
    private var review = ""
    private var active = false
    private val prefs = host.getSharedPreferences("controls", Context.MODE_PRIVATE)
    private var position = if (prefs.contains("panelX") && prefs.contains("panelY"))
        PanelPosition(prefs.getFloat("panelX",0f), prefs.getFloat("panelY",0f)) else null
    private var avoidTap: Point? = null
    private var dragging = false
    private var deferredMessage = false
    private var closed = false
    private val fold = Runnable {
        if (pending == null && !closed) { expanded = false; show() }
    }

    fun attach() {
        val ink = W(MATCH, MATCH, type, W.FLAG_NOT_FOCUSABLE or W.FLAG_NOT_TOUCHABLE or
            W.FLAG_LAYOUT_IN_SCREEN or W.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            layoutInDisplayCutoutMode = W.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (android.os.Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            if (type == W.TYPE_APPLICATION_OVERLAY) alpha = .65f
            title = "Freefall highlights"
        }
        windows.addView(marks, ink)
        card.elevation = host.dp(7).toFloat()
        card.layoutDirection = View.LAYOUT_DIRECTION_LTR
        card.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
        windows.addView(card, layout)
        show()
    }

    fun clear() = marks.clear()
    fun ink(cmd: JSONObject) = marks.drawCommand(cmd)

    fun say(text: String, connected: Boolean) {
        message = text
        active = connected
        if (dragging) deferredMessage = true
        else if (pending == null) { expanded = true; show() }
    }

    fun review(action: Action, text: String, answer: (Boolean) -> Unit) {
        if (dragging) return answer(false)
        check(pending == null)
        pending = answer
        marks.target = action
        review = text
        expanded = true
        avoidTap = (action as? Action.Tap)?.at
        show()
    }

    fun resolve(accepted: Boolean) {
        val callback = pending ?: return
        pending = null
        marks.target = null
        avoidTap = null
        card.visibility = View.INVISIBLE
        callback(accepted)
    }

    fun restore() {
        if (!closed) {
            card.visibility = View.VISIBLE
            expanded = false
            show()
        }
    }

    // Keep the interactive window inside the usable display, excluding system bars.
    @Suppress("DEPRECATION")
    private fun travel(): Point {
        val frame = Rect().also { card.getWindowVisibleDisplayFrame(it) }
        if (frame.isEmpty) frame.set(0,0,screen.width,screen.height)
        // An accessibility overlay can extend behind the navigation gesture handle.
        val insets = card.rootWindowInsets
        val nav = if (android.os.Build.VERSION.SDK_INT >= 30)
            insets?.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())?.bottom
            else insets?.stableInsetBottom
        frame.bottom = min(frame.bottom, screen.height - maxOf(nav ?: 0,host.dp(24)))
        return PanelPosition.travel(Point(frame.width(),frame.height()),
            Point(card.width + 2*edge,card.height + 2*edge))
    }

    private fun offset() = Point(layout.x - edge, layout.y - edge)

    private fun move(point: Point) {
        if (closed || offset() == point) return
        layout.x = point.x + edge
        layout.y = point.y + edge
        windows.updateViewLayout(card,layout)
    }

    private fun place() {
        if (closed || dragging || card.width == 0 || card.height == 0) return
        val room = travel()
        val home = position?.place(room) ?: Point(min(room.x,host.dp(4)), min(room.y,host.dp(48)))
        val target = avoidTap
        val y = if (target == null) home.y else if (target.y < screen.height/2) room.y else 0
        move(Point(home.x,y))
    }

    // Never dispatch a synthetic touch onto the floating controls or interrupt a drag.
    fun blocks(action: Action): Boolean {
        if (closed || dragging) return true
        if (!card.isShown) return false
        val start = when (action) {
            is Action.Tap -> action.at
            is Action.Swipe -> action.from
            else -> return false
        }
        val xy = IntArray(2)
        card.getLocationOnScreen(xy)
        return start.x in xy[0] until xy[0] + card.width && start.y in xy[1] until xy[1] + card.height
    }

    private fun toggle() {
        if (pending == null) { expanded = !expanded; show() }
    }

    private fun show() {
        if (closed) return
        timer.removeCallbacks(fold)
        val checking = pending != null
        card.removeAllViews()
        card.background = host.shape(0xfa101a2a.toInt(), if (expanded) 21 else 32,
            if (checking) 0xffffcf67.toInt() else 0xff335676.toInt())
        card.pad(if (expanded) 10 else 4, 4)
        val row = card.put(host.line(), if (expanded) width - 20 else WRAP)
        val handle = row.put(host.line().apply {
            contentDescription = "Freefall. Drag to move. Tap to fold or open."
            action { toggle() }
        }, if (expanded) 0 else WRAP, 44, weight=if (expanded) 1f else 0f)
        handle.put(ImageView(host).apply {
            setImageResource(R.drawable.mark)
            pad(7,7)
        }, 44, 44)
        if (expanded) {
            val title = when {
                checking -> "Review action"
                !active -> "Connecting"
                session.mode == TouchMode.ALWAYS -> when {
                    session.local -> "Local · Auto"
                    session.voice -> "Auto · Mic on"
                    else -> "Sharing · Auto"
                }
                session.local -> "Local test"
                session.voice -> "Sharing · Mic on"
                else -> "Sharing screen"
            }
            handle.put(host.label(title,14, if (checking) 0xffffcf67.toInt() else cyan, true),0,42,weight=1f)
        }
        handle.put(Icon(host,"grip",muted), if (expanded) 25 else 17, 24)
        bindDrag(handle)
        row.put(Icon(host,"stop",errorRed).apply {
            background = host.shape(0xff382333.toInt(), 20)
            contentDescription = "Stop session"
            filterTouchesWhenObscured = true
            action { session.finish("Session stopped.") }
            setPadding(host.dp(9),host.dp(9),host.dp(9),host.dp(9))
        },38,38,start=2)
        if (expanded) {
            val content = if (checking) review else message
            val scroller = ScrollView(host).apply {
                addView(host.label(content,15).apply { pad(7,5) })
            }
            card.put(scroller,width-20, if (content.length > 90 || content.count { it == '\n' } >= 3) 104 else WRAP)
            val actions = card.put(host.line(), width - 20, top=5)
            if (checking) {
                actions.put(host.button("Skip", raised) { resolve(false) }, 0,weight=1f)
                val allow = actions.put(host.button("Allow once") { resolve(true) }, 0,start=7,weight=1.5f)
                // A touch already in progress must not approve a newly arrived request.
                allow.isEnabled = false
                allow.postDelayed({ allow.isEnabled = true }, 450)
            } else {
                actions.put(host.button(if (session.local) "Open app" else "Ask Freefall", raised, accent) {
                    session.openApp()
                },0,weight=1f)
                if (session.local && active && session.allowTouch) {
                    actions.put(host.button("Try scroll") { session.tryScroll() },0,start=6,weight=1f)
                }
                timer.postDelayed(fold, 10000)
            }
            actions.setPadding(0,0,0,host.dp(6))
        }
        windows.updateViewLayout(card,layout)
    }

    private fun bindDrag(handle: View) {
        val slop = ViewConfiguration.get(host).scaledTouchSlop
        var start = Point(0,0)
        var downX = 0f
        var downY = 0f
        var moving = false
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    start = offset()
                    downX = event.rawX
                    downY = event.rawY
                    moving = false
                    dragging = true
                    timer.removeCallbacks(fold)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) + abs(dy) > slop) moving = true
                    if (moving) {
                        val room = travel()
                        move(Point((start.x + dx).coerceIn(0,room.x), (start.y + dy).coerceIn(0,room.y)))
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    val released = event.actionMasked == MotionEvent.ACTION_UP
                    if (moving && released) {
                        avoidTap = null
                        val saved = PanelPosition.capture(offset(),travel())
                        position = saved
                        prefs.edit().putFloat("panelX",saved.x).putFloat("panelY",saved.y).apply()
                    } else if (!released) place()
                    if (deferredMessage) {
                        deferredMessage = false
                        if (pending == null) { expanded = true; show() }
                    } else if (!moving && released) view.performClick()
                    else if (expanded && pending == null) timer.postDelayed(fold, 10000)
                }
            }
            true
        }
    }

    fun close() {
        closed = true
        pending = null
        timer.removeCallbacksAndMessages(null)
        runCatching { windows.removeViewImmediate(card) }
        runCatching { windows.removeViewImmediate(marks) }
    }
}
