package com.haris.shield

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * إدارة إعدادات التطبيق بشكل آمن وسريع:
 * - تشفير الرقم السري بـ PBKDF2 (10,000 دورة + salt عشوائي) مع قفل ضد التخمين.
 * - كاش سريع في الذاكرة لقوائم الحجب والسماح لعدم إبطاء استعلامات DNS.
 * - إحصائيات يومية وإجمالية وسجل لآخر 100 محاولة محجوبة.
 */
object Prefs {
    private const val FILE = "haris_prefs"
    private const val MAX_LOG = 100
    private const val MAX_PIN_ATTEMPTS = 5
    private const val LOCKOUT_MS = 60_000L
    private const val PBKDF2_ITERATIONS = 10_000

    const val MODE_STRICT = "strict"
    const val MODE_STANDARD = "standard"

    private val lock = Any()

    @Volatile
    private var cachedBlockList: List<String>? = null

    @Volatile
    private var cachedAllowList: List<String>? = null

    private fun sp(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ---------- الرقم السري وحماية التخمين ----------

    fun hasPin(c: Context): Boolean = sp(c).getString("pin_hash", null) != null

    fun setPin(c: Context, pin: String) {
        val saltBytes = ByteArray(16)
        SecureRandom().nextBytes(saltBytes)
        val salt = toHex(saltBytes)
        val algo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            "PBKDF2WithHmacSHA256"
        } else {
            "PBKDF2WithHmacSHA1"
        }
        val hashed = hashPbkdf2(algo, saltBytes, pin)
        sp(c).edit()
            .putString("pin_salt", salt)
            .putString("pin_hash", hashed)
            .putString("pin_algo", algo)
            .putInt("pin_fails", 0)
            .putLong("pin_lock_until", 0L)
            .apply()
    }

    /** يرجع عدد الثواني المتبقية للقفل المؤقت (0 إذا لم يكن مقفولاً). */
    fun pinLockRemainingSeconds(c: Context): Long {
        val until = sp(c).getLong("pin_lock_until", 0L)
        val diff = until - System.currentTimeMillis()
        return if (diff > 0L) (diff + 999L) / 1000L else 0L
    }

    /** يرجع عدد المحاولات المتبقية قبل القفل المؤقت. */
    fun pinRemainingAttempts(c: Context): Int {
        val fails = sp(c).getInt("pin_fails", 0)
        return (MAX_PIN_ATTEMPTS - fails).coerceAtLeast(0)
    }

