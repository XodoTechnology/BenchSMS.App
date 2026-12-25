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
import au.techbench.benchsms.store.MessageLog
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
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
        val body = msg.body ?: ""
        val ref = msg.id.toLong()
        MessageLog.log(ctx, "out", "sms", msg.to, body, "sending", ref = ref)
        val sms = smsManagerForDevice(ctx)
        if (sms == null) {
            val reason = "no telephony service (sim=${simStateName(ctx)})"
            api.reportResult(msg.id, "failed", reason)
            MessageLog.setStatus(ctx, ref, "failed", reason)
            return
        }
        val parts = sms.divideMessage(body).filter { it.isNotEmpty() }
        if (parts.isEmpty()) {
            api.reportResult(msg.id, "failed", "empty body")
            MessageLog.setStatus(ctx, ref, "failed", "empty body")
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
            val reason = e.message ?: "send failed"
            api.reportResult(msg.id, "failed", reason)
            MessageLog.setStatus(ctx, ref, "failed", reason)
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

    /**
     * Resolve an SmsManager bound to a live subscription. The plain
     * getSystemService() path returns null when the default-SMS-subscription
     * lookup fails -- common on dual-SIM/eSIM and some OEM builds -- so try
     * each candidate subscription explicitly before falling back.
     */
    fun smsManagerForDevice(ctx: Context): SmsManager? {
        return try {
            val sm = ctx.getSystemService(SubscriptionManager::class.java)
            val candidates = LinkedHashSet<Int>()
            val defaultSub = SubscriptionManager.getDefaultSmsSubscriptionId()
            if (defaultSub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                candidates += defaultSub
            }
            sm?.activeSubscriptionInfoList
                ?.map { it.subscriptionId }
                ?.let { candidates += it }
            for (id in candidates) {
                val m = SmsManager.getSmsManagerForSubscriptionId(id)
                if (m != null) return m
            }
            ctx.getSystemService(SmsManager::class.java)
        } catch (e: Exception) { null }
    }

    private fun simStateName(ctx: Context): String {
        return try {
            val state = ctx.getSystemService(TelephonyManager::class.java)?.simState
                ?: return "unknown"
            when (state) {
                TelephonyManager.SIM_STATE_ABSENT -> "absent"
                TelephonyManager.SIM_STATE_PIN_REQUIRED -> "pin_required"
                TelephonyManager.SIM_STATE_PUK_REQUIRED -> "puk_required"
                TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "network_locked"
                TelephonyManager.SIM_STATE_READY -> "ready"
                TelephonyManager.SIM_STATE_NOT_READY -> "not_ready"
                TelephonyManager.SIM_STATE_PERM_DISABLED -> "perm_disabled"
                TelephonyManager.SIM_STATE_CARD_IO_ERROR -> "card_io_error"
                TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "card_restricted"
                else -> "state_$state"
            }
        } catch (e: Exception) { "error" }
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

    /**
     * SMS result broadcasts report SmsManager.RESULT_ERROR_* codes where
     * 0 = success -- NOT Activity.RESULT_OK (-1). Some OEM builds send -1,
     * so accept both.
     */
    private fun isOkResult(resultCode: Int) = resultCode == 0 || resultCode == Activity.RESULT_OK

    /** Called by SmsSentReceiver for every part. */
    fun onPartResult(ctx: Context, api: ApiClient, msgId: Int, resultCode: Int) {
        val p = pending[msgId] ?: return
        synchronized(p) {
            if (p.sentReported) return
            p.done++
            if (!isOkResult(resultCode) && p.failedReason == null) {
                p.failedReason = errorName(resultCode)
            }
            if (p.failedReason != null) {
                val reason = p.failedReason!!
                p.sentReported = true
                pending.remove(msgId)
                api.reportResult(msgId, "failed", reason)
                MessageLog.setStatus(ctx, msgId.toLong(), "failed", reason)
            } else if (p.done >= p.total) {
                p.sentReported = true
                // Keep the entry -- carrier delivery reports arrive later.
                // If 'delivered' somehow beat us here, don't downgrade it.
                if (!p.deliveredReported) {
                    api.reportResult(msgId, "sent", segments = p.total)
                    MessageLog.setStatus(ctx, msgId.toLong(), "sent", "${p.total} part(s)")
                }
            }
        }
    }

    /** Called by SmsSentReceiver for carrier delivery reports. */
    fun onDeliveredResult(ctx: Context, api: ApiClient, msgId: Int, resultCode: Int) {
        val p = pending[msgId] ?: return
        synchronized(p) {
            if (p.deliveredReported || p.deliveryFailed) return
            // Non-zero/-1 result on a delivery intent means carrier said failed
            if (!isOkResult(resultCode)) {
                p.deliveryFailed = true
                return
            }
            p.deliveredDone++
            if (p.deliveredDone >= p.total) {
                p.deliveredReported = true
                api.reportResult(msgId, "delivered", segments = p.total)
                MessageLog.setStatus(ctx, msgId.toLong(), "delivered", "${p.total} part(s)")
            }
        }
    }

    fun errorName(code: Int): String = when (code) {
        // MMS send results (SmsManager.MMS_ERROR_*) -- checked first since
        // they share the small-integer space with RESULT_ERROR_* codes.
        SmsManager.MMS_ERROR_UNSPECIFIED -> "mms unspecified error"
        SmsManager.MMS_ERROR_INVALID_APN -> "mms invalid APN"
        SmsManager.MMS_ERROR_UNABLE_CONNECT_MMS -> "mms cannot reach MMSC"
        SmsManager.MMS_ERROR_HTTP_FAILURE -> "mms MMSC HTTP failure"
        SmsManager.MMS_ERROR_IO_ERROR -> "mms IO error"
        SmsManager.MMS_ERROR_RETRY -> "mms retryable error"
        SmsManager.MMS_ERROR_CONFIGURATION_ERROR -> "mms config error"
        SmsManager.MMS_ERROR_NO_DATA_NETWORK -> "mms no data network"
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
