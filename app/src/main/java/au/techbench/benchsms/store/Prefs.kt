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
        get() = p(this).getString("device_token", "") ?: ""
        set(v) = p(this).edit().putString("device_token", v).apply()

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

    fun Context.paired() = serverUrl.isNotBlank() && pairedDeviceToken.isNotBlank()
}
