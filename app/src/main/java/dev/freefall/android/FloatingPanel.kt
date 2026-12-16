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

class FloatingPanel(private val host: Context, screen: Screen, private val session: SessionService) {
    private val windows = host.getSystemService(WindowManager::class.java)
    private val type = if (host is TouchService) W.TYPE_ACCESSIBILITY_OVERLAY else W.TYPE_APPLICATION_OVERLAY
    private val marks = Marks(host, screen)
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
    private var restingY = 0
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
        windows.addView(card, layout)
        show()
    }

    fun clear() = marks.clear()
    fun ink(cmd: JSONObject) = marks.drawCommand(cmd)

    fun say(text: String, connected: Boolean) {
        message = text
        active = connected
        if (pending == null) { expanded = true; show() }
    }

    fun review(action: Action, text: String, answer: (Boolean) -> Unit) {
        check(pending == null)
        pending = answer
        marks.target = action
        review = text
        expanded = true
        restingY = layout.y
        layout.y = host.dp(36)
        if (action is Action.Tap && action.at.y < host.dp(285)) {
            layout.y = (marks.height - host.dp(260)).coerceAtLeast(0)
        }
        show()
    }

    fun resolve(accepted: Boolean) {
        val callback = pending ?: return
        pending = null
        marks.target = null
        card.visibility = View.INVISIBLE
        callback(accepted)
    }

    fun restore() {
        if (!closed) {
            layout.y = restingY
            card.visibility = View.VISIBLE
            expanded = false
            show()
        }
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
        val handle = row.put(ImageView(host).apply {
            setImageResource(R.drawable.mark)
            pad(7,7)
            contentDescription = "Freefall. Tap to fold or open. Drag to move."
            action { toggle() }
        }, 44, 44)
        var origX = 0
        var origY = 0
        var downX = 0f
        var downY = 0f
        var moving = false
        handle.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    origX = layout.x; origY = layout.y
                    downX = event.rawX; downY = event.rawY
                    moving = false
                    timer.removeCallbacks(fold)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) + abs(dy) > host.dp(6)) moving = true
                    if (moving) {
                        layout.x = (origX + dx).coerceIn(0, (marks.width-card.width).coerceAtLeast(0))
                        layout.y = (origY + dy).coerceIn(0, (marks.height-card.height-host.dp(50)).coerceAtLeast(0))
                        windows.updateViewLayout(card,layout)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moving) v.performClick() else if (expanded && pending == null) timer.postDelayed(fold, 10000)
                MotionEvent.ACTION_CANCEL -> if (expanded && pending == null) timer.postDelayed(fold, 10000)
            }
            true
        }
        if (expanded) {
            val title = when {
                checking -> "Review action"
                session.local -> "Local test"
                !active -> "Connecting"
                session.voice -> "Sharing · Mic on"
                else -> "Sharing screen"
            }
            row.put(host.label(title,14, if (checking) 0xffffcf67.toInt() else cyan, true),0,42,weight=1f)
        }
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

    fun close() {
        closed = true
        pending = null
        timer.removeCallbacksAndMessages(null)
        runCatching { windows.removeViewImmediate(card) }
        runCatching { windows.removeViewImmediate(marks) }
    }
}
