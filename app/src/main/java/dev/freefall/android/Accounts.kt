package dev.freefall.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class PublicError(val detail: String) : Exception(detail)
class Profile(val id: String, val label: String)
class Credential(val access: String, val account: String)

/** Only the public client identifier is compiled in. No desktop login files. */
object Api {
    private const val ISSUER = "https://auth.openai.com"
    private const val CLIENT = "app_EMoamEEZ73f0CkXaXp7hrann"
    const val VERIFY = "$ISSUER/codex/device"
    private const val DEVICE = "$ISSUER/api/accounts/deviceauth"
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(25, TimeUnit.SECONDS).build()
    private fun JSONObject.body() = toString().toRequestBody("application/json".toMediaType())

    private suspend fun post(url: String, body: RequestBody, credential: Credential? = null,
                             polling: Boolean = false): JSONObject? {
        val request = Request.Builder().url(url).post(body).header("Accept", "application/json")
            .header("User-Agent", "FreefallAndroid/0.1.0")
        if (credential != null) {
            check(url == "https://chatgpt.com/realtime/sd")
            request.header("Authorization", "Bearer ${credential.access}")
                .header("chatgpt-account-id", credential.account)
                .header("oai-client-version", "26.1213.1002518")
        }
        return suspendCancellableCoroutine { cont ->
            val call = http.newCall(request.build())
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(PublicError("Connection failed. Check your network and try again."))
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val code = it.code
                        if (polling && (code == 403 || code == 404)) {
                            cont.resume(null)
                            return
                        }
                        if (!it.isSuccessful) {
                            val message = when {
                                credential != null && code == 403 -> "Skydive access was denied for this account."
                                credential != null && code == 401 -> "Session expired. Sign in again."
                                credential != null -> "Skydive declined the session (HTTP $code)."
                                else -> "Sign-in failed (HTTP $code). Check device code access in ChatGPT settings."
                            }
                            cont.resumeWithException(PublicError(message))
                            return
                        }
                        val data = runCatching { JSONObject(it.body!!.string()) }.getOrNull()
                        if (data == null) cont.resumeWithException(PublicError("Could not read the service response."))
                        else cont.resume(data)
                    }
                }
            })
        }
    }

    suspend fun login(show: (String) -> Unit): JSONObject {
        val init = post("$DEVICE/usercode", JSONObject().put("client_id", CLIENT).body())!!
        val code = init.optString("user_code").ifEmpty { init.getString("usercode") }
        val interval = init.optString("interval").toLongOrNull()?.coerceIn(2, 60) ?: 5
        val poll = JSONObject().put("device_auth_id", init.getString("device_auth_id")).put("user_code", code)
        show(code)
        return withTimeoutOrNull(15 * 60_000L) {
            var auth: JSONObject? = null
            while (auth == null) {
                delay(interval * 1000)
                auth = post("$DEVICE/token", poll.body(), polling = true)
            }
            post("$ISSUER/oauth/token", FormBody.Builder()
                .add("grant_type", "authorization_code").add("code", auth.getString("authorization_code"))
                .add("client_id", CLIENT).add("code_verifier", auth.getString("code_verifier"))
                .add("redirect_uri", "$ISSUER/deviceauth/callback").build())
        } ?: throw PublicError("This code expired. Request a new sign-in code.")
    }

    suspend fun refresh(token: String) = post("$ISSUER/oauth/token", JSONObject()
        .put("grant_type","refresh_token").put("client_id", CLIENT).put("refresh_token", token).body())!!

    suspend fun signal(offer: JSONObject, credential: Credential): String {
        val answer = post("https://chatgpt.com/realtime/sd", offer.body(), credential)!!
        return answer.getJSONObject("transport").getString("sdp").also { require(it.startsWith("v=0")) }
    }
}

class Accounts(context: Context) {
    private val settings = context.getSharedPreferences("vault", Context.MODE_PRIVATE)
    private val alias = "freefall.profiles.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
    }

    private fun load(): JSONObject {
        val encoded = settings.getString("profiles", null) ?: return JSONObject()
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
        return JSONObject(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8))
    }

    private fun store(db: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(db.toString().toByteArray())
        check(settings.edit().putString("profiles", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
    }

    fun profiles(): List<Profile> {
        val db = load()
        return db.keys().asSequence().filter { it != "selected" }.map {
            Profile(it, db.getJSONObject(it).getString("label"))
        }.toList()
    }

    fun selected(): Profile? {
        val db = load()
        val id = db.optString("selected")
        val data = db.optJSONObject(id) ?: return null
        return Profile(id, data.getString("label"))
    }

    fun select(id: String) {
        val db = load()
        require(db.optJSONObject(id) != null)
        store(db.put("selected", id))
    }

    fun remove(id: String) {
        val db = load()
        db.remove(id)
        if (id == db.optString("selected")) db.remove("selected")
        store(db)
    }

    fun reset() { settings.edit().clear().apply() }

    // Decode only tokens received from the fixed HTTPS issuer. The remote service
    // verifies authorization. Never accept a token via Intent, file or clipboard.
    private fun claims(jwt: String): JSONObject {
        val data = jwt.split('.').getOrNull(1) ?: return JSONObject()
        return JSONObject(String(Base64.decode(data, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8))
    }

    private fun account(data: JSONObject) =
        data.optJSONObject("https://api.openai.com/auth")?.optString("chatgpt_account_id").orEmpty()

    fun add(tokens: JSONObject, label: String) {
        val access = tokens.getString("access_token")
        val id = account(claims(access)).ifBlank { account(claims(tokens.optString("id_token"))) }
        if (id.isBlank() || id == "selected") throw PublicError("No ChatGPT workspace ID in this sign-in.")
        val item = JSONObject().put("label", label).put("access", access)
            .put("refresh", tokens.optString("refresh_token"))
        store(load().put(id, item).put("selected", id))
    }

    suspend fun credentials(id: String): Credential = withContext(Dispatchers.IO) {
        val db = load()
        val data = db.optJSONObject(id) ?: throw PublicError("Select an account first.")
        var access = data.getString("access")
        if (claims(access).optLong("exp", Long.MAX_VALUE) < System.currentTimeMillis()/1000 + 90) {
            val refresh = data.optString("refresh")
            if (refresh.isBlank()) throw PublicError("Sign in again to renew this account.")
            val tokens = Api.refresh(refresh)
            access = tokens.getString("access_token")
            require(account(claims(access)).ifEmpty { id } == id)
            data.put("access", access).put("refresh", tokens.optString("refresh_token").ifBlank { refresh })
            store(db)
        }
        Credential(access, id)
    }
}
