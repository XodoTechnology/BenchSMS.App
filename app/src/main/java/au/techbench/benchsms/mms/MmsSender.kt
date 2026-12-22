package au.techbench.benchsms.mms

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsManager
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.net.OutboxMessage
import au.techbench.benchsms.sms.SmsSender

/**
 * Outbound MMS: compose an m-send.req PDU, park it in the MMS provider
 * outbox, and hand it to the system -- sendMultimediaMessage does the
 * carrier MMSC plumbing (requires default-SMS-app role).
 */
object MmsSender {

    fun send(ctx: Context, api: ApiClient, msg: OutboxMessage) {
        try {
            // Pull media from BenchSMS (the phone never touches the source URL)
            val parts = mutableListOf<MmsComposer.Part>()
            msg.body?.takeIf { it.isNotBlank() }?.let {
                parts.add(MmsComposer.Part("text/plain", "text.txt", it.toByteArray(Charsets.UTF_8)))
            }
            for (m in msg.media) {
                val data = api.downloadAttachment(m.url)
                if (data == null) {
                    // Don't silently send an MMS with pieces missing.
                    api.reportResult(msg.id, "failed", "media fetch failed: ${m.filename}")
                    return
                }
                parts.add(MmsComposer.Part(m.mime, m.filename.ifBlank { "media" }, data))
            }
            if (parts.isEmpty()) {
                api.reportResult(msg.id, "failed", "no content -- media fetch failed")
                return
            }

            val pdu = MmsComposer.buildSendReq(msg.to, parts, transactionId = "bsms${msg.id}")

            // Stage the PDU into the provider outbox the system sender expects
            val values = ContentValues().apply {
                put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_OUTBOX)
                put(Telephony.Mms.THREAD_ID, 0L)
            }
            val uri = ctx.contentResolver.insert(Telephony.Mms.CONTENT_URI, values)
                ?: throw IllegalStateException("MMS provider insert failed -- is this the default SMS app?")
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(pdu) }
                ?: throw IllegalStateException("MMS provider write failed")

            val intent = Intent(SmsSender.ACTION_SENT)
                .setPackage(ctx.packageName)
                .putExtra(SmsSender.EXTRA_MSG_ID, msg.id)
                .putExtra(SmsSender.EXTRA_PART, 0)
            val sent = PendingIntent.getBroadcast(
                ctx, msg.id * 1000, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            SmsSender.pending[msg.id] = SmsSender.Pending(1)
            SmsSender.armWatchdog(api, msg.id)
            ctx.getSystemService(SmsManager::class.java)
                .sendMultimediaMessage(ctx, uri, null, null, sent)
        } catch (e: Exception) {
            SmsSender.pending.remove(msg.id)
            api.reportResult(msg.id, "failed", e.message ?: "mms send failed")
        }
    }
}
