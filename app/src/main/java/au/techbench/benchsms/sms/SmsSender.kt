package au.techbench.benchsms.sms

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.telephony.SmsManager
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.net.OutboxMessage
import java.util.concurrent.ConcurrentHashMap

/**
 * Sends an outbox SMS via the SIM. Emoji/unicode automatically forces UCS-2
 * and divideMessage() splits into the right number of parts.
 */
object SmsSender {

    const val ACTION_SENT = "au.techbench.benchsms.SMS_SENT"
    const val ACTION_DELIVERED = "au.techbench.benchsms.SMS_DELIVERED"
    const val EXTRA_MSG_ID = "msg_id"
    const val EXTRA_PART = "part"

    private const val PART_TIMEOUT_MS = 90_000L
    private const val DELIVERY_WINDOW_MS = 5 * 60_000L

    data class Pending(
        val total: Int,
        var done: Int = 0,
        var failedReason: String? = null,
        var sentReported: Boolean = false,
        var deliveredDone: Int = 0,
        var deliveredReported: Boolean = false,
        var deliveryFailed: Boolean = false
    )

    val pending = ConcurrentHashMap<Int, Pending>()

    fun send(ctx: Context, api: ApiClient, msg: OutboxMessage) {
        val sms = ctx.getSystemService(SmsManager::class.java)
            ?: run { api.reportResult(msg.id, "failed", "no telephony service"); return }
        val body = msg.body ?: ""
        val parts = sms.divideMessage(body).filter { it.isNotEmpty() }
        if (parts.isEmpty()) {
            api.reportResult(msg.id, "failed", "empty body")
            return
        }
        pending[msg.id] = Pending(parts.size)
        armWatchdog(api, msg.id)

        val sentIntents = ArrayList<PendingIntent>()
        val deliveryIntents = ArrayList<PendingIntent>()
        parts.forEachIndexed { i, _ ->
            sentIntents.add(pendingIntent(ctx, msg.id, ACTION_SENT, i))
            deliveryIntents.add(pendingIntent(ctx, msg.id, ACTION_DELIVERED, i))
        }

        try {
            sms.sendMultipartTextMessage(msg.to, null, ArrayList(parts), sentIntents, deliveryIntents)
        } catch (e: Exception) {
            pending.remove(msg.id)
            api.reportResult(msg.id, "failed", e.message ?: "send failed")
        }
    }

    /**
     * Two timers per message:
     *  - 90s: if the radio never reported all parts sent, fail the message.
     *  - 5min: delivery reports can lag 'sent' by minutes; once the window
     *    closes the entry is dropped and 'sent' stands as the final status.
     * The entry deliberately survives the 'sent' report so late delivery
     * reports still reach onDeliveredResult.
     */
    fun armWatchdog(api: ApiClient, msgId: Int) {
        Handler(Looper.getMainLooper()).postDelayed({
            val p = pending[msgId] ?: return@postDelayed
            synchronized(p) {
                if (p.sentReported) return@postDelayed
                p.sentReported = true
                pending.remove(msgId)
                val detail = "timed out waiting for radio (${p.done}/${p.total} parts)"
                Thread { api.reportResult(msgId, "failed", detail) }.start()
            }
        }, PART_TIMEOUT_MS)
        Handler(Looper.getMainLooper()).postDelayed({ pending.remove(msgId) }, DELIVERY_WINDOW_MS)
    }

    private fun pendingIntent(ctx: Context, msgId: Int, action: String, part: Int): PendingIntent {
        val intent = Intent(action)
            .setPackage(ctx.packageName)
            .putExtra(EXTRA_MSG_ID, msgId)
            .putExtra(EXTRA_PART, part)
        // Different actions never collide (filterEquals includes action);
        // requestCode only needs to be unique per msg+part within an action.
        return PendingIntent.getBroadcast(
            ctx, msgId * 1000 + part, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Called by SmsSentReceiver for every part. */
    fun onPartResult(ctx: Context, api: ApiClient, msgId: Int, resultCode: Int) {
        val p = pending[msgId] ?: return
        synchronized(p) {
            if (p.sentReported) return
            p.done++
            if (resultCode != Activity.RESULT_OK && p.failedReason == null) {
                p.failedReason = errorName(resultCode)
            }
            if (p.failedReason != null) {
                p.sentReported = true
                pending.remove(msgId)
                api.reportResult(msgId, "failed", p.failedReason)
            } else if (p.done >= p.total) {
                p.sentReported = true
                // Keep the entry -- carrier delivery reports arrive later.
                // If 'delivered' somehow beat us here, don't downgrade it.
                if (!p.deliveredReported) {
                    api.reportResult(msgId, "sent", segments = p.total)
                }
            }
        }
    }

    /** Called by SmsSentReceiver for carrier delivery reports. */
    fun onDeliveredResult(ctx: Context, api: ApiClient, msgId: Int, resultCode: Int) {
        val p = pending[msgId] ?: return
        synchronized(p) {
            if (p.deliveredReported || p.deliveryFailed) return
            // resultCode != RESULT_OK on a delivery intent means carrier said failed
            if (resultCode != Activity.RESULT_OK) {
                p.deliveryFailed = true
                return
            }
            p.deliveredDone++
            if (p.deliveredDone >= p.total) {
                p.deliveredReported = true
                api.reportResult(msgId, "delivered", segments = p.total)
            }
        }
    }

    fun errorName(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "generic failure"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "radio off / aeroplane mode"
        SmsManager.RESULT_ERROR_NULL_PDU -> "null PDU"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "no service"
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "rate limited by carrier"
        SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE -> "blocked by FDN"
        SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED -> "short code not allowed"
        SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED -> "short code never allowed"
        else -> "error $code"
    }
}
