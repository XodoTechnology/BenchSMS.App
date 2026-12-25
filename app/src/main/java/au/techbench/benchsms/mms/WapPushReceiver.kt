package au.techbench.benchsms.mms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import au.techbench.benchsms.net.ApiClient

class WapPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Protected broadcast, but verify anyway -- cheap insurance.
        if (intent.action != "android.provider.Telephony.WAP_PUSH_DELIVER") return
        val data = intent.getByteArrayExtra("data")
            ?: intent.getStringExtra("pdu_hex")?.let { hex ->
                try {
                    hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                } catch (_: Exception) { null }
            }
        if (data == null) {
            // Shouldn't happen, but report it -- silent drops are undebuggable.
            Thread {
                ApiClient(context).postInbound("bench-diag", "[diag] mms: WAP_PUSH with no data extra", "sms")
            }.start()
            return
        }
        val async = goAsync()
        Thread {
            try {
                MmsInbound.handlePush(context, data)
            } catch (t: Throwable) {
                try {
                    ApiClient(context).postInbound(
                        "bench-diag", "[diag] mms: unhandled ${t.javaClass.simpleName}: ${t.message}", "sms")
                } catch (_: Throwable) { }
            } finally {
                async.finish()
            }
        }.start()
    }
}
