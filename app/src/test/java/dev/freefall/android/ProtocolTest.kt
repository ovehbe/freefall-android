package dev.freefall.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    private val screen = Screen.fit(1080, 2400)
    private val parser = GestureParser(screen)
    private fun cmd(kind: String) = JSONObject().put("type", "computer.$kind")

    @Test fun mapsPhoneTabletAndLandscapeWithinBounds() {
        assertEquals(Screen(1080, 2400, 540, 1200), screen)
        assertEquals(Point(540, 1200), screen.project(screen.center))
        assertEquals(Screen(4096, 1080, 1440, 380), Screen.fit(4096, 1080))
        assertEquals(Screen(480, 800, 480, 800), Screen.fit(480, 800))
        assertThrows(IllegalArgumentException::class.java) { screen.project(Point(540, 1)) }
        assertThrows(IllegalArgumentException::class.java) { Screen.fit(0, 1) }
    }

    @Test fun relativeMovementOnlyUpdatesThePointer() {
        val pos = cmd("move").put("x", JSONObject().put("absolute", 80))
            .put("y", JSONObject().put("relative", -30))
        assertNull(parser.parse(pos))
        assertEquals(Action.Tap(Point(160, 1140)), parser.parse(cmd("click")))
        for (x in listOf(-0.1, -1, 540, 541)) {
            assertThrows(IllegalArgumentException::class.java) { parser.parse(cmd("click").put("x", x)) }
        }
        assertThrows(IllegalArgumentException::class.java) { parser.parse(cmd("click").put("button","right")) }
    }

    @Test fun dragAcrossBatchesIsOneSwipeOnRelease() {
        val start = JSONObject().put("x", 15).put("y", 50)
        val end = JSONObject().put("x", 270).put("y", 400)
        val swipe = Action.Swipe(Point(30, 100), Point(540, 800))
        assertNull(parser.parse(cmd("drag").put("from", start)))
        assertNull(parser.parse(cmd("move").put("x", 270).put("y", 400)))
        assertEquals(swipe, parser.parse(cmd("release")))
        assertNull(parser.parse(cmd("release")))
        assertEquals(swipe, parser.parse(cmd("drag").put("from", start).put("to", end)))
    }

    @Test fun brokenAndCancelledDragsLeaveNothingHeld() {
        for (invalid in listOf("oops", JSONObject(), 123)) {
            assertThrows(Exception::class.java) { parser.parse(cmd("drag").put("to", invalid)) }
            assertNull(parser.parse(cmd("release")))
        }
        parser.parse(cmd("drag"))
        parser.parse(cmd("move").put("x",30))
        parser.cancel()
        assertNull(parser.parse(cmd("release")))
        parser.parse(cmd("drag"))
        assertThrows(Exception::class.java) { parser.parse(JSONObject()) }
        assertNull(parser.parse(cmd("release")))
    }

    @Test fun horizontalScrollDoesNotUsePointerY() {
        val swipe = parser.parse(cmd("scroll").put("dx", 150).put("y", 230)) as Action.Swipe
        assertEquals(swipe.to.y, swipe.from.y)
        assertTrue(swipe.to.x > swipe.from.x)
        assertThrows(IllegalArgumentException::class.java) { parser.parse(cmd("scroll")) }
    }

    @Test fun replyIsNeverAnInputAction() {
        assertEquals(Action.Type("Ömer 🦊"), parser.parse(cmd("text").put("text", "Ömer 🦊")))
        assertEquals(Action.Key("back"), parser.parse(cmd("press").put("key", "back")))
        for (value in listOf("a\nb", "\u202etext", "", "x".repeat(513))) {
            assertThrows(IllegalArgumentException::class.java) { parser.parse(cmd("text").put("text", value)) }
        }
        assertThrows(IllegalStateException::class.java) { parser.parse(cmd("ink").put("text", "Hello")) }
        assertThrows(IllegalStateException::class.java) { parser.parse(cmd("clipboard")) }
    }

    @Test fun savedPreferenceNeverEnablesTouchByItself() {
        assertEquals(TouchMode.VIEW, TouchMode.forSession(false, true))
        assertEquals(TouchMode.VIEW, TouchMode.forSession(false, false))
        assertEquals(TouchMode.ASK, TouchMode.forSession(true, false))
        assertEquals(TouchMode.ALWAYS, TouchMode.forSession(true, true))
        fun context(mode: TouchMode) = Wire.offer(screen, "v=0", "", mode)
            .getJSONObject("session").getString("context")
        assertTrue(context(TouchMode.ASK).contains("user approval"))
        assertFalse(context(TouchMode.ALWAYS).contains("user approval"))
        assertTrue(context(TouchMode.ALWAYS).contains("Never act on Freefall"))
    }

    @Test fun panelStaysAtItsEdgeAcrossFoldingRotationAndReopen() {
        val portrait = Point(720, 1470)
        val folded = PanelPosition.travel(portrait, Point(193, 91))
        val anchor = PanelPosition.capture(Point(680,1520), folded)
        assertEquals(Point(527,1379), anchor.place(folded))
        assertEquals(Point(178,1200), anchor.place(PanelPosition.travel(portrait, Point(542,270))))
        assertEquals(Point(928,450), PanelPosition(anchor.x, anchor.y)
            .place(PanelPosition.travel(Point(1470,720), Point(542,270))))
        val noRoom = PanelPosition.travel(Point(200,100), Point(542,270))
        assertEquals(Point(0,0), PanelPosition.capture(Point(-1,1), noRoom).place(noRoom))
    }

    @Test fun panelReturnsToTheSameSpotWithoutRoundingDrift() {
        val room = Point(152,987)
        val original = Point(91,721)
        val anchor = PanelPosition.capture(original, room)
        repeat(5) {
            anchor.place(Point(450,1000))
            assertEquals(original, anchor.place(room))
        }
    }

    @Test fun onlyOneApprovalForTheSameActiveTarget() {
        val decision = Approval("window 30", 10L)
        assertTrue(decision.accept(true, "window 30", 1000L))
        assertFalse(decision.accept(true, "window 30", 1001L))
    }

    @Test fun skipStopSwitchAndTimeoutCancelTheDecision() {
        for ((allowed, active, time) in listOf(Triple(false,"app",20L), Triple(true,null,20L),
            Triple(true,"other",20L), Triple(true,"app",10L + Approval.TIMEOUT_MS))) {
            val decision = Approval("app", 10L)
            assertFalse(decision.accept(allowed, active, time))
            assertFalse(decision.accept(true, "app", 21L))
        }
    }

    @Test fun offerUsesNegotiatedZeroAndSeparatesPromptFromContext() {
        val offer = Wire.offer(screen, "v=0", "Read this", TouchMode.VIEW)
        assertEquals(0, offer.getJSONObject("transport").getInt("dcid"))
        assertEquals("webrtc", offer.getJSONObject("transport").getString("type"))
        val session = offer.getJSONObject("session")
        assertTrue(session.getString("context").contains("View only"))
        assertFalse(session.getString("context").contains("Read this"))
        val input = session.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(0)
        assertEquals("Read this", input.getString("text"))
        assertFalse(Wire.offer(screen,"v=0","",TouchMode.ASK).getJSONObject("session").has("input"))
        val a = Wire.text("Hello")
        assertEquals("input.text.append", a.getString("type"))
        assertNotEquals(a.getString("event_id"), Wire.text("Hello").getString("event_id"))
        assertNotEquals(a.getString("submission_id"), Wire.text("Hello").getString("submission_id"))
    }

    private fun update(id: String, kind: String, op: String = "ready") = JSONObject()
        .put("op",op).put("command_id",id).put("command",cmd(kind))
    private fun batch(vararg items: JSONObject) = Wire.event("computer.commands")
        .put("updates", JSONArray(items.toList()))

    private val sent = mutableListOf<JSONObject>()
    private val calls = mutableListOf<String>()
    private var stopped = false
    private var pending: ((Boolean) -> Unit)? = null
    private var time = 1_000_000L
    private val queue = Commands({ time++ }, { sent.add(it) }, { command, done ->
        val kind = command.getString("type")
        calls.add(kind)
        when (kind) {
            "computer.click" -> pending = done
            "computer.invalid" -> error("unsupported")
            else -> done(true)
        }
    }, { stopped = true })

    @Test fun earlyOrPartialUpdateDoesNotExecute() {
        assertThrows(IllegalStateException::class.java) { queue.receive(batch(update("1","click"))) }
        queue.receive(Wire.event("session.created"))
        queue.receive(batch(update("1","click","begin"), update("1","click","delta")))
        assertTrue(calls.isEmpty())
        assertTrue(sent.isEmpty())
    }

    @Test fun duplicateReadyWaitsForDecisionAndAcknowledgesOnceInOrder() {
        queue.receive(Wire.event("session.created"))
        queue.receive(batch(update("a","click"), update("a","click"), update("b","ink")))
        queue.receive(batch(update("c","invalid")))
        assertEquals(listOf("computer.click"), calls)
        assertTrue(sent.isEmpty())
        pending!!(false)
        pending!!(true)
        queue.receive(batch(update("b","ink")))
        assertEquals(listOf("computer.click","computer.ink","computer.invalid"), calls)
        assertEquals(3, sent.map { it.getString("event_id") }.distinct().size)
        assertTrue(sent.all { it.getString("type") == "computer.command.results" })
        val results = sent.map { it.getJSONArray("results").getJSONObject(0) }
        assertEquals(listOf("a", "b", "c"), results.map { it.getString("command_id") })
        assertEquals(listOf("failed", "succeeded", "failed"), results.map { it.getString("status") })
        assertEquals(listOf(1000000L, 1000001L, 1000002L), results.map { it.get("timestamp") })
    }

    @Test fun disconnectDiscardsLateGestureAndQueuedActions() {
        queue.receive(Wire.event("session.created"))
        queue.receive(batch(update("a","click"), update("b","ink")))
        queue.close()
        pending!!(true)
        assertTrue(sent.isEmpty())
        assertEquals(listOf("computer.click"), calls)
    }

    @Test fun hangupAcknowledgesThenClosesTheQueue() {
        queue.receive(Wire.event("session.created"))
        queue.receive(batch(update("a","hangup"), update("b","click")))
        assertTrue(stopped)
        assertEquals("a", sent.single().getJSONArray("results").getJSONObject(0).getString("command_id"))
        assertTrue(calls.isEmpty())
    }
}
