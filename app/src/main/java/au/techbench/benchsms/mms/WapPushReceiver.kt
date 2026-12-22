package au.techbench.benchsms.mms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class WapPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Protected broadcast, but verify anyway -- cheap insurance.
        if (intent.action != "android.provider.Telephony.WAP_PUSH_DELIVER") return
        val data = intent.getByteArrayExtra("data") ?: return
        val async = goAsync()
        Thread {
            try {
                MmsInbound.handlePush(context, data)
            } catch (_: Throwable) {
            } finally {
                async.finish()
            }
        }.start()
    }
}
