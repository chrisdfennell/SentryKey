package com.example.sentrykey

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class TwoFactorAccount(val label: String, val secret: String)

/**
 * Thrown when the encrypted vault blob exists but can't be decrypted (e.g. the
 * Keystore key was invalidated by an OS/biometric change, or the blob is corrupt).
 * Callers must treat this as "vault temporarily unreadable" — NOT as "empty vault" —
 * and must never overwrite the existing ciphertext, or the secrets are lost for good.
 */
class VaultLockedException(message: String) : Exception(message)

class VaultStorage(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("sentry_key_vault", Context.MODE_PRIVATE)

    // Encrypted-at-rest key. The legacy plaintext key ("accounts") is read once
    // for migration, then cleared the next time the vault is saved.
    private val encKey = "accounts_enc"
    private val legacyKey = "accounts"

    fun getAccounts(): List<TwoFactorAccount> {
        val plaintextJson = readDecryptedJson() ?: return emptyList()
        val accounts = ArrayList<TwoFactorAccount>()
        try {
            val arr = JSONArray(plaintextJson)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                accounts.add(TwoFactorAccount(obj.getString("label"), obj.getString("secret")))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return accounts
    }

    // Returns the accounts JSON, decrypting the encrypted blob if present, else
    // falling back to the legacy plaintext entry (pre-encryption installs).
    private fun readDecryptedJson(): String? {
        prefs.getString(encKey, null)?.let { blob ->
            return try {
                CryptoManager.decrypt(blob)
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
        return prefs.getString(legacyKey, null)
    }

    /**
     * True when an encrypted vault blob is stored but currently can't be decrypted.
     * In this state [getAccounts] returns an empty list (it can't read anything), so
     * the vault must be treated as *locked*, not *empty* — see [saveAccounts].
     */
    fun isVaultLocked(): Boolean {
        val blob = prefs.getString(encKey, null) ?: return false
        return try {
            CryptoManager.decrypt(blob)
            false
        } catch (e: Exception) {
            true
        }
    }

    fun saveAccounts(accounts: List<TwoFactorAccount>) {
        // Guard against the silent-data-loss path: if the existing ciphertext is
        // present but unreadable, getAccounts() returned emptyList() and a caller
        // may now be about to persist that empty (or partial) list on top of the
        // real vault, destroying it permanently. Refuse — preserve the ciphertext
        // and surface the locked state instead of overwriting it.
        if (isVaultLocked()) {
            throw VaultLockedException("Vault is locked (blob present but undecryptable); refusing to overwrite.")
        }
        val arr = JSONArray()
        for (acc in accounts) {
            val obj = JSONObject()
            obj.put("label", acc.label)
            obj.put("secret", acc.secret)
            arr.put(obj)
        }
        val encrypted = CryptoManager.encrypt(arr.toString())
        // Write the encrypted blob and drop any legacy plaintext in one commit.
        prefs.edit()
            .putString(encKey, encrypted)
            .remove(legacyKey)
            .apply()
    }

    fun toVaultString(accounts: List<TwoFactorAccount>): String {
        return accounts.joinToString(",") { "${it.label}:${it.secret}" }
    }

    // ---- Optional BLE sync passphrase (Keystore-encrypted, like the vault) ----

    private val syncPassKey = "sync_pass_enc"

    /** The configured sync passphrase, or "" if none. Must match the watch setting. */
    fun getSyncPassphrase(): String {
        val blob = prefs.getString(syncPassKey, null) ?: return ""
        return try {
            CryptoManager.decrypt(blob)
        } catch (e: Exception) {
            ""
        }
    }

    fun setSyncPassphrase(passphrase: String) {
        val edit = prefs.edit()
        if (passphrase.isEmpty()) {
            edit.remove(syncPassKey)
        } else {
            edit.putString(syncPassKey, CryptoManager.encrypt(passphrase))
        }
        edit.apply()
    }

    // ---- Cloud backup account (stay-signed-in) ----
    // Server URL + username (prefill), the session token, AND the derived vault
    // encryption key are persisted so auto-backup can run silently. The token and
    // encKey are wrapped by the Android Keystore (CryptoManager). The master
    // PASSWORD itself is still never stored — only the derived encKey.

    private val cloudUrlKey = "cloud_url"
    private val cloudUserKey = "cloud_user"
    private val cloudTokenKey = "cloud_token_enc"
    private val cloudEncKeyKey = "cloud_enckey_enc"
    private val onboardedKey = "onboarded"
    private val lastSyncHashKey = "cloud_last_sync_hash"
    private val cloudVaultRevKey = "cloud_vault_rev"

    fun getCloudServerUrl(): String =
        prefs.getString(cloudUrlKey, null) ?: CloudBackupClient.DEFAULT_SERVER_URL

    fun setCloudServerUrl(url: String) {
        prefs.edit().putString(cloudUrlKey, url.trim()).apply()
    }

    fun getCloudUsername(): String = prefs.getString(cloudUserKey, "") ?: ""

    fun setCloudUsername(username: String) {
        prefs.edit().putString(cloudUserKey, username.trim()).apply()
    }

    fun getCloudToken(): String {
        val blob = prefs.getString(cloudTokenKey, null) ?: return ""
        return try {
            CryptoManager.decrypt(blob)
        } catch (e: Exception) {
            ""
        }
    }

    fun setCloudToken(token: String) {
        val edit = prefs.edit()
        if (token.isEmpty()) edit.remove(cloudTokenKey)
        else edit.putString(cloudTokenKey, CryptoManager.encrypt(token))
        edit.apply()
    }

    /** The persisted vault encryption key (Keystore-wrapped), or null if signed out. */
    fun getCloudEncKey(): ByteArray? {
        val blob = prefs.getString(cloudEncKeyKey, null) ?: return null
        return try {
            android.util.Base64.decode(CryptoManager.decrypt(blob), android.util.Base64.NO_WRAP)
        } catch (e: Exception) {
            null
        }
    }

    fun setCloudEncKey(encKey: ByteArray?) {
        val edit = prefs.edit()
        if (encKey == null) {
            edit.remove(cloudEncKeyKey)
        } else {
            val b64 = android.util.Base64.encodeToString(encKey, android.util.Base64.NO_WRAP)
            edit.putString(cloudEncKeyKey, CryptoManager.encrypt(b64))
        }
        edit.apply()
    }

    /** True when we have everything needed for silent cloud auto-backup. */
    fun isCloudSignedIn(): Boolean =
        getCloudToken().isNotEmpty() && getCloudEncKey() != null && getCloudServerUrl().isNotBlank()

    /** Clears the cloud session (sign out). Leaves server URL + username for prefill. */
    fun clearCloudSession() {
        prefs.edit().remove(cloudTokenKey).remove(cloudEncKeyKey).remove(lastSyncHashKey).remove(cloudVaultRevKey).apply()
    }

    // ---- First-run onboarding + sync bookkeeping ----

    fun isOnboarded(): Boolean = prefs.getBoolean(onboardedKey, false)
    fun setOnboarded(done: Boolean) { prefs.edit().putBoolean(onboardedKey, done).apply() }

    // Whether the user chose "use without cloud" at the startup login gate, so we
    // don't keep prompting. Reset on sign-out so signing out re-prompts next launch.
    private val cloudOfflineKey = "cloud_offline_chosen"
    fun isCloudGateDismissed(): Boolean = prefs.getBoolean(cloudOfflineKey, false)
    fun setCloudGateDismissed(dismissed: Boolean) { prefs.edit().putBoolean(cloudOfflineKey, dismissed).apply() }

    /** Hash of the vault at last successful cloud backup — lets background sync skip no-op uploads. */
    fun getLastSyncHash(): String = prefs.getString(lastSyncHashKey, "") ?: ""
    fun setLastSyncHash(hash: String) { prefs.edit().putString(lastSyncHashKey, hash).apply() }

    /** Server vault revision we last synced from — drives multi-device conflict detection. */
    fun getCloudVaultRev(): Int = prefs.getInt(cloudVaultRevKey, 0)
    fun setCloudVaultRev(rev: Int) { prefs.edit().putInt(cloudVaultRevKey, rev).apply() }

    // Parses the watch vault string "label:secret,label:secret". Delegates to the
    // top-level parseVaultString (pure logic, unit-tested). Used by watch -> phone
    // recovery.
    fun fromVaultString(vaultString: String): List<TwoFactorAccount> = parseVaultString(vaultString)
}

// Pure parser for the watch vault string "label:secret,label:secret". Each entry
// is split on its LAST colon (labels may contain colons; a Base32 secret never
// does), mirroring the watch's parseVaultString. Kept as a top-level function so
// it can be unit-tested without an Android Context.
fun parseVaultString(vaultString: String): List<TwoFactorAccount> {
    val out = ArrayList<TwoFactorAccount>()
    if (vaultString.isBlank()) return out
    for (rawPair in vaultString.split(",")) {
        val pair = rawPair.trim()
        val colon = pair.lastIndexOf(':')
        if (colon <= 0) continue
        val label = pair.substring(0, colon).trim()
        val secret = pair.substring(colon + 1).trim()
        if (label.isNotEmpty() && secret.isNotEmpty()) {
            out.add(TwoFactorAccount(label, secret))
        }
    }
    return out
}
