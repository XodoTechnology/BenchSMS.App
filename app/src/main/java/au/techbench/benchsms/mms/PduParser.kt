package au.techbench.benchsms.mms

/**
 * Minimal WAP-230 PDU reader -- enough for m-notification-ind (0x82) and
 * m-retrieve-conf (0x84). Extracts the fields the gateway needs plus any
 * MIME body parts on a retrieve-conf.
 */
object PduParser {

    data class Part(val contentType: String, val name: String?, val data: ByteArray)

    data class Pdu(
        val messageType: Int,
        val headers: Map<Int, Any>,
        val parts: List<Part>
    )

    const val TYPE_SEND_REQ = 0x80
    const val TYPE_NOTIFICATION_IND = 0x82
    const val TYPE_RETRIEVE_CONF = 0x84

    const val H_CONTENT_TYPE = 0x84
    const val H_DATE = 0x85
    const val H_EXPIRY = 0x88
    const val H_FROM = 0x89
    const val H_MESSAGE_CLASS = 0x8A
    const val H_MESSAGE_TYPE = 0x8C
    const val H_MMS_VERSION = 0x8D
    const val H_MESSAGE_SIZE = 0x8E
    const val H_SUBJECT = 0x96
    const val H_CONTENT_LOCATION = 0x83
    const val H_TRANSACTION_ID = 0x98

    private class Reader(val data: ByteArray) {
        var pos = 0
        val remaining get() = data.size - pos

        fun u8(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
        fun shortInt(): Int = u8() and 0x7F

        fun uintvar(): Int {
            var v = 0
            while (true) {
                val b = u8(); if (b < 0) break
                v = (v shl 7) or (b and 0x7F)
                if (b and 0x80 == 0) break
            }
            return v
        }

        fun longInt(): Long {
            val len = u8()
            var v = 0L
            repeat(len) { v = (v shl 8) or (u8().toLong() and 0xFF) }
            return v
        }

        fun textString(): String {
            val start = pos
            while (pos < data.size && data[pos] != 0.toByte()) pos++
            val s = String(data, start, pos - start, Charsets.ISO_8859_1)
            if (pos < data.size) pos++
            return s
        }

        /** Encoded-string: optional charset prefix + NUL-terminated text. */
        fun encodedString(): String {
            if (pos >= data.size) return ""
            val peek = data[pos].toInt() and 0xFF
            if (peek == 0x1F || peek in 1..0x1F) {
                val len = if (peek == 0x1F) { pos++; uintvar() } else { pos++; peek }
                // first byte of value is the charset short-int
                val start = pos
                var charset = Charsets.ISO_8859_1
                var text = ByteArray(0)
                if (pos < data.size && (data[pos].toInt() and 0xFF) in 0x80..0xFF) {
                    charset = charsetFor(u8() and 0x7F)
                }
                val tEnd = minOf(start + len - 1, data.size)
                text = data.copyOfRange(pos, tEnd)
                pos = minOf(start + len, data.size)
                return String(text, charset)
            }
            return textString()
        }

        /**
         * Carrier PDUs encode many string fields as Value-length + bytes
         * (short length, or 0x1F + uintvar for long values) rather than
         * NUL-terminated text. Handle both so we never desync the header walk.
         */
        fun valueString(): String {
            if (pos >= data.size) return ""
            val peek = data[pos].toInt() and 0xFF
            return when {
                peek == 0x1F -> { pos++; String(bytes(uintvar()), Charsets.ISO_8859_1).trimEnd('\u0000') }
                peek in 1..0x1E -> { pos++; String(bytes(peek), Charsets.ISO_8859_1).trimEnd('\u0000') }
                else -> textString()
            }
        }

        /**
         * X-Mms-MMS-Version is a short-int pair per spec, but carriers also
         * send a single byte. Consume 2 only when a plausible field byte
         * follows them, otherwise consume 1.
         */
        fun versionValue(): String {
            if (pos >= data.size) return ""
            if (remaining >= 3 && (data[pos + 2].toInt() and 0xFF) >= 0x80) {
                return String(bytes(2), Charsets.ISO_8859_1)
            }
            return String(bytes(minOf(1, remaining)), Charsets.ISO_8859_1)
        }

        /** Message-Class is a single token byte (sometimes length-prefixed). */
        fun classValue(): String {
            if (pos >= data.size) return ""
            val peek = data[pos].toInt() and 0xFF
            return when {
                peek == 0x1F -> { pos++; String(bytes(uintvar()), Charsets.ISO_8859_1) }
                peek in 1..0x1E -> { pos++; String(bytes(peek), Charsets.ISO_8859_1) }
                else -> String(bytes(1), Charsets.ISO_8859_1)
            }
        }

        fun bytes(n: Int): ByteArray =
            data.copyOfRange(pos, minOf(pos + n, data.size)).also { pos += it.size }
    }

