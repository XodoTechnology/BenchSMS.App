package au.techbench.benchsms.mms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class WapPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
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
