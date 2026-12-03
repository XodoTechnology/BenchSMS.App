package au.techbench.benchsms.gateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import au.techbench.benchsms.store.Prefs.gatewayEnabled
import au.techbench.benchsms.store.Prefs.paired

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (context.paired() && context.gatewayEnabled) {
            ContextCompat.startForegroundService(context, Intent(context, GatewayService::class.java))
        }
    }
}
