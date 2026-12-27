package au.techbench.benchsms.store

import android.content.Context

/** Setup + credentials for the gateway link. */
object Prefs {
    private const val FILE = "benchsms"

    private fun p(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var Context.serverUrl: String
        get() = p(this).getString("server_url", "") ?: ""
        set(v) = p(this).edit().putString("server_url", v.trimEnd('/')).apply()

    var Context.pairedDeviceToken: String
        get() = TokenStore.load(this) ?: ""
        set(v) { TokenStore.save(this, v) }

    var Context.pairedDeviceId: Int
        get() = p(this).getInt("device_id", 0)
        set(v) = p(this).edit().putInt("device_id", v).apply()

    var Context.deviceName: String
        get() = p(this).getString("device_name", android.os.Build.MODEL) ?: "phone"
        set(v) = p(this).edit().putString("device_name", v).apply()

    var Context.phoneNumber: String
        get() = p(this).getString("phone_number", "") ?: ""
        set(v) = p(this).edit().putString("phone_number", v).apply()

    var Context.gatewayEnabled: Boolean
        get() = p(this).getBoolean("enabled", false)
        set(v) = p(this).edit().putBoolean("enabled", v).apply()

    var Context.lastStatus: String
        get() = p(this).getString("last_status", "idle") ?: "idle"
        set(v) = p(this).edit().putString("last_status", v).apply()

    /** Outbox poll cadence -- how often the service asks for queued messages. */
    var Context.pollIntervalSec: Int
        get() = p(this).getInt("poll_interval_sec", 30)
        set(v) = p(this).edit().putInt("poll_interval_sec", v.coerceIn(5, 3600)).apply()

    /** Max messages claimed per poll (server caps at 50). */
    var Context.batchSize: Int
        get() = p(this).getInt("batch_size", 10)
        set(v) = p(this).edit().putInt("batch_size", v.coerceIn(1, 50)).apply()

    /** Last time the update check ran -- throttles checks to once per 24h. */
    var Context.lastUpdateCheck: Long
        get() = p(this).getLong("last_update_check", 0L)
        set(v) = p(this).edit().putLong("last_update_check", v).apply()

    // --- Call handling (default-dialer role) ---

    /** Master switch: answer+hangup incoming calls, auto-SMS callers whose
     *  number matches callSmsPattern, report every attempt to the panel. */
    var Context.autoSmsOnCall: Boolean
        get() = p(this).getBoolean("auto_sms_on_call", false)
        set(v) = p(this).edit().putBoolean("auto_sms_on_call", v).apply()

    var Context.autoSmsText: String
        get() = p(this).getString("auto_sms_text",
            "Hi, we can't take calls right now but we got your number. " +
                "Reply here by text and we'll help you out.")
            ?: ""
        set(v) = p(this).edit().putString("auto_sms_text", v).apply()

    /** Regex the caller's digits must match to receive the auto-reply SMS.
     *  Matched against digits only (non-digits stripped, leading "00"
     *  removed). Default covers AU mobiles in local (04...) and
     *  international (+614...) formats. Blank = text every caller. */
    var Context.callSmsPattern: String
        get() = p(this).getString("call_sms_pattern", "^(04|614)") ?: "^(04|614)"
        set(v) = p(this).edit().putString("call_sms_pattern", v).apply()

    fun Context.paired() = serverUrl.isNotBlank() && pairedDeviceToken.isNotBlank()

    /**
     * Normalize a user-entered server URL. Bare host[:port] gets http://
     * (LAN gateways are usually plain HTTP). Returns null for anything that
     * isn't a usable http(s) URL -- including embedded credentials.
     */
    fun normalizeServerUrl(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (!s.contains("://")) s = "http://$s"
        val uri = try {
            android.net.Uri.parse(s)
        } catch (e: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank() || !uri.userInfo.isNullOrBlank()) return null
        return s.trimEnd('/')
    }
}
