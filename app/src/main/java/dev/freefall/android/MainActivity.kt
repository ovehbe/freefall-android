package dev.freefall.android

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.*
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputFilter
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlinx.coroutines.*

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val vault by lazy { Accounts(this) }
    private val prefs by lazy { getSharedPreferences("controls", MODE_PRIVATE) }
    private var voice = false
    private var touch = false
    private val alwaysAllow get() = prefs.getBoolean("alwaysAllow", false)
    private var overlay = false
    private var pendingControl = ""
    private var sheet: Dialog? = null
    private var draft = ""
    private var request: StartRequest? = null
    private var last: SessionState? = null
    private var collecting: Job? = null
    private var banner = ""
    private var vaultError = false
    private var composer: EditText? = null

    private class StartRequest(val local: Boolean, val voice: Boolean, val mode: TouchMode,
        val overlay: Boolean, val prompt: String, val id: String?)

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        overlay = prefs.getBoolean("overlay", false) && Settings.canDrawOverlays(this)
        render(SessionService.state.value)
    }

    override fun onStart() {
        super.onStart()
        collecting = scope.launch {
            SessionService.state.collect { value ->
                if (value != last) render(value)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingControl == "touch") {
            touch = TouchService.instance != null
            if (!touch) {
                scope.launch {
                    delay(500)
                    if (TouchService.instance != null && !SessionService.state.value.active) {
                        touch = true
                        render()
                    }
                }
            }
        }
        val permitted = Settings.canDrawOverlays(this)
        if (pendingControl == "overlay") setOverlay(permitted)
        if (pendingControl.isNotEmpty() || (touch && TouchService.instance == null) || (overlay && !permitted)) {
            pendingControl = ""
            touch = touch && TouchService.instance != null
            overlay = overlay && permitted
            render()
        }
    }

    override fun onStop() { collecting?.cancel(); super.onStop() }
    override fun onDestroy() { sheet?.dismiss(); scope.cancel(); super.onDestroy() }

    private fun account(): Profile? = try {
        vault.selected().also { vaultError = false }
    } catch (_: Exception) { vaultError = true; null }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(window.decorView.windowToken,0)
        composer?.clearFocus()
    }

    private fun setOverlay(enabled: Boolean) {
        overlay = enabled
        prefs.edit().putBoolean("overlay", enabled).apply()
    }

    private fun render(state: SessionState = SessionService.state.value) {
        if (isFinishing || isDestroyed) return
        val wasActive = last?.active == true
        if (state.active && wasActive && last?.ready == state.ready && last?.local == state.local &&
            findViewById<TextView>(android.R.id.message) != null) {
            findViewById<TextView>(android.R.id.message).text = state.message
            last = state
            return
        }
        draft = if (wasActive != state.active) "" else composer?.text?.toString() ?: draft
        last = state
        if (state.active) sheet?.dismiss()
        if (wasActive && !state.active) {
            touch = false
            voice = false
        }
        if (state.active && !state.local) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        composer = null
        val profile = account()
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { view, insets ->
                val inset = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                view.setPadding(inset.left,inset.top,inset.right,inset.bottom)
                insets
            }
        }
        val column = line(true).apply { pad(21, 16) }
        val frame = FrameLayout(this)
        val w = minOf(resources.displayMetrics.widthPixels,dp(550))
        frame.addView(column,FrameLayout.LayoutParams(w,WRAP,Gravity.CENTER_HORIZONTAL))
        scroll.addView(frame)
        val header = column.put(line(),height=44)
        header.put(ImageView(this).apply {
            setImageResource(R.drawable.wordmark_dark)
            scaleType = ImageView.ScaleType.FIT_START
            contentDescription = "Freefall"
        },121,31)
        header.put(View(this),0,weight=1f)
        if (!state.active) {
            val user = header.put(line().apply {
                background = shape(panel,22,border)
                pad(13, 0)
                action { accounts() }
            },WRAP,40)
            user.put(Icon(this,"user"),18,18)
            user.put(label(profile?.label ?: "Accounts",13,white,true).apply {
                maxWidth = dp(94); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, WRAP,start=7)
            user.put(Icon(this,"down",muted),14,14,start=6)
        } else header.put(label(if (state.local) "LOCAL TEST" else "SHARING",12,cyan,true).apply {
            background = shape(0xff103336.toInt(),18)
            pad(14,8)
            letterSpacing = .07f
        },WRAP)

        val short = resources.configuration.screenHeightDp < 760
        column.put(Beacon(this,state.active),height=if (short) 110 else 150,top=if (short) 4 else 14)
        val title = when {
            !state.active -> "Ready to help"
            !state.ready -> if (state.local) "Testing the connection" else "Connecting…"
            state.local -> "Local test running"
            else -> "Sharing your screen"
        }
        column.put(label(title,26,white,true).apply {
            gravity = Gravity.CENTER
            letterSpacing = -.025f
        }, top=4)
        val privacy = column.put(line().apply { gravity = Gravity.CENTER },top=8)
        if (!state.active) privacy.put(Icon(this,"lock",muted),15,15)
        privacy.put(label(if (!state.active) "Your screen is private" else state.detail.ifBlank { "Preparing video…" },
            13, if (state.active) cyan else muted),WRAP,start=if (state.active) 0 else 5)
        val top = if (short) 18 else 28
        if (!state.active) {
            val notice = banner.ifEmpty { state.message }
            if (notice.isNotBlank()) column.put(label(notice,14,accent).apply { gravity = Gravity.CENTER },top=16)
            val options = column.put(line(true).apply { background = shape(panel,22,border); pad(14,4) },top=top)
            option(options,"mic","Microphone", "Talk during live sessions",voice,accent) {
                voice = !voice
                render()
            }
            divider(options)
            option(options,"reply","Floating replies", if (touch) "Drag the header to move" else "Show over other apps",
                overlay || touch,cyan) {
                when {
                    touch -> toast("Turn off touch control to hide the floating panel.")
                    overlay -> { setOverlay(false); render() }
                    Settings.canDrawOverlays(this) -> { setOverlay(true); render() }
                    else -> permission("overlay")
                }
            }
            divider(options)
            option(options,"touch","Touch control", if (touch) "While sharing" else "View only",touch,0xffbeacff.toInt()) {
                if (!touch && TouchService.instance == null) permission("touch")
                else { touch = !touch; render() }
            }
            if (touch) {
                val modes = options.put(line().apply {
                    background = shape(bg,16)
                    pad(3,3)
                },height=50)
                for (mode in listOf(TouchMode.ASK, TouchMode.ALWAYS)) {
                    val selected = mode == TouchMode.forSession(true, alwaysAllow)
                    modes.put(label(mode.label,14,if (selected) white else muted,true).apply {
                        isSelected = selected
                        gravity = Gravity.CENTER
                        filterTouchesWhenObscured = true
                        if (selected) background = shape(raised,13,border)
                        action {
                            prefs.edit().putBoolean("alwaysAllow", mode == TouchMode.ALWAYS).apply()
                            render()
                        }
                    },0,MATCH,weight=1f)
                }
                options.put(View(this), height=10)
            }
        } else {
            val info = column.put(line(true).apply { background = shape(panel,22,border); pad(18,18) },top=top)
            info.put(label(if (state.local) "ON THIS DEVICE" else "FREEFALL",11,accent,true).apply { letterSpacing = .12f })
            info.put(label(state.message,16).apply { id = android.R.id.message; setTextIsSelectable(true) },top=10)
            if (state.local && SessionService.current?.allowTouch == true)
                info.put(label("Use the floating logo to test a swipe in another app.",13,muted),top=10)
            if (!state.local && state.ready)
                info.put(label("Freefall hides this screen from the session. Open another app to show it.",13,muted),top=10)
        }
        if (!state.active || (!state.local && state.ready)) {
            composer = column.put(entry(if (state.active) "Ask a follow-up…" else "What can I help with?").apply {
                setText(draft)
                filters = arrayOf(InputFilter.LengthFilter(3000))
                imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                setOnEditorActionListener { _, id, _ ->
                    if (id == EditorInfo.IME_ACTION_SEND) { submit(); true } else false
                }
            },height=54,top=16)
        }
        if (!state.active || (state.ready && !state.local)) {
            val start = column.put(line().apply {
                background = shape(primary,17)
                gravity = Gravity.CENTER
                filterTouchesWhenObscured = true
                action { submit() }
            },height=55,top=12)
            start.put(label(if (state.active) "Send message" else if (profile == null) "Sign in to start" else "Start session",
                16,white,true), WRAP)
            start.put(Icon(this,"arrow",white),20,20,start=10)
        }
        if (!state.active) {
            val test = column.put(line().apply { gravity = Gravity.CENTER; action { confirmStart(true) } },height=52,top=5)
            test.put(Icon(this,"play"),19,19)
            test.put(label("Try offline",15,accent,true),WRAP,start=8)
            column.put(label("No sign-in needed for the local test",12,muted).apply { gravity = Gravity.CENTER })
        } else {
            column.put(button(if (state.local) "Stop local test" else "Stop sharing",0xff482536.toInt(),errorRed) {
                SessionService.current?.finish("Session stopped.")
            },height=54,top=16)
            if (state.local) column.put(label("This test uses no account or microphone.",13,muted).apply {
                gravity = Gravity.CENTER
            },top=14)
        }
        setContentView(scroll)
        scroll.requestApplyInsets()
    }

    private fun option(parent: LinearLayout, kind: String, title: String, subtitle: String,
                       enabled: Boolean, color: Int, onChange: () -> Unit) {
        val row = parent.put(line().apply { filterTouchesWhenObscured = true; action(onChange) },height=72)
        row.put(Icon(this,kind,color).apply {
            background = shape((color and 0xffffff) or 0x1d000000,13)
            pad(9,9)
        },40,40)
        val copy = row.put(line(true),0,start=12,weight=1f)
        copy.put(label(title,15,white,true))
        copy.put(label(subtitle,12,muted),top=4)
        row.put(Switch(this).apply {
            isChecked = enabled
            isClickable = false
            isFocusable = false
            contentDescription = title
            thumbTintList = ColorStateList.valueOf(if (enabled) cyan else muted)
            trackTintList = ColorStateList.valueOf(if (enabled) 0xff247b82.toInt() else 0xff36445c.toInt())
        },WRAP,48, start=6)
    }

    private fun divider(parent: LinearLayout) {
        parent.put(View(this).apply { setBackgroundColor(border) }, height=1, start=52)
    }

    private fun submit() {
        hideKeyboard()
        if (SessionService.current != null) {
            val value = composer?.text?.toString()?.trim().orEmpty()
            if (value.isNotBlank()) {
                SessionService.current?.submit(value)
                composer?.setText("")
            }
        } else if (account() == null) accounts() else confirmStart(false)
    }

    private fun dialog(title: String, body: String, secure: Boolean = false,
                       content: (LinearLayout,Dialog) -> Unit) {
        sheet?.dismiss()
        val d = Dialog(this)
        sheet = d
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val w = d.window!!
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        if (secure) w.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val box = line(true).apply { pad(21,20); background = shape(panel,25,border) }
        val head = box.put(line())
        head.put(label(title,21,white,true), 0,weight=1f)
        head.put(Icon(this,"close",muted).apply {
            pad(9,9)
            contentDescription = "Close"
            action { d.dismiss() }
        },38,38)
        box.put(label(body,14,muted).apply { setLineSpacing(dp(4).toFloat(),1f) },top=10)
        content(box,d)
        d.setContentView(ScrollView(this).apply { addView(box) })
        d.show()
        w.setLayout(minOf(resources.displayMetrics.widthPixels - dp(32),dp(450)),WRAP)
        w.setDimAmount(.7f)
    }

    private fun permission(kind: String) {
        val control = kind == "touch"
        val title = if (control) "Enable touch control" else "Show floating replies"
        val body = if (control)
            "Android accessibility access lets Freefall check the active app and focused field, tap, swipe and type while sharing. You can review each action or allow them automatically. Freefall saves no accessibility event history.\n\nEnable Freefall touch control in Accessibility settings, then return here. You can disable it there at any time."
        else "Show Freefall over other apps during a session. Drag the header to move it, tap the logo to fold replies or use the red square to stop."
        dialog(title,body) { box,d ->
            box.put(button(if (control) "Open Accessibility settings" else "Open overlay settings") {
                d.dismiss()
                pendingControl = kind
                val intent = if (control) Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    else Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                runCatching { startActivity(intent) }.onFailure {
                    pendingControl = ""
                    toast("Open permissions in Android settings.")
                }
            },top=20)
        }
    }

    private fun confirmStart(local: Boolean) {
        hideKeyboard()
        val profile = if (local) null else account() ?: return accounts()
        val mode = TouchMode.forSession(touch, alwaysAllow)
        val control = when (mode) {
            TouchMode.VIEW -> "View only. Freefall cannot tap or type."
            TouchMode.ASK -> "Review each gesture or text entry in the floating panel."
            TouchMode.ALWAYS -> if (local) "Always allow is on. Try scroll will swipe immediately."
                else "Always allow is on. Freefall can tap, swipe, type and press keys without asking again while sharing."
        }
        val body = if (local) "Test screen video and replies between two connections on this phone. No video leaves the device. The microphone stays off.\n\n$control"
        else "Share the entire screen${if (voice) " and microphone" else ""} with Skydive using ${profile?.label}. Live sessions use account quota. Close private content before continuing.\n\n$control"
        dialog(if (local) "Local screen test" else "Share your screen?",body) { box,d ->
            box.put(label("Stop anytime from the notification or by locking your phone.",13,accent),top=14)
            box.put(button(if (local) "Start local test" else "Continue to Android") {
                d.dismiss()
                banner = ""
                request = StartRequest(local,!local && voice,mode,overlay,if (local) "" else composer?.text?.toString().orEmpty(),profile?.id)
                permissions()
            },top=18)
        }
    }

    private fun permissions() {
        val req = request ?: return
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        if (req.voice) needed.add(Manifest.permission.RECORD_AUDIO)
        val permissions = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (permissions.isNotEmpty()) {
            requestPermissions(permissions.toTypedArray(), 41)
            return
        }
        val projection = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34)
            projection.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else projection.createScreenCaptureIntent()
        startActivityForResult(intent, 42)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, grant: IntArray) {
        super.onRequestPermissionsResult(code,names,grant)
        if (code != 41) return
        if (grant.isNotEmpty() && grant.all { it == PackageManager.PERMISSION_GRANTED }) permissions()
        else {
            request = null
            toast("Allow notifications for Stop controls. If needed, turn off Mic and retry.")
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code,result,data)
        if (code != 42) return
        val req = request ?: return
        request = null
        if (result != RESULT_OK || data == null || SessionService.current != null) return
        startForegroundService(Intent(this, SessionService::class.java).setAction(SessionService.START)
            .putExtra("consent",data).putExtra("local",req.local).putExtra("touch",req.mode != TouchMode.VIEW)
            .putExtra("alwaysAllow",req.mode == TouchMode.ALWAYS)
            .putExtra("overlay",req.overlay).putExtra("voice",req.voice)
            .putExtra("prompt",req.prompt).putExtra("profile",req.id))
    }

    private fun toast(value: String) { Toast.makeText(this,value,Toast.LENGTH_LONG).show() }

    private fun accounts() {
        if (SessionService.current != null) return
        val selected = account()
        if (vaultError) {
            dialog("Local sign-ins unavailable","Android could not decrypt local sign-ins. Clear these profiles to start again.",true) { box,d ->
                box.put(button("Clear local profiles", raised,errorRed) {
                    vault.reset(); d.dismiss(); render()
                },top=18)
            }
            return
        }
        dialog("Accounts","Sign in through ChatGPT in your browser. Each profile stays on this phone. Live sessions require Skydive access.",true) { box,d ->
            val profiles = vault.profiles()
            for (p in profiles) {
                val row = box.put(line(), top=14)
                row.put(label(p.label,15,white,true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },0,weight=1f)
                row.put(button(if (selected?.id == p.id) "Selected" else "Use",raised,cyan) {
                    vault.select(p.id); d.dismiss(); render()
                },WRAP,start=6)
                row.put(button("Remove",panel,errorRed) {
                    dialog("Remove profile?", "Sign out of ${p.label} on this device and delete its saved login?",true) { b,confirm ->
                        b.put(button("Remove from this phone",raised,errorRed) {
                            vault.remove(p.id); confirm.dismiss(); render()
                        },top=18)
                    }
                },WRAP,start=3)
            }
            val name = box.put(entry("Profile name").apply {
                filters = arrayOf(InputFilter.LengthFilter(32))
            },top=21)
            box.put(button("Sign in with ChatGPT") {
                val nick = name.text.toString().trim().ifEmpty { "Account ${profiles.size + 1}" }
                d.dismiss()
                login(nick)
            },top=13)
        }
    }

    private fun login(name: String) {
        dialog("Connect $name","Open the official ChatGPT device page and enter the code below. Never share it with anyone. Return here after approval.",true) { box,d ->
            val display = box.put(label("Requesting code…",19,accent,true).apply {
                gravity = Gravity.CENTER; background = shape(bg,16); pad(12,18)
            },top=16)
            val open = box.put(button("Open ChatGPT") {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(Api.VERIFY))) }
                    .onFailure { toast("Open ${Api.VERIFY} in your browser.") }
            }.apply { visibility = View.GONE },top=12)
            val job = scope.launch {
                try {
                    val tokens = Api.login { code ->
                        display.text = code
                        open.visibility = View.VISIBLE
                    }
                    vault.add(tokens,name)
                    banner = "Signed in as $name"
                    render()
                    d.dismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    display.text = (e as? PublicError)?.detail ?: "Sign-in failed. Please try again."
                    open.visibility = View.GONE
                }
            }
            d.setOnDismissListener { job.cancel() }
        }
    }
}
