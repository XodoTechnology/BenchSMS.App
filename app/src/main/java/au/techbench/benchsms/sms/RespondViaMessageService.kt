package au.techbench.benchsms.sms

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.telephony.SmsManager

/**
 * Required by the default-SMS-app role contract: handles "quick response"
 * texts from other apps (e.g. decline-a-call). Sends straight via the SIM;
 * these are device-local actions, not BenchSMS queue items.
 */
class RespondViaMessageService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent ?: return START_NOT_STICKY
        val to = intent.data?.schemeSpecificPart?.takeIf { it.isNotBlank() }
        val body = intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.getStringExtra("message")
        if (to != null && !body.isNullOrEmpty()) {
            try {
                getSystemService(SmsManager::class.java)
                    .sendTextMessage(to, null, body, null, null)
            } catch (_: Exception) { }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
