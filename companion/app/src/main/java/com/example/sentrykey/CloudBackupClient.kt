package com.example.sentrykey

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Surfaced to the UI with a human-readable message (often straight from the server). */
class CloudException(message: String) : Exception(message)

/** Thrown on HTTP 409 when the server vault advanced past the client's base revision. */
class CloudConflictException(val currentRev: Int) : Exception("Vault changed on another device.")

/**
 * Talks to the SentryKey zero-knowledge backup server (see /server). Only ever
 * sends the derived authKey and the already-encrypted vault envelope — never the
 * master password or plaintext secrets.
 */
object CloudBackupClient {
    // ⬇⬇⬇ Default backup server. Overridable in the app's Cloud Backup screen
    // (e.g. http://10.0.2.2:3000 for an emulator hitting a local dev server).
    // This points at your domain — it works once the /server app is deployed
    // there over HTTPS with DNS pointed at the host.
    const val DEFAULT_SERVER_URL = "https://sentrykey.app"

    data class BackupMeta(val filename: String, val timestamp: String, val sizeBytes: Long)

    /** Registers a new account. Throws [CloudException] on any server-side rejection. */
    suspend fun register(baseUrl: String, username: String, authKey: String) =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply {
                put("username", username)
                put("authKey", authKey)
            }
            request(baseUrl, "/api/auth/register", "POST", body = body)
            Unit
        }

    /** Logs in and returns the session token. */
    suspend fun login(baseUrl: String, username: String, authKey: String): String =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply {
                put("username", username)
                put("authKey", authKey)
            }
            val res = request(baseUrl, "/api/auth/login", "POST", body = body)
            res.optString("token").ifEmpty { throw CloudException("Login did not return a session token.") }
        }

    /** Lists the user's stored backups, newest first. */
    suspend fun listBackups(baseUrl: String, token: String): List<BackupMeta> =
        withContext(Dispatchers.IO) {
            val res = request(baseUrl, "/api/backups", "GET", token = token)
            val arr = res.optJSONArray("backups") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                BackupMeta(
                    filename = o.getString("filename"),
                    timestamp = o.optString("timestamp", o.getString("filename")),
                    sizeBytes = o.optLong("sizeBytes", 0)
                )
            }
        }

    /** Server-assigned filename + the new vault revision after an upload. */
    data class UploadResult(val filename: String, val rev: Int)

    /**
     * Uploads an encrypted envelope. If [baseRev] is non-null it's sent as
     * X-Base-Rev for optimistic concurrency — the server replies 409 (surfaced as
     * [CloudConflictException]) if another device uploaded since. Pass null to
     * force the upload (legacy behavior, e.g. the manual "back up now" button).
     */
    suspend fun uploadBackup(baseUrl: String, token: String, envelopeJson: String, baseRev: Int? = null): UploadResult =
        withContext(Dispatchers.IO) {
            val headers = baseRev?.let { mapOf("X-Base-Rev" to it.toString()) }
            val text = requestRaw(baseUrl, "/api/backups/upload", "POST", token = token, payload = envelopeJson, extraHeaders = headers)
            val res = if (text.isBlank()) JSONObject() else JSONObject(text)
            UploadResult(res.optString("filename"), res.optInt("rev", 0))
        }

    /** Downloads a backup's raw encrypted envelope JSON. */
    suspend fun downloadBackup(baseUrl: String, token: String, filename: String): String =
        withContext(Dispatchers.IO) {
            requestRaw(baseUrl, "/api/backups/file/$filename", "GET", token = token)
        }

    // ---- Account recovery ----

    data class RecoveryStart(val otpRequired: Boolean, val sentTo: List<String>, val salt: String)
    data class RecoveryMaterial(val blob: String, val vault: String?)

    /** Enrolls recovery for the signed-in user (client already wrapped the encKey). */
    suspend fun setupRecovery(
        baseUrl: String, token: String, salt: String, blob: String, authKey: String,
        email: String, phone: String
    ) = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            put("salt", salt); put("blob", blob); put("authKey", authKey)
            put("email", email); put("phone", phone)
        }
        request(baseUrl, "/api/recovery/setup", "POST", token = token, body = body)
        Unit
    }

    /** Begins recovery; sends an OTP if a channel is configured. */
    suspend fun recoveryStart(baseUrl: String, username: String): RecoveryStart =
        withContext(Dispatchers.IO) {
            val res = request(baseUrl, "/api/recovery/start", "POST", body = JSONObject().put("username", username))
            val arr = res.optJSONArray("sentTo") ?: JSONArray()
            RecoveryStart(res.optBoolean("otpRequired", false), (0 until arr.length()).map { arr.getString(it) }, res.getString("salt"))
        }

    /**
     * Fetches the wrapped recovery material + latest vault ciphertext. The caller
     * must present [recoveryAuthKey] (derived from the recovery key + the salt from
     * [recoveryStart]) so the server can verify possession before releasing it.
     */
    suspend fun recoveryFetch(baseUrl: String, username: String, recoveryAuthKey: String, otp: String?): RecoveryMaterial =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("username", username).put("recoveryAuthKey", recoveryAuthKey)
            if (!otp.isNullOrBlank()) body.put("otp", otp)
            val res = request(baseUrl, "/api/recovery/fetch", "POST", body = body)
            RecoveryMaterial(res.getString("blob"), res.optString("vault").ifEmpty { null })
        }

    /** Finalizes recovery (rotate login + recovery, store re-encrypted vault); returns a session token. */
    suspend fun recoveryReset(
        baseUrl: String, username: String, recoveryAuthKey: String, otp: String?,
        newAuthKey: String, newRecoverySalt: String, newRecoveryBlob: String, newRecoveryAuthKey: String,
        vault: String
    ): String = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            put("username", username)
            put("recoveryAuthKey", recoveryAuthKey)
            if (!otp.isNullOrBlank()) put("otp", otp)
            put("newAuthKey", newAuthKey)
            put("newRecovery", JSONObject().apply {
                put("salt", newRecoverySalt); put("blob", newRecoveryBlob); put("authKey", newRecoveryAuthKey)
            })
            put("vault", vault)
        }
        val res = request(baseUrl, "/api/recovery/reset", "POST", body = body)
        res.optString("token").ifEmpty { throw CloudException("Recovery did not return a session token.") }
    }

    // ---- HTTP plumbing ----

    private fun normalize(baseUrl: String) = baseUrl.trim().trimEnd('/')

    /** Performs a request and parses a JSON object response; throws [CloudException] on non-2xx. */
    private fun request(
        baseUrl: String,
        path: String,
        method: String,
        token: String? = null,
        body: JSONObject? = null,
        rawBody: String? = null
    ): JSONObject {
        val text = requestRaw(baseUrl, path, method, token, body?.toString() ?: rawBody)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun requestRaw(
        baseUrl: String,
        path: String,
        method: String,
        token: String? = null,
        payload: String? = null,
        extraHeaders: Map<String, String>? = null
    ): String {
        val url = URL(normalize(baseUrl) + path)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Accept", "application/json")
            if (token != null) setRequestProperty("X-Session-Token", token)
            // Proves this is the official app so the server's reCAPTCHA gate lets us
            // through (the phone app can't run reCAPTCHA). Empty in local builds.
            if (BuildConfig.APP_API_KEY.isNotEmpty()) {
                setRequestProperty("X-SentryKey-App-Key", BuildConfig.APP_API_KEY)
            }
            extraHeaders?.forEach { (k, v) -> setRequestProperty(k, v) }
            if (payload != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (payload != null) {
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 409) {
                val rev = try { JSONObject(text).optInt("currentRev", 0) } catch (e: Exception) { 0 }
                throw CloudConflictException(rev)
            }
            if (code !in 200..299) {
                throw CloudException(parseError(text, code))
            }
            return text
        } catch (e: CloudException) {
            throw e
        } catch (e: CloudConflictException) {
            throw e
        } catch (e: Exception) {
            throw CloudException("Couldn't reach the server. Check the URL and your connection.")
        } finally {
            conn.disconnect()
        }
    }

    private fun parseError(body: String, code: Int): String =
        try {
            JSONObject(body).optString("error").ifEmpty { "Server error ($code)." }
        } catch (e: Exception) {
            "Server error ($code)."
        }
}
