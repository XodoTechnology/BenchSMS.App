package au.techbench.benchsms.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import au.techbench.benchsms.net.ApiClient

class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val msgId = intent.getIntExtra(SmsSender.EXTRA_MSG_ID, -1)
        if (msgId < 0) return
        val async = goAsync()
        Thread {
            try {
                val api = ApiClient(context)
                when (intent.action) {
                    SmsSender.ACTION_DELIVERED ->
                        SmsSender.onDeliveredResult(context, api, msgId, resultCode)
                    else ->
                        SmsSender.onPartResult(context, api, msgId, resultCode)
                }
            } finally {
                async.finish()
            }
        }.start()
    }
}
