package au.techbench.benchsms.mms

import java.io.ByteArrayOutputStream

/**
 * Builds an m-send.req PDU (WAP-230) carrying text + media parts as
 * multipart/mixed. SMIL is optional on modern carriers -- skipped.
 */
object MmsComposer {

    data class Part(val contentType: String, val name: String, val data: ByteArray)

    private fun w(o: ByteArrayOutputStream, vararg bytes: Int) =
        bytes.forEach { o.write(it and 0xFF) }

    private fun text(o: ByteArrayOutputStream, s: String) {
        o.write(s.toByteArray(Charsets.ISO_8859_1)); o.write(0)
    }

    private fun uintvar(o: ByteArrayOutputStream, v: Int) {
        if (v < 0x80) { o.write(v); return }
        val buf = ArrayDeque<Byte>()
        var x = v
        while (x > 0) { buf.addFirst((x and 0x7F).toByte()); x = x shr 7 }
        for (i in 0 until buf.size - 1) buf[i] = (buf[i].toInt() or 0x80).toByte()
        buf.forEach { o.write(it.toInt()) }
    }

    private fun longInt(o: ByteArrayOutputStream, v: Long) {
        var x = v; var len = 0
        do { len++; x = x shr 8 } while (x != 0L)
        o.write(len)
        for (i in len - 1 downTo 0) o.write(((v shr (8 * i)) and 0xFF).toInt())
    }

    /**
     * m-send.req headers:
     *   8C 80            message-type
     *   98 "tid"         transaction-id
     *   8D 90            mms-version 1.0
     *   97 "to/TYPE=PLMN" To
     *   89 01 81         From = insert-address (sender = the SIM itself)
     *   85 <date>        Date
     *   84 A3            content-type multipart/mixed (short-int)
     */
    fun buildSendReq(to: String, parts: List<Part>, transactionId: String = "1"): ByteArray {
        val o = ByteArrayOutputStream()
        w(o, 0x8C, PduParser.TYPE_SEND_REQ)
        w(o, 0x98); text(o, transactionId)
        w(o, 0x8D, 0x90)
        w(o, 0x97); text(o, "$to/TYPE=PLMN")
        w(o, 0x89, 0x01, 0x81)
        w(o, 0x85); longInt(o, System.currentTimeMillis() / 1000)
        w(o, 0x84, 0xA3)                       // multipart/mixed
        uintvar(o, parts.size)
        for (p in parts) {
            val h = ByteArrayOutputStream()
            // Content-Type as text or len-prefixed; name via Content-Location
            if (p.contentType == "text/plain") w(h, 0x83)
            else text(h, p.contentType)
            w(h, 0x8E); text(h, p.name)
            uintvar(o, h.size()); uintvar(o, p.data.size)
            o.write(h.toByteArray()); o.write(p.data)
        }
        return o.toByteArray()
    }
}
