package au.techbench.benchsms.mms

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.TelephonyManager
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.net.Attachment
import au.techbench.benchsms.store.MessageLog
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.util.Base64
import android.util.Log

/**
 * Inbound MMS: the WAP push only carries a notification -- the real content
 * must be fetched from the carrier MMSC over the MMS APN.
 *
 * Every failure stage posts a "[diag]" inbound message so the admin UI shows
 * exactly where the pipeline broke instead of failing silently.
 */
object MmsInbound {

    private const val DIAG_FROM = "bench-diag"
    private const val TAG = "BenchSmsMms"

    // Bounded: a malformed/hostile retrieve-conf can't produce a giant
    // payload for the outbound queue or exhaust memory on fetch.
    private const val MAX_PARTS = 10
    private const val MAX_BODY_CHARS = 64 * 1024
    private const val MAX_CONF_BYTES = 8 * 1024 * 1024
    private const val MAX_ATTACHMENT_BYTES = 2 * 1024 * 1024

    /** Known carrier MMSC HTTP proxies (host to port), tried when the
     *  network's own link properties don't advertise one. */
    private val KNOWN_MMSC_PROXIES = listOf(
        "10.1.1.180" to 80,   // Telstra (telstra.mms APN mmsproxy)
    )

    private fun log(msg: String) = Log.i(TAG, msg)

    fun handlePush(ctx: Context, pduBytes: ByteArray) {
        val api = ApiClient(ctx)
        fun diag(msg: String) {
            api.postInbound(DIAG_FROM, "[diag] $msg", "sms")
            MessageLog.log(ctx, "in", "diag", DIAG_FROM, msg, "diag")
        }

        val ind = PduParser.parse(pduBytes) ?: run {
            diag("mms: notification PDU parse failed (${pduBytes.size}B) pdu=${hex(pduBytes)}"); return
        }
        if (ind.messageType != PduParser.TYPE_NOTIFICATION_IND) {
            diag("mms: unexpected PDU type 0x${ind.messageType.toString(16)} pdu=${hex(pduBytes, 96)}"); return
        }

        val location = ind.headers[PduParser.H_CONTENT_LOCATION] as? String ?: run {
            val hdrs = ind.headers.entries.joinToString(" ") {
                "0x${it.key.toString(16)}=${it.value.toString().take(48)}"
            }
            diag("mms: no content-location hdrs=[$hdrs] pdu=${hex(pduBytes)}")
            return
        }
        log("notification ok, fetching $location")

        val (confBytes, fetchErr) = fetchFromMmsc(ctx, location)
        if (confBytes == null) { diag("mms: $fetchErr"); return }
        try {
            val f = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "last_retrieve_conf.bin")
            f.writeBytes(confBytes)
            log("retrieve-conf ${confBytes.size}B -> ${f.absolutePath}")
        } catch (_: Exception) {}

        val conf = PduParser.parse(confBytes) ?: run {
            diag("mms: retrieve-conf PDU parse failed (${confBytes.size}B) pdu=${hex(confBytes, 1500)}"); return
        }
        if (conf.messageType != PduParser.TYPE_RETRIEVE_CONF) {
            diag("mms: unexpected retrieve-conf type 0x${conf.messageType.toString(16)} pdu=${hex(confBytes, 96)}"); return
        }

