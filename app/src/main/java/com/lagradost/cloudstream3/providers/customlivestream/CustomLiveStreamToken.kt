package com.lagradost.cloudstream3.providers.customlivestream

import android.util.Base64
import org.json.JSONObject
import java.util.Locale

/**
 * Side-effect-free helpers for the JWTs issued by the site.
 *
 * Keeping this in one place means the provider and the session store can never disagree about
 * what counts as a guest token, an expired token, or which of two tokens is newer.
 */
internal object CustomLiveStreamToken {
    /** Small allowance for device/server clock drift when judging expiry. */
    private const val CLOCK_SKEW_MS = 5 * 60 * 1000L

    /** Decodes the JWT payload, or returns null when the value is not a decodable token. */
    fun json(token: String): JSONObject? {
        val payload = token.split(".").getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
            val bytes = Base64.decode(
                padded,
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
            )
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrNull()
    }

    /** JWT `exp` in milliseconds; 0 when the claim is absent or malformed. */
    fun expiryMillis(token: String): Long {
        val seconds = json(token)?.optLong("exp", 0L) ?: 0L
        return if (seconds > 0L) seconds * 1000L else 0L
    }

    /** True only when the token carries a positive `exp` that is already in the past. */
    fun isExpired(token: String, now: Long = System.currentTimeMillis()): Boolean {
        val expiry = expiryMillis(token)
        return expiry > 0L && expiry + CLOCK_SKEW_MS < now
    }

    /**
     * True for the guest identity the website creates before any login.
     *
     * Current tokens carry the account kind inside a nested `sub` JSON string. The old
     * "contains guest" check never matched this shape, so a browser guest token was treated as
     * an account and the preview path never ran.
     */
    fun isGuest(token: String): Boolean {
        val payload = json(token) ?: return false
        val sub = runCatching { JSONObject(payload.optString("sub")) }.getOrNull()
        if (sub != null) {
            when (sub.optString("type").trim().lowercase(Locale.US)) {
                "guest" -> return true
                "user" -> return false
            }
            if (sub.optString("customerType").trim().equals("nu", ignoreCase = true)) {
                return true
            }
        }
        // Older tokens may not nest `sub`; compare unescaped text only for the exact kinds.
        val flat = payload.toString().replace("\\\"", "\"")
        return flat.contains("\"type\":\"guest\"", ignoreCase = true) ||
            flat.contains("\"accountType\":1", ignoreCase = true)
    }
}
