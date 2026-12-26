package au.techbench.benchsms.net

import android.content.Context
import au.techbench.benchsms.store.Prefs.pairedDeviceToken
import au.techbench.benchsms.store.Prefs.serverUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class MediaRef(val id: Int, val mime: String, val filename: String, val url: String)
data class OutboxMessage(
    val id: Int, val sid: String, val type: String,
    val to: String, val from: String?, val body: String?,
    val media: List<MediaRef>
)
data class Attachment(val mime: String, val filename: String, val dataB64: String)

/** Thin synchronous wrapper over the BenchSMS device API. Call off the main thread. */
class ApiClient(private val ctx: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json".toMediaType()

    private fun builder(path: String): Request.Builder = Request.Builder()
        .url(ctx.serverUrl + path)
        .header("Authorization", "Bearer " + ctx.pairedDeviceToken)
        .header("Accept", "application/json")

    private fun rawPost(path: String, body: JSONObject): Pair<Int, String> {
        return try {
            http.newCall(builder(path).post(body.toString().toRequestBody(jsonType)).build())
                .execute().use { res -> res.code to (res.body?.string() ?: "") }
        } catch (e: Exception) {
            0 to (e.message ?: "network error")
        }
    }

    private fun post(path: String, body: JSONObject): JSONObject? {
        val (code, text) = rawPost(path, body)
        if (code !in 200..299) {
            return JSONObject().put("__error",
                if (code == 0) text.ifBlank { "network error" } else "HTTP $code: $text")
        }
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            JSONObject().put("__error", "invalid JSON response")
        }
    }

    enum class PostStatus { OK, UNAUTHORIZED, PERMANENT, TRANSIENT }

    /** Status-only variant for ApiQueue -- distinguishes retryable failures. */
    fun postStatus(path: String, body: JSONObject): PostStatus {
        val (code, _) = rawPost(path, body)
        return when {
            code in 200..299 -> PostStatus.OK
            code == 401 || code == 403 -> PostStatus.UNAUTHORIZED
            code == 408 || code == 429 || code >= 500 || code == 0 -> PostStatus.TRANSIENT
            else -> PostStatus.PERMANENT
        }
    }

    // Unauthenticated -- exchanges a pairing code for a device token
    fun pair(code: String, name: String, number: String): Pair<Int, String>? {
        val req = Request.Builder()
            .url(ctx.serverUrl + "/api/v1/device/pair")
            .post(JSONObject()
                .put("code", code).put("name", name).put("phone_number", number)
                .toString().toRequestBody(jsonType))
            .build()
        return try {
            http.newCall(req).execute().use { res ->
                val obj = JSONObject(res.body?.string() ?: return null)
                if (res.isSuccessful) obj.getInt("device_id") to obj.getString("token") else null
            }
        } catch (e: Exception) { null }
    }

    fun heartbeat(battery: Int?, signal: String?, appVersion: String, phoneNumber: String): Boolean =
        post("/api/v1/device/heartbeat", JSONObject()
            .put("battery", battery ?: JSONObject.NULL)
            .put("signal", signal ?: JSONObject.NULL)
            .put("app_version", appVersion)
            .put("phone_number", phoneNumber))?.has("__error") == false

    fun outbox(limit: Int = 10): Pair<List<OutboxMessage>, String?> {
        return try {
            http.newCall(builder("/api/v1/device/outbox?limit=$limit").get().build())
                .execute().use { res ->
                    if (!res.isSuccessful) return emptyList<OutboxMessage>() to "HTTP ${res.code}"
                    val arr = JSONObject(res.body?.string() ?: return emptyList<OutboxMessage>() to "empty body")
                        .getJSONArray("messages")
                    val list = mutableListOf<OutboxMessage>()
                    for (i in 0 until arr.length()) {
                        val m = arr.getJSONObject(i)
                        val media = mutableListOf<MediaRef>()
                        val ma = m.optJSONArray("media") ?: JSONArray()
                        for (j in 0 until ma.length()) {
                            val a = ma.getJSONObject(j)
                            media.add(MediaRef(a.getInt("id"), a.optString("mime"),
                                a.optString("filename"), a.getString("url")))
                        }
                        list.add(OutboxMessage(
                            m.getInt("id"), m.optString("sid"), m.optString("type", "sms"),
                            m.getString("to"), m.optString("from").ifBlank { null },
                            m.optString("body"), media))
                    }
                    list to null
                }
        } catch (e: Exception) {
            emptyList<OutboxMessage>() to (e.message ?: "network error")
        }
    }

    fun reportResult(id: Int, status: String, error: String? = null, segments: Int? = null): Boolean {
        val path = "/api/v1/device/messages/$id/result"
        val payload = JSONObject()
            .put("status", status)
            .put("error", error ?: JSONObject.NULL)
            .put("segments", segments ?: JSONObject.NULL)
        val ok = post(path, payload)?.has("__error") == false
        if (!ok) ApiQueue.enqueue(ctx, path, payload)
        return ok
    }

    /** Ask the server to re-queue a finished outbound message for resend. */
    fun requeue(id: Int): Boolean =
        post("/api/v1/device/messages/$id/requeue", JSONObject())?.has("__error") == false

    /** Report an SMS the phone sent itself (call auto-reply etc.) so it
     *  lands in the panel as a normal outbound message. */
    fun reportSentSms(to: String, body: String): Boolean =
        post("/api/v1/device/report-sent-sms", JSONObject()
            .put("to", to).put("body", body))?.has("__error") == false

    /** Report an incoming call attempt (answer+hangup already happened on
     *  the device) so it lands in the panel via the 'call' webhook.
     *  Queued like inbound -- a missed call report is gone if the POST dies. */
    fun reportCall(number: String, smsReplied: Boolean): Boolean {
        val path = "/api/v1/device/call"
        val payload = JSONObject()
            .put("number", number)
            .put("sms_replied", if (smsReplied) 1 else 0)
        val ok = post(path, payload)?.has("__error") == false
        if (!ok) ApiQueue.enqueue(ctx, path, payload)
        return ok
    }

    fun postInbound(
        from: String, body: String?, type: String = "sms",
        receivedAt: String? = null, subject: String? = null,
        attachments: List<Attachment> = emptyList()
    ): Boolean {
        val arr = JSONArray()
        attachments.forEach { arr.put(JSONObject()
            .put("mime", it.mime).put("filename", it.filename).put("data", it.dataB64)) }
        val payload = JSONObject()
            .put("from", from).put("body", body ?: "")
            .put("type", type).put("subject", subject ?: JSONObject.NULL)
            .put("received_at", receivedAt ?: JSONObject.NULL)
            .put("attachments", arr)
        val ok = post("/api/v1/device/inbound", payload)?.has("__error") == false
        // An inbound text is gone forever if this POST fails -- queue it.
        if (!ok) ApiQueue.enqueue(ctx, "/api/v1/device/inbound", payload)
        return ok
    }

    fun downloadAttachment(url: String): ByteArray? {
        return try {
            http.newCall(Request.Builder().url(url)
                .header("Authorization", "Bearer " + ctx.pairedDeviceToken).build())
                .execute().use { res -> if (res.isSuccessful) res.body?.bytes() else null }
        } catch (e: Exception) { null }
    }
}
