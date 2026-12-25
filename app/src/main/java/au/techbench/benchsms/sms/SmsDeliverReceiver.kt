package au.techbench.benchsms.sms

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsMessage
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.store.MessageLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Default-SMS-app inbound hook. Reassembles multipart messages by sender,
 * writes them to the system SMS provider (required of the default app),
 * then pushes to BenchSMS.
 */
class SmsDeliverReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Protected broadcast, but verify anyway -- cheap insurance.
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (parts.isEmpty()) return

        // Group PDUs by sender -- a multipart text arrives as several SmsMessages
        val bySender = parts.groupBy { it.displayOriginatingAddress ?: "unknown" }
        val async = goAsync()
        Thread {
            try {
                bySender.forEach { (from, group) ->
                    val body = group.joinToString("") { it.displayMessageBody ?: it.messageBody ?: "" }
                    val whenMs = group.first().timestampMillis
                    writeToProvider(context, from, body, whenMs)
                    val api = ApiClient(context)
                    val ok = api.postInbound(
                        from = from,
                        body = body,
                        type = "sms",
                        receivedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(whenMs))
                    )
                    MessageLog.log(context, "in", "sms", from, body,
                        if (ok) "received" else "received-offline")
                    if (!ok) {
                        api.postInbound("bench-diag", "[diag] sms: server postInbound failed", "sms")
                    }
                }
            } catch (t: Throwable) {
                MessageLog.log(context, "in", "diag", "bench-diag",
                    "sms inbound: ${t.javaClass.simpleName}: ${t.message}", "diag")
                try {
                    ApiClient(context).postInbound(
                        "bench-diag", "[diag] sms inbound: ${t.javaClass.simpleName}: ${t.message}", "sms")
                } catch (_: Throwable) { }
            } finally {
                async.finish()
            }
        }.start()
    }

    private fun writeToProvider(context: Context, from: String, body: String, whenMs: Long) {
        try {
            val v = ContentValues().apply {
                put(Telephony.Sms.Inbox.ADDRESS, from)
                put(Telephony.Sms.Inbox.BODY, body)
                put(Telephony.Sms.Inbox.DATE, whenMs)
                put(Telephony.Sms.Inbox.READ, 0)
                put(Telephony.Sms.Inbox.SEEN, 0)
            }
            context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, v)
        } catch (_: Exception) {
            // Not the default SMS app (or old ROM) -- gateway still gets the text.
        }
    }
}
