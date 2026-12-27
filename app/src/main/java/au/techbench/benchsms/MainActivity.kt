package au.techbench.benchsms

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Telephony
import android.view.View
import android.widget.Button
import android.widget.EditText
import com.google.android.material.materialswitch.MaterialSwitch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import au.techbench.benchsms.gateway.GatewayService
import au.techbench.benchsms.net.ApiClient
import au.techbench.benchsms.store.MessageLog
import au.techbench.benchsms.net.Release
import au.techbench.benchsms.net.Updater
import au.techbench.benchsms.store.Prefs.pairedDeviceId
import au.techbench.benchsms.store.Prefs.deviceName
import au.techbench.benchsms.store.Prefs.pairedDeviceToken
import au.techbench.benchsms.store.Prefs.gatewayEnabled
import au.techbench.benchsms.store.Prefs.lastStatus
import au.techbench.benchsms.store.Prefs.paired
import au.techbench.benchsms.store.Prefs.normalizeServerUrl
import au.techbench.benchsms.store.Prefs.phoneNumber
import au.techbench.benchsms.store.Prefs.pollIntervalSec
import au.techbench.benchsms.store.Prefs.batchSize
import au.techbench.benchsms.store.Prefs.autoSmsOnCall
import au.techbench.benchsms.store.Prefs.autoSmsText
import au.techbench.benchsms.store.Prefs.callSmsPattern
import au.techbench.benchsms.store.Prefs.serverUrl

class MainActivity : AppCompatActivity() {

    private val perms = mutableListOf(
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_SMS,
        Manifest.permission.SEND_SMS,
        Manifest.permission.RECEIVE_MMS,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.ANSWER_PHONE_CALLS,
    ).apply {
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    private lateinit var status: TextView
    private lateinit var statusDot: View
    private lateinit var logPreview: TextView
    private var pendingUpdate: Release? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        statusDot = findViewById(R.id.status_dot)
        logPreview = findViewById(R.id.log_preview)

        findViewById<EditText>(R.id.server_url).setText(serverUrl)
        findViewById<EditText>(R.id.device_name).setText(deviceName)
        findViewById<EditText>(R.id.phone_number).setText(phoneNumber)
        findViewById<EditText>(R.id.poll_interval).setText(pollIntervalSec.toString())
        findViewById<EditText>(R.id.batch_size).setText(batchSize.toString())
        findViewById<MaterialSwitch>(R.id.switch_auto_sms).isChecked = autoSmsOnCall
        findViewById<EditText>(R.id.auto_sms_text).setText(autoSmsText)
        findViewById<EditText>(R.id.call_sms_pattern).setText(callSmsPattern)

        findViewById<Button>(R.id.btn_permissions).setOnClickListener {
            ActivityCompat.requestPermissions(this, perms, 1)
        }
        findViewById<Button>(R.id.btn_default_sms).setOnClickListener {
            requestDefaultSms()
        }
        findViewById<Button>(R.id.btn_pair).setOnClickListener { pair() }
        findViewById<Button>(R.id.btn_toggle).setOnClickListener { toggleGateway() }
        findViewById<Button>(R.id.btn_save_poll).setOnClickListener { savePollSettings() }
        findViewById<Button>(R.id.btn_battery).setOnClickListener { requestBatteryExemption() }
        findViewById<Button>(R.id.btn_update).setOnClickListener { startUpdate() }
        findViewById<Button>(R.id.btn_check_update).setOnClickListener { checkForUpdate(manual = true) }
        findViewById<Button>(R.id.btn_open_log).setOnClickListener {
            startActivity(Intent(this, MessageLogActivity::class.java))
        }
        findViewById<Button>(R.id.btn_default_dialer).setOnClickListener {
            requestDefaultDialer()
        }
        findViewById<Button>(R.id.btn_save_calls).setOnClickListener { saveCallSettings() }
        findViewById<TextView>(R.id.version_label).append("\nBenchSMS v" + Updater(this).currentVersionName())
        checkForUpdate()
    }

    /** Silent check on open; the manual button bypasses nothing -- it just reports. */
    private fun checkForUpdate(manual: Boolean = false) {
        val btn = findViewById<Button>(R.id.btn_check_update)
        val ctx = this
        if (manual) {
            btn.isEnabled = false
            btn.text = "Checking…"
        }
        Thread {
            val rel = Updater(ctx).check()
            runOnUiThread {
                btn.isEnabled = true
                btn.text = "Check for updates"
                when {
                    rel != null -> {
                        pendingUpdate = rel
                        findViewById<Button>(R.id.btn_update).apply {
                            text = "Update to v${rel.versionName} available"
                            visibility = View.VISIBLE
                        }
                        if (manual) toast("Update v${rel.versionName} available")
                    }
                    manual -> toast("Up to date (v" + Updater(ctx).currentVersionName() + ")")
                }
            }
        }.start()
    }

    private fun startUpdate() {
        val rel = pendingUpdate ?: return
        val up = Updater(this)
        if (!up.canInstall()) {
            toast("Allow installs from this app first")
            up.openInstallPermissionSettings()
            return
        }
        val btn = findViewById<Button>(R.id.btn_update)
        btn.isEnabled = false
        btn.text = "Downloading update…"
        Thread {
            val apk = up.download(rel) { pct ->
                runOnUiThread { btn.text = "Downloading update… $pct%" }
            }
            runOnUiThread {
                btn.isEnabled = true
                if (apk == null) {
                    btn.text = "Update to v${rel.versionName} -- retry?"
                    toast("Download failed -- check connection")
                } else {
                    btn.text = "Installing…"
                    up.install(apk)
                }
            }
        }.start()
    }

