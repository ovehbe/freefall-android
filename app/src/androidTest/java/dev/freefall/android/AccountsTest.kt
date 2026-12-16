package dev.freefall.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Temporary preferences, Android Keystore, synthetic claims and no requests. */
@RunWith(AndroidJUnit4::class)
class AccountsTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = "test-vault-" + java.util.UUID.randomUUID()
    private val prefs = app.getSharedPreferences(file, Context.MODE_PRIVATE)
    private val context = object : ContextWrapper(app) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            require(name == "vault")
            return prefs
        }
    }
    private val vault = Accounts(context)

    @After fun cleanup() { app.deleteSharedPreferences(file) }

    private fun fixture(account: String): JSONObject {
        val claims = JSONObject().put("https://api.openai.com/auth",
            JSONObject().put("chatgpt_account_id", account))
        val body = Base64.encodeToString(claims.toString().toByteArray(),
            Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
        return JSONObject().put("access_token", "fake.$body.unsigned")
            .put("refresh_token", "local-test-only")
    }

    @Test fun encryptedProfilesSurviveReopenAndCanBeSwitchedAndRemoved() {
        val work = fixture("workspace-a")
        vault.add(work, "Work label")
        vault.add(fixture("workspace-b"), "Personal label")
        val saved = prefs.getString("profiles", null)!!
        assertFalse(saved.contains("Work label"))
        assertFalse(saved.contains(work.getString("access_token")))
        assertFalse(saved.contains("local-test-only"))
        val reopened = Accounts(context)
        assertEquals("Personal label", reopened.selected()?.label)
        reopened.select("workspace-a")
        val credential = runBlocking { reopened.credentials("workspace-a") }
        assertEquals("workspace-a", credential.account)
        assertEquals(work.getString("access_token"), credential.access)
        assertEquals("Work label", reopened.selected()?.label)
        reopened.remove("workspace-a")
        assertNull(reopened.selected())
        assertEquals("workspace-b", reopened.profiles().single().id)
        reopened.reset()
        assertTrue(reopened.profiles().isEmpty())
    }

    @Test fun tamperingFailsClosedAndResetRestoresAccess() {
        vault.add(fixture("local-only"), "Fixture")
        val bytes = Base64.decode(prefs.getString("profiles", null), Base64.NO_WRAP)
        bytes[12] = (bytes[12].toInt() xor 1).toByte()
        prefs.edit().putString("profiles", Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
        assertTrue(runCatching { vault.selected() }.isFailure)
        vault.reset()
        assertNull(vault.selected())
    }
}
