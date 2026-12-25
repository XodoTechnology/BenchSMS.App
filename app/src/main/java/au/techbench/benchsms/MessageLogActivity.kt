package au.techbench.benchsms

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.store.MessageLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device message history. Tap an entry for full text plus resend actions:
 * inbound messages re-post to the BenchSMS server ("resend to webui"),
 * outbound messages ask the server to re-queue them for the phone to send
 * again on the next poll ("resend to end user").
 */
class MessageLogActivity : AppCompatActivity() {

    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var count: TextView
    private var entries = listOf<MessageLog.Entry>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_log)
        list = findViewById(R.id.log_list)
        empty = findViewById(R.id.log_empty)
        count = findViewById(R.id.log_count)
        findViewById<Button>(R.id.btn_clear_log).setOnClickListener {
            MessageLog.clear(this)
            refresh()
        }
        list.setOnItemClickListener { _, _, pos, _ -> onEntryClick(entries[pos]) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        entries = MessageLog.recent(this, 300)
        count.text = "${entries.size} entr${if (entries.size == 1) "y" else "ies"} · newest first · tap to view/resend"
        empty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        list.adapter = LogAdapter()
    }

    private fun onEntryClick(e: MessageLog.Entry) {
        val labels = mutableListOf<CharSequence>()
        val actions = mutableListOf<() -> Unit>()
        if (e.resendableInbound) {
            labels += "Resend to server"
            actions += { resendInbound(e) }
        }
        if (e.resendableOutbound) {
            labels += "Resend to recipient"
            actions += { resendOutbound(e) }
        }
        if (e.body.isNotBlank()) {
            labels += "Copy text"
            actions += {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("message", e.body))
                toast("Copied")
            }
        }
        labels += "Close"
        actions += { }

        AlertDialog.Builder(this)
            .setTitle(entryTitle(e))
            .setMessage(entryDetail(e))
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun entryTitle(e: MessageLog.Entry): String {
        val dir = if (e.dir == "in") "Received" else "Sent"
        val stamp = SimpleDateFormat("d MMM HH:mm:ss", Locale.US).format(Date(e.ts))
        return "$dir · $stamp"
    }

    private fun entryDetail(e: MessageLog.Entry): String = buildString {
        appendLine("${e.peer} · ${e.type} · ${e.status}")
        if (e.subject.isNotBlank()) appendLine("Subject: ${e.subject}")
        if (e.detail.isNotBlank()) appendLine(e.detail)
        appendLine()
        append(if (e.body.isBlank()) "(no text body)" else e.body.take(2000))
    }

    private fun resendInbound(e: MessageLog.Entry) {
        Thread {
            val ok = ApiClient(this).postInbound(
                from = e.peer,
                body = e.body.ifBlank { null },
                type = e.type,
                receivedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(Date(e.ts)),
                subject = e.subject.ifBlank { null },
                attachments = MessageLog.mediaFor(this, e))
            runOnUiThread {
                if (ok) {
                    MessageLog.setStatusById(this, e.id, "received", "resent to server")
                    toast("Re-sent to server")
                    refresh()
                } else {
                    toast("Server unreachable -- try again later")
                }
            }
        }.start()
    }

    private fun resendOutbound(e: MessageLog.Entry) {
        Thread {
            val ok = ApiClient(this).requeue(e.ref.toInt())
            runOnUiThread {
                if (ok) {
                    MessageLog.setStatus(this, e.ref, "queued", "re-queued for resend")
                    toast("Re-queued -- phone sends on next poll")
                    refresh()
                } else {
                    toast("Requeue failed -- message may already be in flight")
                }
            }
        }.start()
    }

    private inner class LogAdapter : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = entries[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_log, parent, false)
            val e = entries[position]
            val tv = v.findViewById<TextView>(R.id.log_line)
            tv.text = MessageLog.line(e)
            tv.setTextColor(ContextCompat.getColor(this@MessageLogActivity, when {
                e.status == "failed" -> android.R.color.holo_red_light
                e.type == "diag" -> android.R.color.darker_gray
                else -> android.R.color.white
            }))
            return v
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
