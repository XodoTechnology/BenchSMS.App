package au.techbench.benchsms.call

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.util.Log
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.sms.SmsSender
import au.techbench.benchsms.store.MessageLog
import au.techbench.benchsms.store.Prefs.autoSmsOnCall
import au.techbench.benchsms.store.Prefs.autoSmsText
import au.techbench.benchsms.store.Prefs.callSmsPattern

private const val TAG = "BenchSmsCall"
private const val SAFETY_DISCONNECT_MS = 6000L

/**
 * Default-dialer in-call service. Telecom binds this whenever a call is
 * active (it's also the ROLE_DIALER contract requirement on targetSdk 33+).
 * For incoming cellular calls, while call handling is enabled it:
 *  - answers and hangs up immediately
 *  - texts back callers whose number matches the configured pattern
 *    (default: AU mobiles; landlines/international ignored)
 *  - reports the attempt to the panel (BenchSMS -> webhook receiver)
 * With the toggle off the call proceeds completely normally.
 */
class BenchInCallService : InCallService() {

    private val main = Handler(Looper.getMainLooper())
    private val handled = HashSet<String>()

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        val details = call.details ?: return
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) return
        if (call.state != Call.STATE_RINGING) return
        val number = details.handle?.schemeSpecificPart ?: ""
        val key = "${details.handle}|${System.currentTimeMillis() / 60_000}"
        if (!handled.add(key)) return
        if (handled.size > 200) handled.clear()
        handleIncoming(number, call)
    }

    private fun handleIncoming(number: String, call: Call) {
        val ctx = applicationContext
        if (!ctx.autoSmsOnCall) return

        // Answer, then hang up the moment the call reaches ACTIVE.
        // Disconnecting while RINGING rejects the call and lands the caller
        // in voicemail; disconnecting mid-setup raced VoLTE establishment
        // and left the call up. ACTIVE means the session is established, so
        // the hangup takes the normal end-call path.
        if (call.state == Call.STATE_ACTIVE) {
            main.postDelayed({ runCatching { call.disconnect() } }, 100)
        } else {
            runCatching {
                if (call.state == Call.STATE_RINGING) {
                    call.answer(VideoProfile.STATE_AUDIO_ONLY)
                }
            }
            call.registerCallback(object : Call.Callback() {
                override fun onStateChanged(c: Call, state: Int) {
                    if (state == Call.STATE_ACTIVE) {
                        main.post { runCatching { c.disconnect() } }
                    }
                }
            })
        }
        // Safety net: never leave an auto-handled call up longer than ~6s.
        main.postDelayed({
            runCatching {
                if (call.state == Call.STATE_RINGING ||
                    call.state == Call.STATE_ACTIVE
                ) call.disconnect()
            }
        }, SAFETY_DISCONNECT_MS)

        Thread {
            try {
                val replied = matchesSmsPattern(ctx, number) && sendAutoSms(ctx, number)
                ApiClient(ctx).reportCall(number, replied)
            } catch (t: Throwable) {
                Log.w(TAG, "call side-effects failed: $t")
            }
        }.start()
    }

    /** Returns true when the SMS actually went to the radio. */
    private fun sendAutoSms(ctx: Context, to: String): Boolean {
        return try {
            val api = ApiClient(ctx)
            val text = ctx.autoSmsText
            val sms = SmsSender.smsManagerForDevice(ctx)
            if (sms == null) {
                MessageLog.log(ctx, "out", "sms", to, text,
                    "failed", "auto-reply: no SmsManager")
                return false
            }
            sms.sendTextMessage(to, null, text, null, null)
            MessageLog.log(ctx, "out", "sms", to, text,
                "sent", "auto-reply to call")
            api.reportSentSms(to, text)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "auto-sms failed: $t")
            false
        }
    }

    /** Caller-ID gate for the auto-reply SMS. The configured regex is
     *  matched against the digits-only number (non-digits stripped,
     *  leading "00" international prefix removed). Blank pattern matches
     *  every caller; an invalid regex matches none (fail-safe: no texts). */
    internal fun matchesSmsPattern(ctx: Context, raw: String): Boolean {
        val pattern = ctx.callSmsPattern.trim()
        if (pattern.isEmpty()) return true
        var d = raw.filter { it.isDigit() }
        if (d.startsWith("00")) d = d.drop(2)
        return try {
            Regex(pattern).containsMatchIn(d)
        } catch (t: Throwable) {
            Log.w(TAG, "bad call_sms_pattern regex: $t")
            false
        }
    }
}
