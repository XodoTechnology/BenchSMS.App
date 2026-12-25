package au.techbench.benchsms.mms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Process
import android.util.Log

/**
 * Debug-only entry point: injects a raw notification PDU (hex string extra
 * "pdu_hex") into the real inbound MMS pipeline. Used for adb-driven testing;
 * restricted to shell/root callers so apps cannot spoof inbound messages.
 */
class DebugPduReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val caller = try { Binder.getCallingUid() } catch (_: Exception) { -1 }
        if (caller != Process.SHELL_UID && caller != Process.ROOT_UID && caller != Process.myUid()) {
            Log.w("BenchSmsMms", "debug pdu rejected: caller uid=$caller")
            return
        }
        val hex = intent.getStringExtra("pdu_hex") ?: return
        val data = try {
            hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        } catch (e: Exception) {
            Log.w("BenchSmsMms", "debug pdu_hex decode failed: ${e.message}")
            return
        }
        val async = goAsync()
        Thread {
            try {
                MmsInbound.handlePush(context, data)
            } catch (t: Throwable) {
                Log.w("BenchSmsMms", "debug push failed: $t")
            } finally {
                async.finish()
            }
        }.start()
    }
}