    fun checkPin(c: Context, pin: String): Boolean {
        if (pinLockRemainingSeconds(c) > 0L) return false
        val s = sp(c)
        val salt = s.getString("pin_salt", null) ?: return false
        val stored = s.getString("pin_hash", null) ?: return false
        val algo = s.getString("pin_algo", "SHA-256") ?: "SHA-256"

        val candidate = if (algo == "SHA-256") {
            hashLegacySha256(salt, pin)
        } else {
            hashPbkdf2(algo, fromHex(salt), pin)
        }

        val ok = MessageDigest.isEqual(
            stored.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8)
        )
        if (ok) {
            s.edit().putInt("pin_fails", 0).putLong("pin_lock_until", 0L).apply()
            // ترقية تلقائية للتشفير القديم إن وجد
            if (algo == "SHA-256") {
                setPin(c, pin)
            }
        } else {
            val fails = s.getInt("pin_fails", 0) + 1
            val editor = s.edit()
            if (fails >= MAX_PIN_ATTEMPTS) {
                editor.putInt("pin_fails", 0)
                    .putLong("pin_lock_until", System.currentTimeMillis() + LOCKOUT_MS)
            } else {
                editor.putInt("pin_fails", fails)
            }
            editor.apply()
        }
        return ok
    }

    private fun hashPbkdf2(algo: String, salt: ByteArray, pin: String): String {
        return try {
            val spec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
            val skf = SecretKeyFactory.getInstance(algo)
            toHex(skf.generateSecret(spec).encoded)
        } catch (e: Exception) {
            hashLegacySha256(toHex(salt), pin)
        }
    }

    private fun hashLegacySha256(salt: String, pin: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return toHex(md.digest((salt + pin).toByteArray(Charsets.UTF_8)))
    }

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun fromHex(hex: String): ByteArray {
        val len = hex.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    // ---------- حالة التشغيل وإعدادات الحماية ----------

    fun isEnabled(c: Context): Boolean = sp(c).getBoolean("enabled", false)

    fun setEnabled(c: Context, value: Boolean) {
        sp(c).edit().putBoolean("enabled", value).apply()
    }

    // ---------- التجربة المجانية والترخيص ----------

    /** مدة التجربة المجانية: 3 أيام من أول تشغيل. */
    const val TRIAL_MS = 72L * 60L * 60L * 1000L

    /** يسجّل بداية التجربة عند أول تشغيل إذا لم تكن مسجلة. */
    fun ensureTrialStarted(c: Context) {
        val s = sp(c)
        if (!s.contains("trial_start_ms")) {
            s.edit().putLong("trial_start_ms", System.currentTimeMillis()).apply()
        }
    }

    fun trialStartMs(c: Context): Long = sp(c).getLong("trial_start_ms", 0L)

    /** هل تم شراء النسخة الكاملة وتفعيلها؟ */
    fun isLicensed(c: Context): Boolean = sp(c).getBoolean("license_unlocked", false)

    fun setLicensed(c: Context) {
        sp(c).edit().putBoolean("license_unlocked", true).apply()
    }

    /** هل التجربة ما زالت سارية؟ (النسخة المشتراة لا تنتهي أبداً)
     *  إذا كان السيرفر معروفاً فحكمه هو الحاكم: من انتهت تجربته على السيرفر
     *  تنتهي ولو كان العدّ المحلي ما زال سارياً (لمنع إعادة التثبيت). */
    fun isTrialActive(c: Context): Boolean {
        if (isLicensed(c)) return true
        serverTrialActive(c)?.let { return it }
        val start = trialStartMs(c)
        if (start == 0L) return true // لم يبدأ العد بعد
        return System.currentTimeMillis() - start < TRIAL_MS
    }

    // ---------- تسجيل التجربة على السيرفر ----------

    /** أول مرة رأى السيرفر فيها هذا الجهاز (0 إذا لم يصلنا رد من السيرفر بعد). */
    fun serverFirstSeenMs(c: Context): Long = sp(c).getLong("server_first_seen_ms", 0L)

    /** آخر مرة نجح فيها الاتصال بالسيرفر. */
    fun serverCheckedAtMs(c: Context): Long = sp(c).getLong("server_checked_at", 0L)

    /** يحفظ نتيجة السيرفر. يُستدعى فقط عند وصول رد صالح — الفشل لا يمسح شيئاً. */
    fun setServerTrial(c: Context, firstSeenMs: Long, status: String) {
        sp(c).edit()
            .putLong("server_first_seen_ms", firstSeenMs)
            .putString("server_status", status)
            .putLong("server_checked_at", System.currentTimeMillis())
            .apply()
    }

    /** هل يستحق الاتصال بالسيرفر الآن؟ (مرة كل ساعة كحد أقصى لتقليل الطلبات) */
    fun shouldCheckServer(c: Context): Boolean {
        if (!TrialServer.isConfigured()) return false
        if (isLicensed(c)) return false
        val last = serverCheckedAtMs(c)
        return last == 0L || System.currentTimeMillis() - last > 3_600_000L
    }

    /** حالة التجربة حسب السيرفر فقط: true سارية، false منتهية، null لا نعرف بعد. */
    fun serverTrialActive(c: Context): Boolean? {
        val firstSeen = serverFirstSeenMs(c)
        if (firstSeen == 0L) return null
        return System.currentTimeMillis() - firstSeen < TRIAL_MS
    }

    // ---------- التفعيل المؤقت بعد الدفع (v2.3: إنستاباي / محفظة) ----------

    /** نهاية فترة التفعيل المؤقت (24 ساعة من السيرفر)، أو 0 إذا لا يوجد. */
    fun serverGraceUntilMs(c: Context): Long = sp(c).getLong("server_grace_until_ms", 0L)

    /** حالة طلب الدفع على السيرفر: pending / approved / rejected / "" (لا يوجد). */
    fun serverClaimStatus(c: Context): String = sp(c).getString("server_claim_status", "") ?: ""

    /** كود التفعيل الواصل من السيرفر بعد الموافقة ("" إذا لا يوجد). */
    fun serverActivationCode(c: Context): String = sp(c).getString("server_activation_code", "") ?: ""

    /** آخر مرة نجح فيها جلب حالة الطلب من السيرفر. */
    fun serverStatusCheckedAtMs(c: Context): Long = sp(c).getLong("server_status_checked_at", 0L)

    /** يحفظ نتيجة /status. يُستدعى فقط عند وصول رد صالح — الفشل لا يمسح شيئاً. */
    fun setServerClaim(c: Context, graceUntilMs: Long?, claimStatus: String?, activationCode: String?) {
        sp(c).edit()
            .putLong("server_grace_until_ms", graceUntilMs ?: 0L)
            .putString("server_claim_status", claimStatus ?: "")
            .putString("server_activation_code", activationCode ?: "")
            .putLong("server_status_checked_at", System.currentTimeMillis())
            .apply()
    }

    /** هل التفعيل المؤقت سارٍ الآن؟ */
    fun isGraceActive(c: Context): Boolean {
        if (isLicensed(c)) return false
        val until = serverGraceUntilMs(c)
        return until > 0L && System.currentTimeMillis() < until
    }

    /** يسجّل وقت محاولة جلب الحالة (حتى عند الفشل) حتى لا تتكرر المحاولة
     *  كل ثانيتين أثناء انقطاع الإنترنت. */
    fun stampServerStatusChecked(c: Context) {
        sp(c).edit().putLong("server_status_checked_at", System.currentTimeMillis()).apply()
    }

    /** هل يستحق جلب حالة الطلب من السيرفر الآن؟ (طلب معلّق + مرة كل دقيقة) */
    fun shouldCheckClaimStatus(c: Context): Boolean {
        if (!TrialServer.isConfigured()) return false
        if (isLicensed(c)) return false
        if (serverClaimStatus(c) != "pending") return false
        return System.currentTimeMillis() - serverStatusCheckedAtMs(c) > 60_000L
    }

    /** هل يحق للتطبيق تشغيل الحماية الآن؟ */
    fun isAccessAllowed(c: Context): Boolean = isLicensed(c) || isTrialActive(c) || isGraceActive(c)

    /** الأيام الكاملة المتبقية في التجربة (0 إذا انتهت أو بقي أقل من يوم).
     *  إذا كان السيرفر معروفاً فالعدّ منه، وإلا من العدّ المحلي. */
    fun trialDaysRemaining(c: Context): Int {
        if (isLicensed(c)) return -1
        val start = serverFirstSeenMs(c).takeIf { it != 0L } ?: trialStartMs(c)
        if (start == 0L) return 3
        val left = TRIAL_MS - (System.currentTimeMillis() - start)
        if (left <= 0L) return 0
        return ((left + 86_399_999L) / 86_400_000L).toInt().coerceAtMost(3)
    }

    fun getProtectionMode(c: Context): String =
        sp(c).getString("protection_mode", MODE_STRICT) ?: MODE_STRICT

    fun setProtectionMode(c: Context, mode: String) {
        sp(c).edit().putString("protection_mode", mode).apply()
    }

    // ---------- لغة الواجهة (v2.4: عربي / إنجليزي) ----------

    /** لغة الواجهة التي اختارها المستخدم يدوياً ("ar" / "en")،
     *  أو null إذا لم يختر بعد (تُكتشف من لغة الهاتف). */
    fun getLanguage(c: Context): String? = sp(c).getString("app_language", null)

    fun setLanguage(c: Context, lang: String) {
        sp(c).edit().putString("app_language", lang).apply()
    }

    fun isBypassBlockEnabled(c: Context): Boolean =
        sp(c).getBoolean("bypass_block", true)

    fun setBypassBlockEnabled(c: Context, enabled: Boolean) {
        sp(c).edit().putBoolean("bypass_block", enabled).apply()
    }

    // ---------- القوائم (مع كاش سريع في الذاكرة) ----------

    fun getBlockText(c: Context): String = sp(c).getString("block_list", "") ?: ""

    fun getAllowText(c: Context): String = sp(c).getString("allow_list", "") ?: ""

    fun setBlockText(c: Context, text: String) {
        val parsed = Blocklist.parseEntries(text)
        synchronized(lock) {
            cachedBlockList = parsed
            sp(c).edit().putString("block_list", parsed.joinToString("\n")).apply()
        }
    }

    fun setAllowText(c: Context, text: String) {
        val parsed = Blocklist.parseEntries(text)
        synchronized(lock) {
            cachedAllowList = parsed
            sp(c).edit().putString("allow_list", parsed.joinToString("\n")).apply()
        }
    }

    fun addAllowedDomain(c: Context, domain: String) {
        val norm = Blocklist.normalize(domain)
        if (norm.isEmpty()) return
        synchronized(lock) {
            val current = getAllowList(c).toMutableList()
            if (!current.contains(norm)) {
                current.add(norm)
                cachedAllowList = current.toList()
                sp(c).edit().putString("allow_list", current.joinToString("\n")).apply()
            }
        }
    }

    fun getBlockList(c: Context): List<String> {
        cachedBlockList?.let { return it }
        synchronized(lock) {
            val parsed = Blocklist.parseEntries(getBlockText(c))
            cachedBlockList = parsed
            return parsed
        }
    }

    fun getAllowList(c: Context): List<String> {
        cachedAllowList?.let { return it }
        synchronized(lock) {
            val parsed = Blocklist.parseEntries(getAllowText(c))
            cachedAllowList = parsed
            return parsed
        }
    }

    // ---------- الإحصائيات والسجل ----------

    private fun todayKey(): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    fun blockedCount(c: Context): Long = sp(c).getLong("blocked_count", 0L)

    fun todayBlockedCount(c: Context): Long {
        val s = sp(c)
        val savedDay = s.getString("today_date", "")
        return if (savedDay == todayKey()) s.getLong("today_count", 0L) else 0L
    }

    fun recordBlocked(c: Context, domain: String) {
        synchronized(lock) {
            val s = sp(c)
            val now = System.currentTimeMillis()
            val old = s.getString("log", "") ?: ""
            val lines = if (old.isEmpty()) mutableListOf() else old.split("\n").toMutableList()

            // تجاهل التكرار السريع لنفس الموقع خلال دقيقة واحدة
            for (i in 0 until minOf(lines.size, 5)) {
                val parts = lines[i].split("|", limit = 2)
                if (parts.size == 2) {
                    val lastTime = parts[0].toLongOrNull() ?: 0L
                    if (parts[1] == domain && now - lastTime < 60_000L) return
                }
            }

            lines.add(0, "$now|$domain")
            while (lines.size > MAX_LOG) {
                lines.removeAt(lines.size - 1)
            }

            val today = todayKey()
            val savedDay = s.getString("today_date", "")
            val newTodayCount = if (savedDay == today) s.getLong("today_count", 0L) + 1L else 1L

            s.edit()
                .putLong("blocked_count", s.getLong("blocked_count", 0L) + 1L)
                .putString("today_date", today)
                .putLong("today_count", newTodayCount)
                .putString("log", lines.joinToString("\n"))
                .apply()
        }
    }

    fun getLog(c: Context): List<Pair<Long, String>> {
        val raw = sp(c).getString("log", "") ?: ""
        if (raw.isEmpty()) return emptyList()
        val result = ArrayList<Pair<Long, String>>()
        for (line in raw.split("\n")) {
            val parts = line.split("|", limit = 2)
            if (parts.size == 2) {
                val t = parts[0].toLongOrNull()
                if (t != null) result.add(Pair(t, parts[1]))
            }
        }
        return result
    }

    fun clearLog(c: Context) {
        synchronized(lock) {
            sp(c).edit().putString("log", "").apply()
        }
    }
}
