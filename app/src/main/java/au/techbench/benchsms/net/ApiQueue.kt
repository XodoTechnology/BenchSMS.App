package au.techbench.benchsms.net

import android.content.Context
import au.techbench.benchsms.store.Prefs.paired
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Persistent retry queue for device-API POSTs. Anything that must not be
 * lost -- inbound texts, send/delivery results -- is enqueued here when the
 * network call fails and drained by GatewayService on every poll tick.
 *
 * Stored as a JSON file in filesDir: no DB dependency, survives process
 * death, and a corrupt file degrades to an empty queue rather than a crash.
 * Network I/O happens outside the lock so enqueue() on receiver threads
 * never stalls behind a slow drain.
 */
object ApiQueue {

    private const val FILE = "api_queue.json"
    private const val MAX_ITEMS = 50
    private const val MAX_ATTEMPTS = 10
    // One MMS can carry ~10 x 2MB attachments as base64 -- cap both the
    // single item and the whole queue so filesDir can't fill the disk.
    private const val MAX_ITEM_CHARS = 32 * 1024 * 1024
    private const val MAX_QUEUE_CHARS = 96 * 1024 * 1024

    private val lock = Any()

    private class Item(
        val id: String,
        val path: String,
        val body: String,
        var attempts: Int = 0
    )

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /**
     * @return the items, plus whether any id had to be synthesised --
     * callers must write() back in that case so ids stay stable across reads.
     */
    private fun read(ctx: Context): Pair<MutableList<Item>, Boolean> {
        val f = file(ctx)
        if (!f.exists()) return mutableListOf<Item>() to false
        return try {
            val arr = JSONArray(f.readText())
            var dirty = false
            val items = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val id = o.optString("id", "")
                if (id.isBlank()) dirty = true
                Item(
                    id.ifBlank { UUID.randomUUID().toString() },
                    o.getString("path"), o.getString("body"), o.optInt("attempts", 0)
                )
            }.toMutableList()
            items to dirty
        } catch (e: Exception) {
            mutableListOf<Item>() to false
        }
    }

    private fun write(ctx: Context, items: List<Item>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(JSONObject()
                .put("id", it.id).put("path", it.path)
                .put("body", it.body).put("attempts", it.attempts))
        }
        val f = file(ctx)
        val tmp = File(f.parentFile, "$FILE.tmp")
        try {
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(f)) f.writeText(arr.toString())
        } catch (e: Exception) {
            // Queue is best-effort -- never let bookkeeping break the gateway.
        }
    }

    /** Queue a POST for later delivery. Returns false when the queue is full. */
    fun enqueue(ctx: Context, path: String, body: JSONObject): Boolean = synchronized(lock) {
        val payload = body.toString()
        if (payload.length > MAX_ITEM_CHARS) return false
        val (items, _) = read(ctx)
        val totalChars = items.sumOf { it.body.length } + payload.length
        if (items.size >= MAX_ITEMS || totalChars > MAX_QUEUE_CHARS) return false
        items.add(Item(UUID.randomUUID().toString(), path, payload))
        write(ctx, items)
        true
    }

    /**
     * Try queued calls in FIFO order. Stops at the first retryable failure
     * so a dead server doesn't burn a connect-timeout per item; permanently
     * rejected items (4xx) are dropped so one bad payload can't wedge the
     * queue, and items that keep failing are dropped after MAX_ATTEMPTS.
     * Items enqueued while the drain is in flight are preserved.
     */
    fun drain(ctx: Context, api: ApiClient) {
        val batch: List<Item>
        synchronized(lock) {
            if (!ctx.paired()) return
            val (items, dirty) = read(ctx)
            if (items.isEmpty()) return
            if (dirty) write(ctx, items) // persist synthesised ids before I/O
            batch = items
        }

        // id -> attempts to keep (-1 = drop). Only processed items get an
        // entry; anything else in the file is preserved untouched.
        val verdicts = HashMap<String, Int>()
        var stop = false
        for (item in batch) {
            if (stop) break
            val body = try { JSONObject(item.body) } catch (e: Exception) { null }
            if (body == null) {
                verdicts[item.id] = -1 // corrupt entry -- drop it
                continue
            }
            when (api.postStatus(item.path, body)) {
                ApiClient.PostStatus.OK,
                ApiClient.PostStatus.PERMANENT -> verdicts[item.id] = -1
                ApiClient.PostStatus.UNAUTHORIZED -> {
                    verdicts[item.id] = item.attempts
                    stop = true
                }
                ApiClient.PostStatus.TRANSIENT -> {
                    item.attempts++
                    verdicts[item.id] =
                        if (item.attempts < MAX_ATTEMPTS) item.attempts else -1
                    stop = true
                }
            }
        }

        synchronized(lock) {
            val (current, _) = read(ctx)
            val merged = current.filter { c ->
                when (val v = verdicts[c.id]) {
                    null -> true
                    -1 -> false
                    else -> {
                        c.attempts = v
                        true
                    }
                }
            }
            write(ctx, merged)
        }
    }
}
