package au.techbench.benchsms.mms

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.net.Attachment
import java.net.HttpURLConnection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.util.Base64

/**
 * Inbound MMS: the WAP push only carries a notification -- the real content
 * must be fetched from the carrier MMSC over the MMS APN.
 */
object MmsInbound {

    private const val MAX_PARTS = 10
    private const val MAX_BODY_CHARS = 64 * 1024
    private const val MAX_CONF_BYTES = 8 * 1024 * 1024
    private const val MAX_ATTACHMENT_BYTES = 2 * 1024 * 1024

    fun handlePush(ctx: Context, pduBytes: ByteArray) {
        val api = ApiClient(ctx)
        val ind = PduParser.parse(pduBytes) ?: return
        if (ind.messageType != PduParser.TYPE_NOTIFICATION_IND) return

        val location = ind.headers[PduParser.H_CONTENT_LOCATION] as? String ?: return
        val confBytes = fetchOverMmsNetwork(ctx, location) ?: return
        val conf = PduParser.parse(confBytes) ?: return
        if (conf.messageType != PduParser.TYPE_RETRIEVE_CONF) return

        val from = (conf.headers[PduParser.H_FROM] as? String ?: "unknown")
            .removeSuffix("/TYPE=PLMN")
        val subject = conf.headers[PduParser.H_SUBJECT] as? String
        val date = (conf.headers[PduParser.H_DATE] as? Long)?.let {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(it * 1000))
        }

        var body = ""
        val attachments = mutableListOf<Attachment>()
        // Bounded: a malformed/hostile retrieve-conf can't produce a
        // giant payload for the outbound queue.
        conf.parts.take(MAX_PARTS).forEach { p ->
            if (p.contentType.startsWith("text/")) {
                if (body.length < MAX_BODY_CHARS) {
                    body += String(p.data, Charsets.UTF_8).take(MAX_BODY_CHARS - body.length)
                }
            } else if (p.data.size <= MAX_ATTACHMENT_BYTES) {
                // Server rejects decoded payloads over 2MB -- don't ship
                // bloat the queue can't deliver anyway.
                attachments.add(Attachment(
                    mime = p.contentType,
                    filename = p.name ?: "media",
                    dataB64 = Base64.encodeToString(p.data, Base64.NO_WRAP)
                ))
            }
        }
        api.postInbound(from.take(64), body, "mms", date, subject?.take(255), attachments)
    }

    /**
     * Acquire a cellular network with MMS capability and GET the retrieve-conf.
     * On devices/carriers where requestNetwork(MMS) isn't granted to us, falls
     * back to a plain fetch (works when the MMSC is routable over data).
     */
    private fun fetchOverMmsNetwork(ctx: Context, url: String): ByteArray? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val latch = CountDownLatch(1)
        var network: Network? = null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { network = n; latch.countDown() }
            override fun onUnavailable() { latch.countDown() }
        }
        var registered = false
        try {
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_MMS)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .build(), cb
            )
            registered = true
            latch.await(15, TimeUnit.SECONDS)
        } catch (_: Exception) { }

        return try {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return null
            val conn = (network?.openConnection(java.net.URL(url))
                ?: java.net.URL(url).openConnection()) as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.requestMethod = "GET"
            if (conn.responseCode !in 200..299) return null
            // Bounded read -- readBytes() would let a hostile endpoint OOM us.
            val ins = conn.inputStream
            val out = java.io.ByteArrayOutputStream()
            val tmp = ByteArray(8192)
            var total = 0
            while (total < MAX_CONF_BYTES) {
                val n = ins.read(tmp, 0, minOf(tmp.size, MAX_CONF_BYTES - total))
                if (n < 0) break
                out.write(tmp, 0, n)
                total += n
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            if (registered) try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) { }
        }
    }
}
