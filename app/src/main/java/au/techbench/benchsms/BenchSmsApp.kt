package au.techbench.benchsms

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class BenchSmsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "BenchSMS gateway", NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        const val CHANNEL_ID = "benchsms"
    }
}