    private fun charsetFor(code: Int) = if (code == 106) Charsets.UTF_8 else Charsets.ISO_8859_1

    fun parse(data: ByteArray): Pdu? {
        val r = Reader(data)
        val headers = mutableMapOf<Int, Any>()
        var messageType = -1

        while (r.remaining > 0) {
            val field = r.data[r.pos].toInt() and 0xFF
            // Header tokens live at 0x80+; anything lower means we hit the body.
            if (field < 0x80) break
            r.pos++
            when (field) {
                H_MESSAGE_TYPE -> {
                    // Single-byte value; some carriers length-prefix it.
                    if (r.remaining > 1 && (r.data[r.pos].toInt() and 0xFF) in 1..0x1E) r.pos++
                    messageType = r.u8(); headers[field] = messageType
                }
                H_MMS_VERSION -> headers[field] = r.versionValue()
                H_TRANSACTION_ID, H_CONTENT_LOCATION ->
                    headers[field] = r.valueString()
                H_MESSAGE_CLASS -> headers[field] = r.classValue()
                H_FROM -> headers[field] = fromValue(r)
                H_SUBJECT -> headers[field] = r.encodedString()
                H_DATE, H_EXPIRY, H_MESSAGE_SIZE -> headers[field] = r.longInt()
                H_CONTENT_TYPE -> {
                    headers[field] = contentTypeValue(r)
                    // retrieve-conf: content-type is the last header, body follows
                    if (messageType == TYPE_RETRIEVE_CONF) return Pdu(
                        messageType, headers, parseParts(r))
                }
                else -> skipValue(r)
            }
        }
        return if (messageType < 0) null else Pdu(messageType, headers, emptyList())
    }

    /**
     * From = Value-length (Address-present-token Encoded-string |
     * Insert-address-token). The declared length is authoritative -- carriers
     * pad the value, so after extracting the address we jump to valueEnd
     * rather than trusting the structural parse position.
     */
    private fun fromValue(r: Reader): String {
        if (r.remaining <= 0) return ""
        var valueEnd = -1
        when (val peek = r.data[r.pos].toInt() and 0xFF) {
            0x1F -> { r.pos++; valueEnd = r.pos + r.uintvar() }
            in 1..0x1E -> { r.pos++; valueEnd = r.pos + peek }
        }
        if (r.remaining <= 0) return ""
        val addr = when (val tok = r.u8()) {
            0x81 -> ""                 // insert-address -- anonymous sender
            0x80 -> r.encodedString()  // address-present
            else -> { r.pos--; r.encodedString() }
        }
        if (valueEnd > 0) r.pos = minOf(valueEnd, r.data.size)
        return addr
    }

    private fun contentTypeValue(r: Reader): String {
        if (r.remaining <= 0) return ""
        val peek = r.data[r.pos].toInt() and 0xFF
        return when {
            peek in 0x80..0xFF -> { r.pos++; "ct:" + (peek and 0x7F) }
            peek == 0x1F || peek in 1..0x1F -> {
                val len = if (peek == 0x1F) { r.pos++; r.uintvar() } else { r.pos++; peek }
                String(r.bytes(len), Charsets.ISO_8859_1).trim('\u0000')
            }
            else -> r.textString()
        }
    }

    private fun skipValue(r: Reader) {
        if (r.remaining <= 0) return
        when (val peek = r.data[r.pos].toInt() and 0xFF) {
            in 0x80..0xFF -> r.pos++
            0x1F -> { r.pos++; r.bytes(r.uintvar()) }
            in 1..0x1F -> { r.pos++; r.bytes(peek) }
            else -> r.textString()
        }
    }

    /** multipart body: uintvar count, then per-part headersLen/dataLen/headers/data. */
    private fun parseParts(r: Reader): List<Part> {
        if (r.remaining <= 0) return emptyList()
        val count = r.uintvar()
        val parts = mutableListOf<Part>()
        repeat(count) {
            if (r.remaining <= 0) return@repeat
            val headersLen = r.uintvar()
            val dataLen = r.uintvar()
            val hEnd = minOf(r.pos + headersLen, r.data.size)
            var ct = "application/octet-stream"
            var name: String? = null
            while (r.pos < hEnd) {
                val b = r.data[r.pos].toInt() and 0xFF
                when {
                    b in 0x80..0xFF -> {
                        r.pos++
                        when (b) {
                            0x8E, 0x8B, 0x97 -> name = r.textString() // location / id / name
                            else -> skipValue(r)
                        }
                    }
                    b in 0x01..0x1F -> {          // len-prefixed content-type (may carry params)
                        r.pos++
                        val ctBytes = r.bytes(b)
                        ct = String(ctBytes, Charsets.ISO_8859_1)
                            .split(';')[0].trim('\u0000', ' ')
                    }
                    else -> ct = r.textString()
                }
            }
            r.pos = hEnd
            parts.add(Part(ct, name, r.bytes(dataLen)))
        }
        return parts
    }
}
