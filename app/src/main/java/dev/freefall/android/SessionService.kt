package dev.freefall.android

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.*
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class SessionState(val active: Boolean = false, val ready: Boolean = false,
    val local: Boolean = false, val message: String = "", val detail: String = "")

class SessionService : Service() {
    companion object {
        const val START = "dev.freefall.android.SHARE"
        private const val STOP = "dev.freefall.android.END"
        private const val CHANNEL = "screen"
        private const val ID = 101
        val state = MutableStateFlow(SessionState())
        var current: SessionService? = null
            private set
    }

    var local = true
        private set
    var voice = false
        private set
    var allowTouch = false
        private set
    private var closing = false
    private var panel: FloatingPanel? = null
    private var link: RtcLink? = null
    private lateinit var screen: Screen
    private lateinit var parser: GestureParser
    private lateinit var queue: Commands
    private var previous = ""
    private var reviewTime: Job? = null
    private var safety = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val lock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { finish("Phone locked. Sharing stopped.") }
    }

    override fun onBind(intent: Intent?) = null

    private fun openIntent() = Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)

    fun openApp() { startActivity(openIntent()) }

    private fun notification(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(this, 1, Intent(this, SessionService::class.java).setAction(STOP), flags)
        val title = if (local) "Freefall · Local screen test" else "Freefall · Sharing with Skydive"
        val detail = if (voice) "Microphone on" else "Microphone off"
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_session).setOngoing(true).setOnlyAlertOnce(true)
            .setContentTitle(title).setContentText("$detail · Tap for controls")
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(PendingIntent.getActivity(this, 0, openIntent(), flags))
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    @Suppress("DEPRECATION")
    private fun displayScreen(): Screen {
        val wm = getSystemService(WindowManager::class.java)
        val size = android.graphics.Point()
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.maximumWindowMetrics.bounds
            size.set(bounds.width(),bounds.height())
        } else wm.defaultDisplay.getRealSize(size)
        return Screen.fit(size.x, size.y)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized && displayScreen() != screen) finish("Screen size changed. Start a new session.")
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != START) {
            finish("Session stopped.")
            return START_NOT_STICKY
        }
        if (current != null || closing) return START_NOT_STICKY
        current = this
        try {
            val token = intent.getParcelableExtra<Intent>("consent") ?: error("Missing projection")
            local = intent.getBooleanExtra("local", true)
            voice = !local && intent.getBooleanExtra("voice", false)
            allowTouch = intent.getBooleanExtra("touch", false)
            val overlay = allowTouch || intent.getBooleanExtra("overlay", false)
            val prompt = intent.getStringExtra("prompt").orEmpty().take(3000)
            val profile = if (local) null else intent.getStringExtra("profile") ?: error("Missing account")
            check(!getSystemService(KeyguardManager::class.java).isDeviceLocked)
            if (voice) check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW))
            val extra = if (voice && Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or extra)
            registerReceiver(lock, IntentFilter(Intent.ACTION_SCREEN_OFF))
            screen = displayScreen()
            parser = GestureParser(screen)
            if (overlay) {
                val host = if (allowTouch) TouchService.instance
                    ?: throw PublicError("Enable Freefall touch control again or choose view only.")
                else if (Settings.canDrawOverlays(this)) this
                else throw PublicError("Allow floating replies or switch them off.")
                panel = FloatingPanel(host, screen, this).also { it.attach() }
            }
            state.value = SessionState(true, false, local, if (local) "Testing video on this device…" else "Connecting to Skydive…")
            val start = SystemClock.elapsedRealtimeNanos()
            val rtc = RtcLink(this, screen, ::event, ::finish).also { link = it }
            queue = Commands({ (SystemClock.elapsedRealtimeNanos() - start) / 1000 }, rtc::send, ::execute) {
                scope.launch { delay(200); finish("Session ended.") }
            }
            scope.launch {
                try {
                    withTimeout(60_000) {
                        rtc.start(token, voice, allowTouch, prompt, profile)
                        while (!queue.ready) delay(100)
                    }
                } catch (_: TimeoutCancellationException) {
                    finish("Could not establish a session. Check the connection and try again.")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    finish((e as? PublicError)?.detail ?: "Could not start screen sharing. Check permissions and try again.")
                }
            }
        } catch (e: Exception) {
            finish((e as? PublicError)?.detail ?: "Could not start. Check the sharing permissions.")
        }
        return START_NOT_STICKY
    }

    fun submit(value: String) {
        if (!closing && !local && queue.ready && value.isNotBlank()) link?.send(Wire.text(value.take(3000)))
    }

    fun tryScroll() {
        if (!closing && local && allowTouch && queue.ready) {
            simulate(JSONObject().put("type","computer.scroll").put("dy",-180))
        }
    }

    private fun simulate(cmd: JSONObject) {
        if (!local) return
        val update = JSONObject().put("op","ready").put("command_id", UUID.randomUUID().toString()).put("command",cmd)
        link?.simulate(Wire.event("computer.commands").put("updates", JSONArray().put(update)))
    }

    private fun say(text: String) {
        if (closing) return
        val message = text.take(4000)
        state.value = SessionState(true, queue.ready, local, message,
            "${screen.videoWidth} × ${screen.videoHeight}  ·  ${link?.format}  ·  " +
                if (allowTouch) "Ask each time" else "View only")
        panel?.say(message, queue.ready)
    }

    private fun event(data: JSONObject) {
        if (closing) return
        when (data.optString("type")) {
            "session.created" -> {
                queue.receive(data)
                if (local) {
                    val msg = if (allowTouch) "Video works. Open a scrollable app, then tap Try scroll to review a swipe."
                        else "Video and replies work. This test stays on your phone."
                    simulate(JSONObject().put("type","computer.ink").put("tool","text1").put("text",msg))
                } else say("Connected. Switch to the app you want help with.")
            }
            "computer.commands" -> queue.receive(data)
            "computer.safety.started" -> {
                safety = true
                parser.cancel()
                panel?.resolve(false)
                previous = state.value.message
                say("Checking this action…")
            }
            "computer.safety.finished" -> {
                safety = false
                if (data.optString("outcome") == "blocked") {
                    panel?.resolve(false)
                    say("Blocked. " + data.optString("explanation", "This action was declined."))
                } else say(previous)
            }
            "computer.label.updated" -> if (!safety)
                say(data.optString("title", data.optString("text",data.optString("label"))))
            "annotations.clear" -> panel?.clear()
            "error", "session.failed" -> finish("The service rejected the session. Check account access.")
            "session.ended" -> finish("Session ended.")
        }
    }

    private fun execute(cmd: JSONObject, done: (Boolean) -> Unit) {
        when (cmd.optString("type")) {
            "annotations.clear" -> { panel?.clear(); done(true) }
            "computer.ink" -> {
                if (cmd.optString("tool") == "text1") {
                    val text = cmd.getString("text").removePrefix("@label ")
                    if (safety) previous = text else say(text)
                    done(true)
                } else {
                    panel?.ink(cmd)
                    done(panel != null)
                }
            }
            else -> {
                if (!allowTouch || closing || safety || link?.fresh() != true) {
                    parser.cancel()
                    return done(false)
                }
                val action = parser.parse(cmd) ?: return done(true)
                review(action,done)
            }
        }
    }

    private fun review(action: Action, done: (Boolean) -> Unit) {
        val bubble = panel ?: return done(false)
        val touch = TouchService.instance ?: return done(false)
        val window = touch.target(action)
        if (window == null) {
            say("Open another app first. Freefall avoids system controls and protected fields.")
            return done(false)
        }
        val description = when (action) {
            is Action.Tap -> "Tap the marked spot"
            is Action.Swipe -> "Swipe from the ring to the dot"
            is Action.Type -> "Insert “${action.value}”"
            is Action.Key -> "Press ${action.key}"
        }
        val approval = Approval(window, SystemClock.elapsedRealtime())
        reviewTime = scope.launch { delay(Approval.TIMEOUT_MS); bubble.resolve(false) }
        val preview = if (action is Action.Type) "${window.pkg}\n$description" else "$description\n${window.pkg}"
        bubble.review(action, preview) { approved ->
            reviewTime?.cancel()
            scope.launch {
                // Remove our own touch target before Android dispatches input.
                delay(120)
                fun complete(success: Boolean) {
                    if (closing) return
                    bubble.restore()
                    if (local) say(if (success) "Swipe complete. You can stop the test now." else "Swipe skipped or the screen changed.")
                    done(success)
                }
                if (!approved || closing || safety || link?.fresh() != true || displayScreen() != screen) {
                    approval.accept(false, null, SystemClock.elapsedRealtime())
                    complete(false)
                } else try {
                    touch.applyApproved(action,approval,screen,::complete)
                } catch (_: Exception) { complete(false) }
            }
        }
    }

    fun touchLost() { if (allowTouch) finish("Touch service disconnected.") }

    fun finish(reason: String) {
        if (closing) return
        closing = true
        allowTouch = false
        current = null
        if (::queue.isInitialized) queue.close()
        scope.cancel()
        runCatching { unregisterReceiver(lock) }
        panel?.close()
        panel = null
        link?.close()
        link = null
        state.value = SessionState(message = reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        finish("Screen sharing stopped.")
        super.onDestroy()
    }
}
