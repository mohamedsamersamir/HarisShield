package com.haris.shield

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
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
import java.net.URLEncoder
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
    private lateinit var licenseBannerText: TextView

    private var updatingUi = false
    private var paywallShown = false

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // لغة الواجهة (عربي/إنجليزي) قبل أي عرض — ينعكس معها اتجاه الواجهة
        super.attachBaseContext(Lang.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        Prefs.ensureTrialStarted(this)
        syncServerTrial()

        statusBox = findViewById(R.id.statusBox)
        statusText = findViewById(R.id.statusText)
        statusSubText = findViewById(R.id.statusSubText)
        todayCountText = findViewById(R.id.todayCountText)
        totalCountText = findViewById(R.id.totalCountText)
        toggleBtn = findViewById(R.id.btnToggle)
        modeValueText = findViewById(R.id.modeValueText)
        switchBypass = findViewById(R.id.switchBypass)
        licenseBannerText = findViewById(R.id.licenseBannerText)

        findViewById<Button>(R.id.btnBuy).setOnClickListener { showPaywall() }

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

        findViewById<Button>(R.id.btnLanguage).setOnClickListener {
            showLanguagePicker()
        }

        if (!Prefs.hasPin(this)) {
            showSetPin(true)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
        syncServerTrial()
    }

    /**
     * مزامنة التجربة مع السيرفر في الخلفية (مرة كل ساعة كحد أقصى).
     * لا تمنع الواجهة ولا تفعل شيئاً عند عدم وجود إنترنت أو فشل السيرفر —
     * يبقى الحكم للتجربة المحلية حتى يصل رد صالح من السيرفر.
     */
    private fun syncServerTrial() {
        if (!Prefs.shouldCheckServer(this)) return
        TrialServer.checkTrialAsync(this, License.deviceCode(this)) { ok ->
            if (ok) refresh()
        }
        TrialServer.checkStatusAsync(this, License.deviceCode(this)) { result ->
            if (result != null) handleServerStatus(result)
        }
    }

    /**
     * يعالج نتيجة /status: إذا وصل كود تفعيل من السيرفر بعد موافقة البائع
     * يتحقق منه محلياً (نفس خوارزمية License) ثم يفعّل النسخة نهائياً
     * ويعرض الكود للمستخدم.
     */
    private fun handleServerStatus(result: TrialServer.StatusResult) {
        val code = result.activationCode
        if (code != null && !Prefs.isLicensed(this)) {
            if (code == License.expectedActivationCode(License.deviceCode(this))) {
                Prefs.setLicensed(this)
                paywallShown = false
                if (!isFinishing) {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.activation_title)
                        .setMessage(getString(R.string.activation_server_code, code))
                        .setPositiveButton(R.string.ok, null)
                        .show()
                }
            }
        }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    // ---------- التشغيل والإيقاف ----------

    private fun startProtection() {
        if (!Prefs.isAccessAllowed(this)) {
            showPaywall()
            toast(getString(R.string.trial_ended_toast))
            return
        }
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

        // حالة الترخيص/التجربة + إيقاف الحماية عند انتهاء التجربة دون شراء
        if (Prefs.isLicensed(this)) {
            licenseBannerText.text = getString(R.string.license_full)
            paywallShown = false
        } else if (Prefs.isGraceActive(this)) {
            licenseBannerText.text = getString(R.string.license_grace)
        } else {
            val days = Prefs.trialDaysRemaining(this)
            licenseBannerText.text = when {
                days >= 2 -> getString(R.string.license_trial_days, days)
                days == 1 -> getString(R.string.license_trial_last_day)
                else -> getString(R.string.license_trial_ended)
            }
            if (on && !Prefs.isAccessAllowed(this)) {
                stopProtection()
                if (!paywallShown) {
                    paywallShown = true
                    showPaywall()
                }
            }
        }

        // طلب دفع معلّق: جلب حالة الطلب من السيرفر (مرة كل دقيقة كحد أقصى)
        // حتى يصل كود التفعيل للتطبيق تلقائياً بعد موافقة البائع.
        if (!Prefs.isLicensed(this) && Prefs.shouldCheckClaimStatus(this)) {
            TrialServer.checkStatusAsync(this, License.deviceCode(this)) { result ->
                if (result != null) handleServerStatus(result)
            }
        }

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

    /** تغيير لغة الواجهة يدوياً (عربي/إنجليزي) — يُحفظ ويُطبّق فوراً.
     *  لا يحتاج رقماً سرياً: تغيير اللغة لا يفتح أي حماية، والسعر الأجنبي
     *  أعلى أصلاً. */
    private fun showLanguagePicker() {
        val items = arrayOf("العربية", "English")
        val currentIdx = if (Lang.isArabic(this)) 0 else 1
        AlertDialog.Builder(this)
            .setTitle(R.string.language_dialog_title)
            .setSingleChoiceItems(items, currentIdx) { dialog, which ->
                val lang = if (which == 0) Lang.AR else Lang.EN
                dialog.dismiss()
                if (lang != Lang.current(this)) {
                    Prefs.setLanguage(this, lang)
                    recreate()
                }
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

    // ---------- الشراء والتفعيل ----------

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("haris", text))
        toast(getString(R.string.copied))
    }

    private fun paymentRow(label: String, number: String): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, 6, 0, 6)

        val tv = TextView(this)
        tv.text = label
        tv.textSize = 14f

        val num = TextView(this)
        num.text = number
        num.textSize = 15f
        num.textDirection = View.TEXT_DIRECTION_LTR
        num.setPadding(10, 0, 10, 0)

        val copy = Button(this)
        copy.text = getString(R.string.btn_copy)
        copy.setOnClickListener { copyToClipboard(number) }

        row.addView(tv)
        row.addView(num)
        row.addView(copy)
        return row
    }

    private fun showPaywall() {
        val expired = !Prefs.isLicensed(this) && !Prefs.isTrialActive(this)
        val deviceCode = License.deviceCode(this)

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(48, 16, 48, 0)

        val price = TextView(this)
        price.text = getString(R.string.paywall_price)
        price.textSize = 16f
        price.setTypeface(null, Typeface.BOLD)
        box.addView(price)

        val how = TextView(this)
        how.text = getString(R.string.paywall_how)
        how.textSize = 13f
        how.setPadding(0, 12, 0, 8)
        box.addView(how)

        for (m in License.paymentMethods(Lang.isArabic(this))) {
            box.addView(paymentRow(methodLabel(m.code), m.number))
        }

        val codeRow = LinearLayout(this)
        codeRow.orientation = LinearLayout.HORIZONTAL
        codeRow.gravity = Gravity.CENTER_VERTICAL
        codeRow.setPadding(0, 12, 0, 0)

        val codeLabel = TextView(this)
        codeLabel.text = getString(R.string.paywall_device_code)
        codeLabel.textSize = 14f

        val codeValue = TextView(this)
        codeValue.text = deviceCode
        codeValue.textSize = 16f
        codeValue.setTypeface(null, Typeface.BOLD)
        codeValue.textDirection = View.TEXT_DIRECTION_LTR
        codeValue.setPadding(8, 0, 8, 0)

        val codeCopy = Button(this)
        codeCopy.text = getString(R.string.btn_copy)
        codeCopy.setOnClickListener { copyToClipboard(deviceCode) }

        codeRow.addView(codeLabel)
        codeRow.addView(codeValue)
        codeRow.addView(codeCopy)
        box.addView(codeRow)

        val claimBtn = Button(this)
        claimBtn.text = getString(R.string.btn_claim_paid)
        claimBtn.setPadding(0, 20, 0, 0)
        box.addView(claimBtn)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (expired) R.string.paywall_title_expired else R.string.paywall_title_buy)
            .setView(box)
            .setPositiveButton(R.string.btn_enter_code) { _, _ -> showActivationDialog() }
            .setNeutralButton(R.string.btn_whatsapp) { _, _ -> openWhatsApp() }
            .setNegativeButton(R.string.cancel, null)
            .create()
        claimBtn.setOnClickListener {
            dialog.dismiss()
            showClaimMethodPicker()
        }
        dialog.show()
    }

    /** الاسم المعروض لطريقة الدفع حسب لغة الواجهة. */
    private fun methodLabel(code: String): String = getString(
        when (code) {
            "instapay" -> R.string.method_instapay
            else -> R.string.method_we_wallet
        }
    )

    /** يختار المستخدم طريقة الدفع التي حوّل بها، ثم يسجّل طلبه على السيرفر
     *  فيمنحه السيرفر تفعيلاً مؤقتاً 24 ساعة بانتظار تأكيد البائع.
     *  في الواجهة الإنجليزية توجد طريقة واحدة فقط (محفظة وي من الخارج)
     *  فيُسجّل الطلب مباشرة دون سؤال. يُرسل للسيرفر كود الطريقة
     *  (instapay / we_wallet / we_wallet_intl) لا الاسم المعروض. */
    private fun showClaimMethodPicker() {
        val methods = License.paymentMethods(Lang.isArabic(this))
        if (methods.size == 1) {
            submitClaim(methods[0].code)
            return
        }
        val labels = methods.map { methodLabel(it.code) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.claim_method_title)
            .setItems(labels) { _, which ->
                submitClaim(methods[which].code)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun submitClaim(methodCode: String) {
        TrialServer.claimAsync(this, License.deviceCode(this), methodCode) { result ->
            if (result != null) {
                toast(getString(R.string.claim_success))
                refresh()
            } else {
                toast(getString(R.string.claim_error))
            }
        }
    }

    private fun openWhatsApp() {
        val msg = if (Lang.isArabic(this)) {
            "مرحباً، أريد تفعيل تطبيق حارس. كود جهازي: " +
                License.deviceCode(this) + ". أرسلت الدفع " + License.PRICE_AR + "."
        } else {
            "Hello, I want to activate Haris Shield. My device code: " +
                License.deviceCode(this) + ". I sent the " + License.PRICE_EN + " payment."
        }
        val uri = Uri.parse(
            "https://wa.me/" + License.WHATSAPP_NUMBER +
                "?text=" + URLEncoder.encode(msg, "UTF-8")
        )
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: Exception) {
            toast(getString(R.string.whatsapp_open_error))
        }
    }

    private fun showActivationDialog() {
        val et = EditText(this)
        et.inputType = InputType.TYPE_CLASS_NUMBER
        et.hint = getString(R.string.activation_hint)

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(48, 20, 48, 0)
        box.addView(et)

        AlertDialog.Builder(this)
            .setTitle(R.string.activation_title)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                if (License.verify(this, et.text.toString())) {
                    Prefs.setLicensed(this)
                    paywallShown = false
                    toast(getString(R.string.activation_success))
                    refresh()
                } else {
                    toast(getString(R.string.activation_wrong))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
