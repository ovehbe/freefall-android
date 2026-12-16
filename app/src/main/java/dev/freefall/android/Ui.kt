package dev.freefall.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.*
import kotlin.math.*

val bg = Color.rgb(10, 15, 25)
val panel = Color.rgb(20, 28, 43)
val raised = Color.rgb(29, 41, 60)
val border = Color.rgb(39, 53, 75)
val white = Color.rgb(242, 247, 255)
val muted = Color.rgb(160, 177, 202)
val accent = Color.rgb(129, 202, 255)
val cyan = Color.rgb(98, 230, 212)
val errorRed = Color.rgb(255, 140, 150)
val primary = Color.rgb(41, 114, 238)
const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
fun Context.dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
fun Context.shape(fill: Int, radius: Int, line: Int? = null) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radius).toFloat()
    if (line != null) setStroke(dp(1), line)
}
fun View.pad(x: Int, y: Int) = setPadding(context.dp(x), context.dp(y), context.dp(x), context.dp(y))
fun View.action(perform: () -> Unit) {
    isFocusable = true
    isClickable = true
    foreground = RippleDrawable(ColorStateList.valueOf(0x25ffffff), null, context.shape(Color.WHITE, 14))
    setOnClickListener { perform() }
}
fun Context.line(vertical: Boolean = false) = LinearLayout(this).apply {
    orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    gravity = if (vertical) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
}
fun <T : View> LinearLayout.put(view: T, width: Int = MATCH, height: Int = WRAP,
                              top: Int = 0, start: Int = 0, weight: Float = 0f): T {
    fun px(n: Int) = if (n > 0) context.dp(n) else n
    addView(view, LinearLayout.LayoutParams(px(width), px(height), weight).apply {
        topMargin = context.dp(top)
        marginStart = context.dp(start)
    })
    return view
}
fun Context.label(value: String, size: Int = 14, color: Int = white, strong: Boolean = false) = TextView(this).apply {
    text = value
    textSize = size.toFloat()
    setTextColor(color)
    typeface = Typeface.create(if (strong) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    includeFontPadding = false
    gravity = Gravity.CENTER_VERTICAL
    setLineSpacing(dp(2).toFloat(), 1f)
}
fun Context.button(title: String, tint: Int = primary, foregroundColor: Int = white,
                   click: () -> Unit) = label(title, 15, foregroundColor, true).apply {
    gravity = Gravity.CENTER
    background = shape(tint, 16)
    minimumHeight = dp(48)
    pad(12, 10)
    action(click)
    filterTouchesWhenObscured = true
}
fun Context.entry(hintText: String) = EditText(this).apply {
    setSingleLine(true)
    textSize = 16f
    background = shape(bg, 16, border)
    setTextColor(white)
    setHintTextColor(muted)
    hint = hintText
    pad(16, 12)
    isSaveEnabled = false
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
}

class Icon(context: Context, val type: String, private val tint: Int = accent) : View(context) {
    private val line = Path()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        strokeWidth = 1.8f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    override fun onDraw(c: Canvas) {
        val s = min(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom)/24f
        c.translate((width-24*s)/2, (height-24*s)/2)
        c.scale(s,s)
        fun path(vararg coords: Int) {
            line.reset()
            line.moveTo(coords[0].toFloat(),coords[1].toFloat())
            for (i in 2 until coords.size step 2) line.lineTo(coords[i].toFloat(),coords[i+1].toFloat())
            c.drawPath(line,p)
        }
        when (type) {
            "user" -> {
                c.drawCircle(12f,8f,4f,p)
                c.drawArc(4f,14f,20f,27f,185f,170f,false,p)
            }
            "grip" -> {
                p.style = Paint.Style.FILL
                for (x in 9..15 step 6) for (y in 5..19 step 7) c.drawCircle(x.toFloat(),y.toFloat(),1.65f,p)
            }
            "down" -> path(6,9,12,15,18,9)
            "mic" -> {
                c.drawRoundRect(9f,2f,15f,14f,4f,4f,p)
                c.drawArc(5f,4f,19f,18f,0f,180f,false,p)
                path(12,18,12,22)
            }
            "reply" -> {
                c.drawRoundRect(2.5f,3.5f,21.5f,18f,6f,6f,p)
                path(8,18,6,21)
                path(7,9,17,9)
                path(7,13,14,13)
            }
            "touch" -> {
                c.drawArc(3f,2f,15f,14f,137f,266f,false,p)
                path(9,14,9,8,11,7,13,8,13,12,19,13,21,15,20,21,11,21,5,15,6,13,9,14)
            }
            "play" -> {
                c.drawCircle(12f,12f,9f,p)
                path(10,8,16,12,10,16,10,8)
            }
            "stop" -> { p.style = Paint.Style.FILL; c.drawRoundRect(5f,5f,19f,19f,3f,3f,p) }
            "arrow" -> { path(4,12,20,12); path(13,5,20,12,13,19) }
            "close" -> { path(6,6,18,18); path(18,6,6,18) }
            "lock" -> {
                c.drawArc(7f,3f,17f,15f,180f,180f,false,p)
                c.drawRoundRect(5f,9f,19f,21f,3f,3f,p)
                path(12,14,12,16)
            }
        }
    }
}

/** Native artwork for the idle and sharing states. */
class Beacon(context: Context, private val active: Boolean) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val logo = BitmapFactory.decodeResource(resources, R.drawable.mark)
    private val glow = RadialGradient(0f,0f,76f,if (active) 0x5833f4d0 else 0x543178ff,0,Shader.TileMode.CLAMP)
    private val fill = LinearGradient(0f,-36f,0f,36f,0xff254882.toInt(),0xff0e1829.toInt(),Shader.TileMode.CLAMP)
    private val bounds = RectF(-24f,-24f,24f,24f)
    private var phase = 0f
    private val animation = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = if (active) 5400 else 16000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (ValueAnimator.areAnimatorsEnabled()) animation.start()
    }
    override fun onDetachedFromWindow() { animation.cancel(); super.onDetachedFromWindow() }
    override fun onDraw(c: Canvas) {
        val s = min(height / 148f, width / 306f)
        c.translate(width/2f, height/2f)
        c.scale(s, s)
        paint.style = Paint.Style.FILL
        paint.shader = glow
        c.drawCircle(0f,0f,76f,paint)
        paint.shader = null
        for (side in -1..1 step 2) {
            for (i in 0..11) {
                val h = 2f + (1 + sin(phase * 10 * PI + i * 2 + side)).toFloat() *
                    (if (active) 12 else 5) * (1 - i / 12f)
                paint.color = Color.argb(155-i*11,90,180,250)
                val x = (67 + i * 7f)*side
                c.drawRoundRect(x-1.3f,-h,x+1.3f,h,1.5f,1.5f,paint)
            }
        }
        for (j in 0..2) {
            val r = 42f + j*10
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f
            paint.color = Color.argb(90-25*j,85,182,254)
            c.drawCircle(0f,0f,r,paint)
            val angle = (phase + j * .37f) * 2 * PI
            paint.style = Paint.Style.FILL
            paint.color = if (j == 0) cyan else accent
            c.drawCircle((cos(angle)*r).toFloat(), (sin(angle)*r).toFloat(), 2.6f-j*.5f,paint)
        }
        paint.shader = fill
        c.drawCircle(0f,0f,35f,paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.color = if (active) cyan else 0xff588cda.toInt()
        c.drawCircle(0f,0f,35f,paint)
        c.drawBitmap(logo,null,bounds,paint)
    }
}
