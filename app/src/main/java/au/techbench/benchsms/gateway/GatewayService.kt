package au.techbench.benchsms.gateway

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import au.techbench.benchsms.BenchSmsApp
import au.techbench.benchsms.MainActivity
import au.techbench.benchsms.R
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.net.ApiQueue
import au.techbench.benchsms.sms.SmsSender
import au.techbench.benchsms.store.Prefs.batchSize
import au.techbench.benchsms.store.Prefs.lastStatus
import au.techbench.benchsms.store.Prefs.paired
import au.techbench.benchsms.store.Prefs.phoneNumber
import au.techbench.benchsms.store.Prefs.pollIntervalSec

/**
 * Foreground loop: heartbeat + outbox poll at the configured interval,
 * claiming up to `batchSize` messages per scrape.
 * A dedicated gateway phone is kept on charge, so a partial wake lock keeps
 * the loop alive through doze -- that's the point of the device.
 */
class GatewayService : Service() {

    companion object {
        private const val HEARTBEAT_MS = 60_000L  // server marks offline after 120s
        private const val NOTIF_ID = 1
        var running = false
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var api: ApiClient
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastHeartbeatAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        api = ApiClient(this)
        thread = HandlerThread("benchsms-gateway")
        thread.start()
        handler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification("Starting…"))
        running = true
        acquireWakeLock()
        handler.removeCallbacksAndMessages(null)
        handler.post(pollLoop)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private val pollLoop = object : Runnable {
        override fun run() {
            try {
                tick()
            } catch (t: Throwable) {
                lastStatus = "error: ${t.message}"
            }
            if (running) handler.postDelayed(this, pollIntervalSec * 1000L)
        }
    }

    private fun tick() {
        if (!paired()) { lastStatus = "not paired"; updateNotif("Not paired"); return }

        // Flush anything the network dropped earlier (inbound texts, results).
        ApiQueue.drain(this, api)

        // Wall-clock heartbeat -- poll-count heartbeats drift with the
        // configured interval and can miss the server's 120s online window.
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatAt >= HEARTBEAT_MS) {
            lastHeartbeatAt = now
            api.heartbeat(batteryLevel(), signalLabel(), appVersion(), phoneNumber)
        }

        val (messages, err) = api.outbox(batchSize)
        if (err != null) {
            lastStatus = "poll failed: $err"
            updateNotif("Poll failed: $err")
            return
        }
        lastStatus = if (messages.isEmpty()) "idle (last poll ok)" else "sending ${messages.size} message(s)"
        updateNotif(if (messages.isEmpty()) "Watching for messages" else "Sending ${messages.size}…")

        for (msg in messages) {
            if (msg.type == "mms" || msg.media.isNotEmpty()) {
                au.techbench.benchsms.mms.MmsSender.send(this, api, msg)
            } else {
                SmsSender.send(this, api, msg)
            }
        }
    }

    private fun batteryLevel(): Int? {
        val bm = getSystemService(BATTERY_SERVICE) as android.os.BatteryManager
        val v = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (v in 0..100) v else null
    }

    private fun signalLabel(): String? = try {
        val tm = getSystemService(TELEPHONY_SERVICE) as android.telephony.TelephonyManager
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            tm.signalStrength?.let { "level ${it.level}" }
        } else {
            null
        }
    } catch (e: Exception) { null }

    private fun appVersion(): String =
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "benchsms:gateway").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, BenchSmsApp.CHANNEL_ID)
            .setContentTitle("BenchSMS")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_sms)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotif(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(NOTIF_ID, notification(text))
    }
}