        val from = (conf.headers[PduParser.H_FROM] as? String ?: "unknown")
            .removeSuffix("/TYPE=PLMN")
        val subject = conf.headers[PduParser.H_SUBJECT] as? String
        val date = (conf.headers[PduParser.H_DATE] as? Long)?.let {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(it * 1000))
        }

        var body = ""
        val attachments = mutableListOf<Attachment>()
        conf.parts.take(MAX_PARTS).forEachIndexed { i, p ->
            log("part$i: ${p.contentType} name=${p.name} ${p.data.size}B")
            // Carrier part headers often stuff the filename where the
            // content-type belongs ("image000001.jpg", "text_x.txt").
            // Recover the type from the extension, else sniff magic bytes.
            val guess = p.contentType.substringAfterLast('.', "")
                .lowercase().takeIf { it.length in 2..5 && it.all(Char::isLetter) }
            val mime = when {
                p.contentType.contains('/') -> p.contentType
                guess == "txt" || guess == "xml" || guess == "smil" -> "text/plain"
                guess == "jpg" || guess == "jpeg" -> "image/jpeg"
                guess == "png" -> "image/png"
                guess == "gif" -> "image/gif"
                guess == "3gp" -> "video/3gpp"
                guess == "mp3" -> "audio/mpeg"
                guess == "pdf" -> "application/pdf"
                else -> sniffMime(p.contentType, p.data)
            }
            if (mime.startsWith("text/")) {
                if (body.length < MAX_BODY_CHARS) {
                    body += String(p.data, Charsets.UTF_8)
                        .take(MAX_BODY_CHARS - body.length)
                }
            } else if (p.data.size <= MAX_ATTACHMENT_BYTES) {
                // Server rejects decoded payloads over 2MB -- don't ship
                // bloat the queue can't deliver anyway.
                val fname = p.name
                    ?: p.contentType.takeIf { !it.contains('/') && it.contains('.') }
                    ?: "media"
                attachments.add(Attachment(
                    mime = mime,
                    filename = fname,
                    dataB64 = Base64.encodeToString(p.data, Base64.NO_WRAP)
                ))
            }
        }
        val mediaNote = listOfNotNull(
            subject?.takeIf { it.isNotBlank() }?.let { "\"$it\"" },
            "${attachments.size} attachment(s)"
        ).joinToString(" · ")
        // Log first (received-offline until the server confirms), persist the
        // media so a later "resend to server" can rebuild the full message.
        val entryId = MessageLog.log(ctx, "in", "mms", from, body,
            "received-offline", mediaNote, subject = subject ?: "")
        MessageLog.attachMedia(ctx, entryId, attachments)
        val ok = api.postInbound(from.take(64), body, "mms", date,
            subject?.take(255), attachments)
        MessageLog.setStatusById(ctx, entryId, if (ok) "received" else "received-offline")
        if (!ok) diag("mms: parsed OK but server postInbound failed")
    }

    /** Carrier part headers are unreliable; sniff magic bytes for common media. */
    private fun sniffMime(ct: String, data: ByteArray): String {
        if (ct.contains('/')) return ct
        val h = data.take(12).map { it.toInt() and 0xFF }
        return when {
            h.size >= 3 && h[0] == 0xFF && h[1] == 0xD8 && h[2] == 0xFF -> "image/jpeg"
            h.size >= 8 && h[0] == 0x89 && h[1] == 0x50 && h[2] == 0x4E && h[3] == 0x47 -> "image/png"
            h.take(6) == listOf(0x47, 0x49, 0x46, 0x38, 0x37, 0x61) ||
                h.take(6) == listOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61) -> "image/gif"
            h.take(4) == listOf(0x25, 0x50, 0x44, 0x46) -> "application/pdf"
            h.take(3) == listOf(0x49, 0x44, 0x33) -> "audio/mpeg"
            else -> "application/octet-stream"
        }
    }

    private fun hex(bytes: ByteArray, max: Int = 768): String {
        val n = minOf(bytes.size, max)
        val s = bytes.take(n).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return if (bytes.size > max) "$s..(${bytes.size}B)" else s
    }

    /**
     * Fetch the retrieve-conf from the MMSC. The MMSC hostname is split-horizon
     * (carrier DNS only), so this MUST go over cellular. Tries, in order:
     *   1. already-connected networks: MMS-capable cellular, then any cellular
     *      with INTERNET (covers carriers that don't expose NET_CAPABILITY_MMS)
     *   2. requestNetwork for the same two transports (wakes the radio if the
     *      data connection is idle)
     *   3. manual DNS: raw UDP queries to each network's own resolvers, then
     *      GET by IP + Host header -- bypasses getaddrinfo/Private-DNS failures
     *   4. the default network (only helps if the MMSC is publicly resolvable)
     * Returns (bytes, null) on success or (null, reason) on failure.
     */
    private fun fetchFromMmsc(ctx: Context, url: String): Pair<ByteArray?, String> {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        if (cm == null) return null to "no ConnectivityManager"

        val tel = ctx.getSystemService(TelephonyManager::class.java)
        val diagState = try {
            "dataState=${tel?.dataState} dataEnabled=${tel?.isDataEnabled}"
        } catch (_: Exception) { "telephony-state-unavailable" }

        val errors = mutableListOf<String>()
        val held = mutableListOf<ConnectivityManager.NetworkCallback>()
        val candidates = LinkedHashSet<Network>()

        try {
            // 1) Networks that are already up -- no request/callback needed.
            val existing = cm.allNetworks.mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return@mapNotNull null
                when {
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_MMS) ->
                        Triple(n, "mms-cellular", 0)
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ->
                        Triple(n, "cellular-data", 1)
                    else -> null
                }
            }.sortedBy { it.third }

            // Some carriers (Telstra) lock the MMS APN to a proxy: the MMSC
            // name only resolves INSIDE the carrier network, so the client
            // must send the request through the APN's configured HTTP proxy
            // (LinkProperties.httpProxy) instead of resolving it directly.
            fun tryFetch(n: Network, label: String) {
                val u = URL(url)
                // LinkProperties can lag onAvailable on freshly granted
                // networks -- give the proxy a moment to appear.
                var proxy = proxyFor(cm, n)
                var waited = 0
                while (proxy == null && waited < 2000) {
                    Thread.sleep(250); waited += 250
                    proxy = proxyFor(cm, n)
                }
                // LinkProperties doesn't expose per-APN MMS proxies, so fall
                // back to known carrier MMSC proxies (the proxy resolves the
                // split-horizon MMSC name inside the carrier network).
                val proxies = if (proxy != null) listOf(proxy)
                    else KNOWN_MMSC_PROXIES.map {
                        java.net.Proxy(java.net.Proxy.Type.HTTP,
                            java.net.InetSocketAddress(it.first, it.second))
                    }
                for (p in proxies) {
                    val (d, e) = httpGet(u, n, p)
                    if (d != null) { log("$label proxy fetch OK (${d.size}B)"); throw FetchDone(d) }
                    log("$label proxy fetch fail: $e")
                    errors += "$label-proxy: $e"
                }
                val (d, e) = httpGet(u, n)
                if (d != null) { log("$label fetch OK (${d.size}B)"); throw FetchDone(d) }
                log("$label fetch fail: $e${netInfo(cm, n)}")
                errors += "$label: $e${netInfo(cm, n)}"
            }

            for ((n, label, _) in existing) {
                candidates += n
                try { tryFetch(n, label) } catch (d: FetchDone) { return d.data to "" }
            }
            if (existing.isEmpty()) errors += "no cellular network up ($diagState)"

            // 2) Ask the system for the transports (radio may need waking).
            //    Grants are HELD until the whole fetch finishes -- releasing
            //    early lets ConnectivityManager tear the MMS context down
            //    before we can use it.
            val attempts = listOf(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_MMS)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .build() to "mms-cellular",
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .build() to "cellular-data",
            )
            for ((request, label) in attempts) {
                val (network, why, cb) = awaitNetwork(cm, request)
                if (network == null) { log("$label grant fail: $why"); errors += "$label: $why"; continue }
                log("$label granted ${netInfo(cm, network)}")
                cb?.let(held::add)
                candidates += network
                try { tryFetch(network, label) } catch (d: FetchDone) { return d.data to "" }
            }

            // 3) Manual DNS, two passes. Carrier DNS views are APN-scoped, so
            //    pass A asks each candidate's own resolvers and pass B asks
            //    every known carrier resolver THROUGH every candidate -- the
            //    same DNS IP can answer differently depending on which bearer
            //    the query exits. EVERY cellular context is a candidate (IMS,
            //    sups, etc.) -- each APN has its own resolver view and routes.
            //    Resolved IPs are fetched with a Host header.
            val target = parseHttpTarget(url)
            val dnsNets = (cm.allNetworks + candidates)
                .filter { n ->
                    cm.getNetworkCapabilities(n)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                }
                .distinct().toList()
            if (target != null && dnsNets.isNotEmpty()) {
                val candList = dnsNets
                val labels = candList.mapIndexed { i, _ -> "n$i" }

                fun tryDns(n: Network, dns: String, tag: String) {
                    val r = dnsResolve(dns, target.host, n)
                    if (r.ip == null) {
                        log("dns $tag$dns -> ${r.note}")
                        errors += "dns($tag$dns): ${r.note}"; return
                    }
                    log("dns $tag$dns -> ${r.ip}")
                    for ((i, m) in candList.withIndex()) {
                        val (data, err) = httpGetIp(m, r.ip, target)
                        if (data != null) {
                            log("fetch via $dns->${r.ip} on ${labels[i]} OK (${data.size}B)")
                            throw FetchDone(data)
                        }
                        log("fetch via $dns->${r.ip} on ${labels[i]} fail: $err")
                        errors += "manual-dns($tag$dns->${r.ip}@$labels[i]): $err"
                    }
                }

                // Pass A: each network's own DNS servers.
                for ((i, n) in candList.withIndex()) {
                    for (dns in dnsServers(cm, n).take(2)) {
                        try { tryDns(n, dns, "n$i/") } catch (d: FetchDone) { return d.data to "" }
                    }
                }
                // Pass B: all carrier DNS IPs through every network.
                val knownDns = candList
                    .flatMap { dnsServers(cm, it) }
                    .distinct().take(4)
                for ((i, n) in candList.withIndex()) {
                    val own = dnsServers(cm, n).toSet()
                    for (dns in knownDns) {
                        if (dns in own) continue
                        try { tryDns(n, dns, "n$i*x/") } catch (d: FetchDone) { return d.data to "" }
                    }
                }
            }

            // 4) Default network last resort (usually fails DNS for split-horizon MMSC).
            val (data, err) = httpGet(URL(url), null)
            val summary = errors.take(40).joinToString("; ")
            return if (data != null) data to ""
                else null to "all transports failed ($summary; default: $err; nets: ${networksSummary(cm)})"
        } finally {
            held.forEach { cb ->
                try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {}
            }
        }
    }

    /** Internal control-flow exception carrying a successful fetch. */
    private class FetchDone(val data: ByteArray) : Exception()

    private data class HttpTarget(val host: String, val port: Int, val path: String)

    private fun parseHttpTarget(url: String): HttpTarget? = try {
        val u = URL(url)
        HttpTarget(u.host, if (u.port > 0) u.port else 80, u.file.ifBlank { "/" })
    } catch (_: Exception) { null }

    private fun dnsServers(cm: ConnectivityManager, n: Network): List<String> = try {
        cm.getLinkProperties(n)?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList()
    } catch (_: Exception) { emptyList() }

    private data class DnsResult(val ip: String?, val note: String)

    /** Try A then AAAA against one resolver; report the first usable answer. */
    private fun dnsResolve(dns: String, host: String, n: Network): DnsResult {
        var last = DnsResult(null, "error")
        for (qt in intArrayOf(1, 28)) {
            val r = dnsQuery(dns, host, n, qt)
            if (r.ip != null) return r
            last = r
        }
        return last
    }

    /** Raw DNS query (qtype 1=A, 28=AAAA) over UDP/53 bound to a network. */
    private fun dnsQuery(dns: String, host: String, n: Network, qtype: Int): DnsResult {
        return try {
            val id = (System.nanoTime() and 0xFFFF).toInt()
            val q = ByteArrayOutputStream()
            fun w16(v: Int) { q.write((v shr 8) and 0xFF); q.write(v and 0xFF) }
            w16(id); w16(0x0100); w16(1); w16(0); w16(0); w16(0)
            host.split('.').forEach { label ->
                val b = label.toByteArray(Charsets.US_ASCII)
                q.write(b.size); q.write(b)
            }
            q.write(0); w16(qtype); w16(1)
            val pkt = q.toByteArray()

            // DatagramSocket() is IPv4-only on Android -- an IPv6 resolver
            // needs a socket bound to the v6 wildcard or send() throws
            // SocketException before a packet ever leaves.
            val dnsAddr = InetAddress.getByName(dns)
            val sock = if (dnsAddr is java.net.Inet6Address) {
                DatagramSocket(java.net.InetSocketAddress(
                    java.net.Inet6Address.getByName("::"), 0))
            } else {
                DatagramSocket()
            }
            try {
                n.bindSocket(sock)
                sock.soTimeout = 3000
                sock.send(DatagramPacket(pkt, pkt.size, dnsAddr, 53))
                val buf = ByteArray(4096)
                val rp = DatagramPacket(buf, buf.size)
                sock.receive(rp)
                parseDns(buf, rp.length, id, qtype)
            } finally { sock.close() }
        } catch (e: Exception) {
            DnsResult(null, "err:${e.javaClass.simpleName}:${e.message?.take(40)}")
        }
    }

    /** Walk a DNS response; return the first matching A/AAAA record. */
    private fun parseDns(buf: ByteArray, len: Int, wantId: Int, wantType: Int): DnsResult {
        if (len < 12) return DnsResult(null, "short")
        fun u16(o: Int) = ((buf[o].toInt() and 0xFF) shl 8) or (buf[o + 1].toInt() and 0xFF)
        if (u16(0) != wantId) return DnsResult(null, "baddid")
        val rcode = buf[3].toInt() and 0x0F
        if (rcode != 0) {
            val note = when (rcode) {
                2 -> "servfail"; 3 -> "nxdomain"; 5 -> "refused"
                else -> "rc$rcode"
            }
            return DnsResult(null, note)
        }
        val qd = u16(4); val an = u16(6)
        var pos = 12
        repeat(qd) { pos = skipDnsName(buf, pos) + 4 }
        repeat(an) {
            pos = skipDnsName(buf, pos)
            if (pos + 10 > len) return DnsResult(null, "trunc")
            val type = u16(pos); val rdlen = u16(pos + 8)
            if (type == wantType && type == 1 && rdlen == 4 && pos + 14 <= len) {
                return DnsResult(
                    "${buf[pos + 10].toInt() and 0xFF}.${buf[pos + 11].toInt() and 0xFF}" +
                        ".${buf[pos + 12].toInt() and 0xFF}.${buf[pos + 13].toInt() and 0xFF}", "ok")
            }
            if (type == wantType && type == 28 && rdlen == 16 && pos + 26 <= len) {
                val g = (0 until 8).joinToString(":") { i ->
                    "%x".format(u16(pos + 10 + i * 2))
                }
                return DnsResult(g, "ok")
            }
            pos += 10 + rdlen
        }
        return DnsResult(null, "noanswer")
    }

    private fun skipDnsName(buf: ByteArray, pos0: Int): Int {
        var pos = pos0
        while (pos < buf.size) {
            val l = buf[pos].toInt() and 0xFF
            when {
                l == 0 -> return pos + 1
                l and 0xC0 == 0xC0 -> return pos + 2
                else -> pos += 1 + l
            }
        }
        return pos
    }

    /** GET by resolved IP, preserving the original Host for vhosting. */
    private fun httpGetIp(n: Network, ip: String, t: HttpTarget): Pair<ByteArray?, String> {
        return try {
            val host = if (ip.contains(':')) "[$ip]" else ip
            val conn = n.openConnection(
                URL("http://$host:${t.port}${t.path}")) as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("Host", t.host)
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code in 200..299) readBounded(conn.inputStream) to ""
            else null to "HTTP $code"
        } catch (e: Exception) {
            null to (e.message ?: e.javaClass.simpleName)
        }
    }

    /** Bounded read -- readBytes() would let a hostile endpoint OOM us. */
    private fun readBounded(ins: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val tmp = ByteArray(8192)
        var total = 0
        while (total < MAX_CONF_BYTES) {
            val n = ins.read(tmp, 0, minOf(tmp.size, MAX_CONF_BYTES - total))
            if (n < 0) break
            out.write(tmp, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    /** One-line-per-network summary for the all-failed diagnostic. */
    private fun networksSummary(cm: ConnectivityManager): String {
        return try {
            cm.allNetworks.joinToString(",") { n ->
                val caps = cm.getNetworkCapabilities(n)
                val t = caps?.let { c ->
                    buildList {
                        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cell")
                        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
                        if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("eth")
                        if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) add("ok")
                        if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_MMS)) add("mms")
                    }.joinToString("+")
                } ?: "none"
                "$t${netInfo(cm, n)}"
            }
        } catch (_: Exception) { "?" }
    }

    /** DNS servers + validation state of a network, for failure diagnostics. */
    private fun netInfo(cm: ConnectivityManager, n: Network): String {
        return try {
            val caps = cm.getNetworkCapabilities(n)
            val dns = cm.getLinkProperties(n)?.dnsServers
                ?.joinToString(",") { it.hostAddress } ?: "none"
            val validated = caps?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val proxy = cm.getLinkProperties(n)?.httpProxy?.let {
                "${it.host}:${it.port}"
            } ?: "none"
            " [validated=$validated dns=$dns proxy=$proxy]"
        } catch (_: Exception) { "" }
    }

    /**
     * Returns (network, "", callback) on grant -- the callback stays registered
     * so the caller keeps the network alive -- or (null, reason, null) on
     * failure/timeout.
     */
    private fun awaitNetwork(
        cm: ConnectivityManager,
        req: NetworkRequest,
    ): Triple<Network?, String, ConnectivityManager.NetworkCallback?> {
        val latch = CountDownLatch(1)
        var network: Network? = null
        var why = "timeout"
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { network = n; latch.countDown() }
            override fun onUnavailable() { why = "request-unavailable"; latch.countDown() }
            override fun onLost(n: Network) { if (network == n) network = null }
        }
        return try {
            cm.requestNetwork(req, cb)
            latch.await(20, TimeUnit.SECONDS)
            if (network == null) {
                cm.unregisterNetworkCallback(cb)
                Triple(null, why, null)
            } else {
                Triple(network, "", cb)
            }
        } catch (e: Exception) {
            try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {}
            Triple(null, e.message ?: e.javaClass.simpleName, null)
        }
    }

    /** HTTP proxy configured on a network's link properties, if any. */
    private fun proxyFor(cm: ConnectivityManager, n: Network): java.net.Proxy? = try {
        val pi = cm.getLinkProperties(n)?.httpProxy ?: return null
        java.net.Proxy(java.net.Proxy.Type.HTTP,
            java.net.InetSocketAddress(pi.host, pi.port))
    } catch (_: Exception) { null }

    private fun httpGet(
        url: URL,
        network: Network?,
        proxy: java.net.Proxy? = null,
    ): Pair<ByteArray?, String> {
        return try {
            val conn = when {
                network != null && proxy != null -> network.openConnection(url, proxy)
                network != null -> network.openConnection(url)
                proxy != null -> url.openConnection(proxy)
                else -> url.openConnection()
            } as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code in 200..299) {
                readBounded(conn.inputStream) to ""
            } else {
                null to "HTTP $code"
            }
        } catch (e: Exception) {
            null to (e.message ?: e.javaClass.simpleName)
        }
    }
}
