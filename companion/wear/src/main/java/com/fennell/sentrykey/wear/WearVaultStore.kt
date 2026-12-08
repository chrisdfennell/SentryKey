package com.fennell.sentrykey.wear

import android.content.Context

/** Local persistence for the vault synced from the phone (survives reboots). */
object WearVaultStore {
    private const val PREFS = "wear_vault"
    private const val KEY = "vault_string"

    fun save(context: Context, vaultString: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, vaultString).apply()
    }

    fun getAccounts(context: Context): List<WearAccount> =
        parseVaultString(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: "")
}

// "label:secret,label:secret" with optional per-entry ";d=..;p=.." params — split
// each entry on its LAST colon (labels may contain colons; a Base32 secret never
// does), then split the secret side on ';' for params. Mirrors the phone/watch.
// Top-level so it can be unit-tested without an Android Context.
fun parseVaultString(s: String): List<WearAccount> {
    if (s.isBlank()) return emptyList()
    val out = ArrayList<WearAccount>()
    for (raw in s.split(",")) {
        val pair = raw.trim()
        val colon = pair.lastIndexOf(':')
        if (colon <= 0) continue
        val label = pair.substring(0, colon).trim()
        val secretBlob = pair.substring(colon + 1).trim()
        val parts = secretBlob.split(";")
        val secret = parts[0].trim()
        var digits = 6
        var period = 30
        for (k in 1 until parts.size) {
            val t = parts[k].trim()
            when {
                t.startsWith("d=") -> t.substring(2).toIntOrNull()?.let { digits = it.coerceIn(6, 8) }
                t.startsWith("p=") -> t.substring(2).toIntOrNull()?.takeIf { it in 1..300 }?.let { period = it }
            }
        }
        if (label.isNotEmpty() && secret.isNotEmpty()) out.add(WearAccount(label, secret, digits, period))
    }
    return out
}
