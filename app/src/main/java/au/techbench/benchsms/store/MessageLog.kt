package au.techbench.benchsms.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import au.techbench.benchsms.net.Attachment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local on-device log of gateway message activity. Survives server outages
 * and gives the phone its own message history independent of the admin UI.
 * Inbound MMS attachments are stored as files under filesDir/msgmedia/ so a
 * message can be re-posted to the server later ("resend to webui").
 * Capped at MAX_ROWS, oldest trimmed first.
 */
object MessageLog {

    data class Entry(
        val id: Long, val ts: Long, val dir: String, val type: String,
        val peer: String, val body: String, val status: String,
        val detail: String, val ref: Long, val subject: String, val media: String
    ) {
        val resendableInbound get() = dir == "in" && type in listOf("sms", "mms") &&
            status in listOf("received", "received-offline")
        val resendableOutbound get() = dir == "out" && ref > 0 &&
            status in listOf("failed", "sent", "delivered")
    }

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, "benchsms_log.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) { create(db) }
        override fun onUpgrade(db: SQLiteDatabase, old: Int, nw: Int) {
            db.execSQL("DROP TABLE IF EXISTS msglog")
            create(db)
        }
        private fun create(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE msglog(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL,
                dir TEXT NOT NULL,
                type TEXT NOT NULL,
                peer TEXT NOT NULL,
                body TEXT NOT NULL,
                status TEXT NOT NULL,
                detail TEXT NOT NULL DEFAULT '',
                ref INTEGER NOT NULL DEFAULT -1,
                subject TEXT NOT NULL DEFAULT '',
                media TEXT NOT NULL DEFAULT '')""")
        }
    }

    @Volatile private var helper: Helper? = null

    private fun db(ctx: Context): SQLiteDatabase {
        val h = helper ?: synchronized(this) {
            helper ?: Helper(ctx.applicationContext).also { helper = it }
        }
        return h.writableDatabase
    }

    private const val MAX_ROWS = 500

    /** Returns the new row id (used to attach media files). */
    fun log(ctx: Context, dir: String, type: String, peer: String,
            body: String, status: String, detail: String = "",
            ref: Long = -1, subject: String = ""): Long {
        return try {
            val id = db(ctx).insert("msglog", null, ContentValues().apply {
                put("ts", System.currentTimeMillis())
                put("dir", dir); put("type", type); put("peer", peer)
                put("body", body.take(4000)); put("status", status)
                put("detail", detail.take(500)); put("ref", ref)
                put("subject", subject.take(200))
            })
            db(ctx).execSQL(
                "DELETE FROM msglog WHERE id NOT IN (SELECT id FROM msglog ORDER BY id DESC LIMIT $MAX_ROWS)")
            id
        } catch (_: Exception) { -1L }
    }

    /**
     * Persist inbound attachment bytes under filesDir/msgmedia/<entryId>/ and
     * record the manifest in the row's media column.
     */
    fun attachMedia(ctx: Context, entryId: Long, attachments: List<Attachment>) {
        if (entryId <= 0 || attachments.isEmpty()) return
        try {
            val dir = File(ctx.filesDir, "msgmedia/$entryId").apply { mkdirs() }
            val arr = JSONArray()
            attachments.forEachIndexed { i, a ->
                val f = File(dir, "$i")
                f.writeBytes(Base64.decode(a.dataB64, Base64.NO_WRAP))
                arr.put(JSONObject()
                    .put("mime", a.mime)
                    .put("filename", a.filename)
                    .put("path", "msgmedia/$entryId/$i"))
            }
            db(ctx).execSQL("UPDATE msglog SET media=? WHERE id=?",
                arrayOf(arr.toString(), entryId.toString()))
        } catch (_: Exception) { }
    }

    /** Rebuild attachments for an inbound resend, or empty list. */
    fun mediaFor(ctx: Context, entry: Entry): List<Attachment> {
        val out = mutableListOf<Attachment>()
        try {
            val arr = JSONArray(entry.media)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val f = File(ctx.filesDir, o.getString("path"))
                if (f.isFile) out.add(Attachment(
                    mime = o.optString("mime", "application/octet-stream"),
                    filename = o.optString("filename", "media"),
                    dataB64 = Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)))
            }
        } catch (_: Exception) { }
        return out
    }

    /** Update a specific entry's status/detail (inbound resend flow). */
    fun setStatusById(ctx: Context, id: Long, status: String, detail: String = "") {
        try {
            db(ctx).execSQL("UPDATE msglog SET status=?, detail=? WHERE id=?",
                arrayOf(status, detail, id.toString()))
        } catch (_: Exception) { }
    }

    /** Update the newest outbound entry tied to a server message id. */
    fun setStatus(ctx: Context, ref: Long, status: String, detail: String = "") {
        try {
            db(ctx).execSQL(
                "UPDATE msglog SET status=?, detail=? WHERE id = " +
                "(SELECT id FROM msglog WHERE ref=? ORDER BY id DESC LIMIT 1)",
                arrayOf(status, detail, ref))
        } catch (_: Exception) { }
    }

    fun recent(ctx: Context, limit: Int = 200): List<Entry> {
        val out = mutableListOf<Entry>()
        try {
            db(ctx).rawQuery(
                "SELECT id,ts,dir,type,peer,body,status,detail,ref,subject,media " +
                "FROM msglog ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) out.add(Entry(
                    c.getLong(0), c.getLong(1), c.getString(2), c.getString(3),
                    c.getString(4), c.getString(5), c.getString(6), c.getString(7),
                    c.getLong(8), c.getString(9), c.getString(10)))
            }
        } catch (_: Exception) { }
        return out
    }

    fun count(ctx: Context): Int = try {
        db(ctx).rawQuery("SELECT COUNT(*) FROM msglog", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    } catch (_: Exception) { 0 }

    fun clear(ctx: Context) {
        try {
            File(ctx.filesDir, "msgmedia").deleteRecursively()
            db(ctx).delete("msglog", null, null)
        } catch (_: Exception) { }
    }

    /** Compact one-line rendering for lists. */
    fun line(e: Entry, now: Long = System.currentTimeMillis()): String {
        val arrow = if (e.dir == "in") "<-" else "->"
        val time = SimpleDateFormat(
            if (now - e.ts < 86_400_000L) "HH:mm" else "dd MMM HH:mm", Locale.US
        ).format(Date(e.ts))
        val tag = when (e.type) {
            "mms" -> "[mms] "
            "diag" -> "[diag] "
            else -> ""
        }
        val state = if (e.status == "received" || e.status == "sending") "" else " ·${e.status}"
        val body = e.body.replace('\n', ' ').take(60)
        val detail = if (e.detail.isNotBlank()) " · ${e.detail.take(40)}" else ""
        return "$arrow $time ${e.peer} $tag$body$state$detail"
    }
}
