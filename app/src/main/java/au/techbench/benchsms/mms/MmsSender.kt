package au.techbench.benchsms.mms

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import androidx.core.content.FileProvider
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.net.OutboxMessage
import au.techbench.benchsms.sms.SmsSender
import au.techbench.benchsms.store.MessageLog
import java.io.File

/**
 * Outbound MMS: compose an m-send.req PDU, stage it behind a FileProvider
 * URI, and hand it to the system -- sendMultimediaMessage does the carrier
 * MMSC plumbing (requires default-SMS-app role).
 */
object MmsSender {

    fun send(ctx: Context, api: ApiClient, msg: OutboxMessage) {
        val ref = msg.id.toLong()
        MessageLog.log(ctx, "out", "mms", msg.to, msg.body ?: "",
            "sending · ${msg.media.size} media", ref = ref)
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
                MessageLog.setStatus(ctx, ref, "failed", "media fetch failed")
                return
            }

            // Carrier PDUs are capped (~2MB); try to shrink oversized media
            // before giving up on the send.
            val shrunk = MmsMediaShrink.shrink(ctx, parts)
            if (shrunk == null) {
                failTooLarge(ctx, api, msg, ref,
                    "media exceeds carrier MMS limit even after compression")
                return
            }

            val pdu = MmsComposer.buildSendReq(msg.to, shrunk, transactionId = "bsms${msg.id}")
            if (pdu.size > MmsMediaShrink.PART_BUDGET + 65_536) {
                failTooLarge(ctx, api, msg, ref,
                    "encoded message ${pdu.size / 1024}KB exceeds carrier limit")
                return
            }

            if (shrunk !== parts) {
                MessageLog.log(ctx, "out", "mms", msg.to, msg.body ?: "",
                    "media compressed to fit carrier limit", ref = ref)
            }

            // Stage the raw PDU in app-private storage and hand the system a
            // FileProvider URI -- the same mechanism the stock messaging app
            // uses. MmsServiceBroker grants com.android.phone read access to
            // the URI automatically, and MmsService reads the PDU bytes via
            // openFileDescriptor. (The Telephony.Mms provider cannot serve a
            // whole-PDU file: openFile only handles mms/part/# URIs.)
            val dir = File(ctx.cacheDir, "mms").apply { mkdirs() }
            dir.listFiles()?.forEach {
                if (it.lastModified() < System.currentTimeMillis() - 3600_000) it.delete()
            }
            val pduFile = File(dir, "send_${msg.id}_${System.currentTimeMillis()}.dat")
            pduFile.writeBytes(pdu)
            val uri = FileProvider.getUriForFile(
                ctx, ctx.packageName + ".fileprovider", pduFile
            )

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
            val sms = SmsSender.smsManagerForDevice(ctx)
                ?: throw IllegalStateException("no SmsManager -- SIM not ready?")
            sms.sendMultimediaMessage(ctx, uri, null, null, sent)
        } catch (e: Exception) {
            SmsSender.pending.remove(msg.id)
            val reason = e.message ?: "mms send failed"
            api.reportResult(msg.id, "failed", reason)
            MessageLog.setStatus(ctx, ref, "failed", reason)
        }
    }

    /** The MMS cannot go out -- fail it so the error shows in the panel. */
    private fun failTooLarge(ctx: Context, api: ApiClient, msg: OutboxMessage, ref: Long, detail: String) {
        val reason = "media too large for MMS ($detail) -- resend with smaller media"
        api.reportResult(msg.id, "failed", reason)
        MessageLog.setStatus(ctx, ref, "failed", reason)
    }
}
