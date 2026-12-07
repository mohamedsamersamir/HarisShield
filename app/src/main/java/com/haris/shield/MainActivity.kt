package com.haris.shield

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        private const val REQ_VPN = 100
        private const val REQ_NOTIF = 101
    }

    private lateinit var statusBox: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var statusSubText: TextView
    private lateinit var todayCountText: TextView
    private lateinit var totalCountText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var modeValueText: TextView
    private lateinit var switchBypass: Switch

    private var updatingUi = false

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusBox = findViewById(R.id.statusBox)
        statusText = findViewById(R.id.statusText)
        statusSubText = findViewById(R.id.statusSubText)
        todayCountText = findViewById(R.id.todayCountText)
        totalCountText = findViewById(R.id.totalCountText)
        toggleBtn = findViewById(R.id.btnToggle)
        modeValueText = findViewById(R.id.modeValueText)
        switchBypass = findViewById(R.id.switchBypass)

        toggleBtn.setOnClickListener {
            if (DnsVpnService.isRunning) {
                askPin { stopProtection() }
            } else {
                startProtection()
            }
        }

        findViewById<Button>(R.id.btnMode).setOnClickListener {
            askPin { showModePicker() }
        }

        switchBypass.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            // نعيد الزر لحالته الحالية مؤقتاً لحين التأكد من الرقم السري
            updatingUi = true
            switchBypass.isChecked = !isChecked
            updatingUi = false

            askPin {
                Prefs.setBypassBlockEnabled(this, isChecked)
                refresh()
                toast(getString(R.string.saved))
            }
        }

        findViewById<Button>(R.id.btnBlock).setOnClickListener {
            askPin {
                editList(R.string.block_title, R.string.block_hint, Prefs.getBlockText(this)) { text ->
                    Prefs.setBlockText(this, text)
                }
            }
        }

        findViewById<Button>(R.id.btnAllow).setOnClickListener {
            askPin {
                editList(R.string.allow_title, R.string.allow_hint, Prefs.getAllowText(this)) { text ->
                    Prefs.setAllowText(this, text)
                }
            }
        }

        findViewById<Button>(R.id.btnLog).setOnClickListener {
            askPin { showLog() }
        }

        findViewById<Button>(R.id.btnTestDomain).setOnClickListener {
            showTestDomainDialog()
        }

        findViewById<Button>(R.id.btnVpnSettings).setOnClickListener {
            openVpnSettings()
        }

        findViewById<Button>(R.id.btnPin).setOnClickListener {
            askPin { showSetPin(false) }
        }

        findViewById<Button>(R.id.btnTips).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.tips_title)
                .setMessage(R.string.tips_body)
                .setPositiveButton(R.string.ok, null)
                .show()
        }

        if (!Prefs.hasPin(this)) {
            showSetPin(true)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    // ---------- التشغيل والإيقاف ----------

    private fun startProtection() {
        if (!Prefs.hasPin(this)) {
            showSetPin(true)
            return
        }
        requestNotificationPermissionIfNeeded()

        val intent = VpnService.prepare(this)
        if (intent != null) {
            startActivityForResult(intent, REQ_VPN)
        } else {
            onVpnReady()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }
    }

    private fun onVpnReady() {
        Prefs.setEnabled(this, true)
        val svcIntent = Intent(this, DnsVpnService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
        handler.postDelayed({ refresh() }, 500)
    }

    private fun stopProtection() {
        Prefs.setEnabled(this, false)
        val stopIntent = Intent(this, DnsVpnService::class.java).apply {
            action = DnsVpnService.ACTION_STOP
        }
        try {
            startService(stopIntent)
        } catch (e: Exception) {
            stopService(Intent(this, DnsVpnService::class.java))
        }
        handler.postDelayed({ refresh() }, 350)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                onVpnReady()
            } else {
                toast(getString(R.string.vpn_denied))
            }
        }
    }

    private fun openVpnSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (e2: Exception) {
                toast(getString(R.string.settings_open_error))
            }
        }
    }

    private fun refresh() {
        val on = DnsVpnService.isRunning
        statusBox.setBackgroundResource(if (on) R.drawable.bg_status_on else R.drawable.bg_status_off)
        statusText.text = getString(if (on) R.string.status_on else R.string.status_off)
        statusText.setTextColor(getColor(if (on) R.color.primary_green else R.color.danger_red))
        statusSubText.text = getString(if (on) R.string.status_sub_on else R.string.status_sub_off)

        toggleBtn.text = getString(if (on) R.string.btn_stop else R.string.btn_start)
        toggleBtn.setBackgroundResource(if (on) R.drawable.btn_primary_off else R.drawable.btn_primary_on)

        todayCountText.text = Prefs.todayBlockedCount(this).toString()
        totalCountText.text = Prefs.blockedCount(this).toString()

        val strict = Prefs.getProtectionMode(this) == Prefs.MODE_STRICT
        modeValueText.text = getString(if (strict) R.string.mode_strict else R.string.mode_standard)

        updatingUi = true
        switchBypass.isChecked = Prefs.isBypassBlockEnabled(this)
        updatingUi = false
    }

    // ---------- الحوارات ----------

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun pinField(): EditText {
        val et = EditText(this)
        et.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        et.hint = getString(R.string.pin_hint)
        return et
    }

    private fun askPin(onOk: () -> Unit) {
        val lockSecs = Prefs.pinLockRemainingSeconds(this)
        if (lockSecs > 0L) {
            toast(getString(R.string.pin_locked, lockSecs))
            return
        }

        val et = pinField()
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(48, 20, 48, 0)
        box.addView(et)

        AlertDialog.Builder(this)
            .setTitle(R.string.enter_pin)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                if (Prefs.checkPin(this, et.text.toString())) {
                    onOk()
                } else {
                    val lockedNow = Prefs.pinLockRemainingSeconds(this)
                    if (lockedNow > 0L) {
                        toast(getString(R.string.pin_locked, lockedNow))
                    } else {
                        val left = Prefs.pinRemainingAttempts(this)
                        toast(getString(R.string.wrong_pin_left, left))
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showSetPin(mandatory: Boolean) {
        val a = pinField()
        a.hint = getString(R.string.new_pin)
        val b = pinField()
        b.hint = getString(R.string.confirm_pin)

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(48, 20, 48, 0)
        box.addView(a)
        box.addView(b)

        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.set_pin_title)
            .setView(box)
            .setCancelable(!mandatory)
            .setPositiveButton(R.string.save, null)
        if (!mandatory) {
            builder.setNegativeButton(R.string.cancel, null)
        }
        val dialog = builder.create()
        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val p1 = a.text.toString()
            val p2 = b.text.toString()
            if (p1.length < 4) {
                toast(getString(R.string.pin_short))
            } else if (p1 != p2) {
                toast(getString(R.string.pin_mismatch))
            } else {
                Prefs.setPin(this, p1)
                dialog.dismiss()
                toast(getString(R.string.pin_saved))
            }
        }
    }

    private fun showModePicker() {
        val items = arrayOf(
            getString(R.string.mode_strict),
            getString(R.string.mode_standard)
        )
        val currentIdx = if (Prefs.getProtectionMode(this) == Prefs.MODE_STRICT) 0 else 1
        var selectedIdx = currentIdx

        AlertDialog.Builder(this)
            .setTitle(R.string.mode_dialog_title)
            .setSingleChoiceItems(items, currentIdx) { _, which ->
                selectedIdx = which
            }
            .setPositiveButton(R.string.save) { _, _ ->
                val newMode = if (selectedIdx == 0) Prefs.MODE_STRICT else Prefs.MODE_STANDARD
                Prefs.setProtectionMode(this, newMode)
                refresh()
                toast(getString(R.string.mode_changed))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun editList(titleRes: Int, hintRes: Int, current: String, onSave: (String) -> Unit) {
        val et = EditText(this)
        et.setText(current)
        et.hint = getString(hintRes)
        et.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_VARIATION_URI
        et.minLines = 5
        et.gravity = Gravity.TOP or Gravity.START
        et.textDirection = View.TEXT_DIRECTION_LTR

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(48, 20, 48, 0)
        box.addView(et)

        AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                onSave(et.text.toString())
                toast(getString(R.string.saved))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showLog() {
        val entries = Prefs.getLog(this)
        if (entries.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.log_title)
                .setMessage(R.string.log_empty)
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }

        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.US)
        val displayItems = Array(entries.size) { idx ->
            val e = entries[idx]
            "${fmt.format(Date(e.first))}  •  ${e.second}"
        }

        AlertDialog.Builder(this)
            .setTitle("${getString(R.string.log_title)}\n(${getString(R.string.log_item_hint)})")
            .setItems(displayItems) { _, which ->
                val domain = entries[which].second
                confirmAllowDomain(domain)
            }
            .setPositiveButton(R.string.ok, null)
            .setNeutralButton(R.string.clear_log) { _, _ ->
                Prefs.clearLog(this)
                refresh()
            }
            .show()
    }

    private fun confirmAllowDomain(domain: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.allow_confirm_title)
            .setMessage(getString(R.string.allow_confirm_msg, domain))
            .setPositiveButton(R.string.ok) { _, _ ->
                Prefs.addAllowedDomain(this, domain)
                toast(getString(R.string.allow_added, domain))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showTestDomainDialog() {
        val et = EditText(this)
        et.hint = getString(R.string.test_hint)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        et.textDirection = View.TEXT_DIRECTION_LTR

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(48, 20, 48, 0)
        box.addView(et)

        AlertDialog.Builder(this)
            .setTitle(R.string.test_title)
            .setView(box)
            .setPositiveButton(R.string.test_btn) { _, _ ->
                val domain = Blocklist.normalize(et.text.toString())
                if (domain.isEmpty()) {
                    toast(getString(R.string.test_empty))
                    return@setPositiveButton
                }
                val verdict = Blocklist.evaluate(
                    domainRaw = domain,
                    custom = Prefs.getBlockList(this),
                    allowed = Prefs.getAllowList(this),
                    blockBypass = Prefs.isBypassBlockEnabled(this)
                )
                val blocked = Blocklist.isBlockedVerdict(verdict)
                val header = getString(
                    if (blocked) R.string.test_result_blocked else R.string.test_result_allowed,
                    domain
                )
                val reason = when (verdict) {
                    Blocklist.Verdict.ALLOWED_BY_LIST -> getString(R.string.reason_allowlist)
                    Blocklist.Verdict.BLOCKED_CUSTOM -> getString(R.string.reason_custom_block)
                    Blocklist.Verdict.BLOCKED_ADULT -> getString(R.string.reason_adult_keyword)
                    Blocklist.Verdict.BLOCKED_BYPASS -> getString(R.string.reason_bypass_block)
                    Blocklist.Verdict.PASS_TO_UPSTREAM -> getString(R.string.reason_upstream)
                }
                AlertDialog.Builder(this)
                    .setTitle(header)
                    .setMessage(reason)
                    .setPositiveButton(R.string.ok, null)
                    .show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