    private fun savePollSettings() {
        pollIntervalSec = findViewById<EditText>(R.id.poll_interval)
            .text.toString().toIntOrNull() ?: 30
        batchSize = findViewById<EditText>(R.id.batch_size)
            .text.toString().toIntOrNull() ?: 10
        toast("Poll settings saved -- applies to the running gateway")
    }

    override fun onResume() {
        super.onResume()
        // Self-heal: updates/reinstalls kill the service; restart it when the
        // user opens the app with the gateway still enabled.
        if (gatewayEnabled && paired() && !GatewayService.running) {
            ContextCompat.startForegroundService(this, Intent(this, GatewayService::class.java))
        }
        refreshStatus()
    }

    private fun refreshStatus() {
        val granted = perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        val isDefault = Telephony.Sms.getDefaultSmsPackage(this) == packageName
        val rm = getSystemService(RoleManager::class.java)
        val isDialer = rm.isRoleHeld(RoleManager.ROLE_DIALER)
        val pm = getSystemService(PowerManager::class.java)
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        status.text = buildString {
            append("Permissions: ${if (granted) "granted" else "MISSING"}\n")
            append("Default SMS app: ${if (isDefault) "yes" else "NO -- required for MMS"}\n")
            append("Default dialer: ${if (isDialer) "yes" else "no -- needed for call handling"}\n")
            append("Call handling: ${if (autoSmsOnCall) "on" else "off"}\n")
            append("Battery optimisation: ${if (batteryOk) "exempt" else "RESTRICTED -- tap below"}\n")
            append("Paired: ${if (paired()) "yes (device #$pairedDeviceId)" else "no"}\n")
            if (serverUrl.isNotBlank()) {
                append("Server: $serverUrl" +
                    if (serverUrl.startsWith("http://")) "  (plaintext -- use https)" else "")
                append("\n")
            }
            append("Gateway: ${if (gatewayEnabled) "enabled" else "disabled"} · service ${if (GatewayService.running) "running" else "stopped"}\n")
            append("Status: $lastStatus")
        }
        val alive = gatewayEnabled && GatewayService.running
        statusDot.setBackgroundResource(if (alive) R.drawable.dot_on else R.drawable.dot_off)
        val recent = MessageLog.recent(this, 3)
        logPreview.text = if (recent.isEmpty()) "No messages logged yet"
            else recent.joinToString("\n") { MessageLog.line(it) }
        findViewById<Button>(R.id.btn_toggle).text =
            if (gatewayEnabled) "Stop gateway" else "Start gateway"
        findViewById<Button>(R.id.btn_save_poll).text =
            "Save poll settings · every $pollIntervalSec s · $batchSize msg"
    }

    private fun pair() {
        val normalized = normalizeServerUrl(
            findViewById<EditText>(R.id.server_url).text.toString())
        if (normalized == null) {
            toast("Server URL must be http(s)://host[:port]"); return
        }
        serverUrl = normalized
        deviceName = findViewById<EditText>(R.id.device_name).text.toString()
        phoneNumber = findViewById<EditText>(R.id.phone_number).text.toString()
        val code = findViewById<EditText>(R.id.pairing_code).text.toString()
        savePollSettingsQuietly()

        if (code.isBlank()) {
            toast("Pairing code required"); return
        }
        val ctx = this
        Thread {
            val result = ApiClient(ctx).pair(code, ctx.deviceName, ctx.phoneNumber)
            runOnUiThread {
                if (result != null) {
                    ctx.pairedDeviceId = result.first
                    ctx.pairedDeviceToken = result.second
                    // Round-trip verify: keystore may be unavailable on
                    // some devices -- don't claim success if it didn't save.
                    if (ctx.pairedDeviceToken.isBlank()) {
                        toast("Paired, but secure token storage failed on this device")
                    } else {
                        toast("Paired as device #${result.first}")
                    }
                } else {
                    toast("Pairing failed -- check URL + code")
                }
                refreshStatus()
            }
        }.start()
    }

    private fun toggleGateway() {
        if (gatewayEnabled) {
            gatewayEnabled = false
            stopService(Intent(this, GatewayService::class.java))
        } else {
            if (!paired()) { toast("Pair first"); return }
            gatewayEnabled = true
            ContextCompat.startForegroundService(this, Intent(this, GatewayService::class.java))
        }
        refreshStatus()
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Already exempt from battery optimisation"); return
        }
        startActivity(
            Intent(
                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun requestDefaultSms() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_SMS) && !rm.isRoleHeld(RoleManager.ROLE_SMS)) {
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_SMS), 2)
                return
            }
        }
        @Suppress("DEPRECATION")
        startActivity(Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
            .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName))
    }

    private fun requestDefaultDialer() {
        val rm = getSystemService(RoleManager::class.java)
        if (rm.isRoleAvailable(RoleManager.ROLE_DIALER) &&
            !rm.isRoleHeld(RoleManager.ROLE_DIALER)
        ) {
            startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER), 3)
        } else {
            toast("Default dialer role ${if (rm.isRoleHeld(RoleManager.ROLE_DIALER)) "already held" else "not available"}")
        }
    }

    private fun saveCallSettings() {
        autoSmsOnCall = findViewById<MaterialSwitch>(R.id.switch_auto_sms).isChecked
        autoSmsText = findViewById<EditText>(R.id.auto_sms_text)
            .text.toString().trim()
        callSmsPattern = findViewById<EditText>(R.id.call_sms_pattern)
            .text.toString().trim()
        toast("Call settings saved")
        refreshStatus()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        refreshStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun savePollSettingsQuietly() {
        pollIntervalSec = findViewById<EditText>(R.id.poll_interval)
            .text.toString().toIntOrNull() ?: 30
        batchSize = findViewById<EditText>(R.id.batch_size)
            .text.toString().toIntOrNull() ?: 10
    }
}
