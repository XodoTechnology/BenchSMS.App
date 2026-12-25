package au.techbench.benchsms.net

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import au.techbench.benchsms.store.Prefs.serverUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class Release(val versionCode: Long, val versionName: String, val url: String, val notes: String)

/** Self-update: polls {server}/downloads/latest.json, downloads the APK, fires the installer. */
class Updater(private val ctx: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS) // APKs are a few MB on slow links
        .build()

    private fun packageInfo(): PackageInfo? = try {
        val pm = ctx.packageManager
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(ctx.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION") pm.getPackageInfo(ctx.packageName, 0)
        }
    } catch (e: Exception) { null }

    fun currentVersionCode(): Long {
        val pi = packageInfo() ?: return 0L
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    }

    fun currentVersionName(): String = packageInfo()?.versionName ?: "?"

    /** Newer release on the server, or null. Call off the main thread. */
    fun check(): Release? {
        return try {
            val url = ctx.serverUrl.trimEnd('/') + "/downloads/latest.json"
            http.newCall(Request.Builder().url(url).build()).execute().use { res ->
                if (!res.isSuccessful) return null
                val j = JSONObject(res.body?.string() ?: return null)
                val code = j.getLong("versionCode")
                if (code <= currentVersionCode()) return null
                val apk = j.optString("url", "")
                    .let { if (it.startsWith("http")) it else ctx.serverUrl.trimEnd('/') + it }
                Release(code, j.optString("versionName", ""), apk, j.optString("notes", ""))
            }
        } catch (e: Exception) { null }
    }

    /** Streams the APK into cache; returns the file or null on failure. */
    fun download(rel: Release, onProgress: (Int) -> Unit = {}): File? {
        return try {
            val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
            val out = File(dir, "benchsms-update.apk")
            http.newCall(Request.Builder().url(rel.url).build()).execute().use { res ->
                if (!res.isSuccessful) return null
                val body = res.body ?: return null
                val total = body.contentLength()
                var done = 0L
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            output.write(buf, 0, n)
                            done += n
                            if (total > 0) onProgress((done * 100 / total).toInt().coerceAtMost(99))
                        }
                    }
                }
            }
            out
        } catch (e: Exception) { null }
    }

    fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    /** Sends the user to the "install unknown apps" screen for this app. */
    fun openInstallPermissionSettings() {
        val i = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + ctx.packageName)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }

    /** Hands the downloaded APK to the system package installer. */
    fun install(apk: File) {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", apk)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }
}
