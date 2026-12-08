package com.haris.shield

import android.content.Context
import android.provider.Settings
import java.security.MessageDigest
import java.util.Locale

/**
 * الترخيص والتفعيل دون سيرفر:
 * - تجربة مجانية 3 أيام من أول تشغيل، ثم شراء لمرة واحدة يفتح التطبيق للأبد
 *   (399 جنيه في الواجهة العربية، و $9.99 في الواجهة الإنجليزية — v2.4).
 * - كود الجهاز مشتق من ANDROID_ID، وكود التفعيل مشتق من كود الجهاز + سرّ مدمج في التطبيق.
 * - أداة توليد كود التفعيل للمطور موجودة خارج الريبو (activation-generator.html)
 *   وتستخدم نفس السرّ ونفس الخوارزمية — أي تغيير هنا لازم يتطابق معها.
 *
 * ملاحظة أمان: هذا ليس حماية مصرفية؛ من يفكّ الـ APK يستطيع استخراج السرّ.
 * مناسب لحجم التطبيق الحالي، وليس بديلاً عن سيرفر تراخيص لو كبر المشروع.
 */
object License {

    // السرّ مقسّم لثلاثة أجزاء حتى لا يظهر كسلسلة واحدة واضحة في الكود.
    private const val SECRET_A = "qx810UGx"
    private const val SECRET_B = "C0hMhH9d"
    private const val SECRET_C = "2lXFEMp"

    private val SECRET: String get() = SECRET_A + SECRET_B + SECRET_C

    /**
     * طرق الدفع — لإضافة وسيلة جديدة في المستقبل أضف عنصراً هنا فقط.
     * code هو ما يُرسل للسيرفر مع طلب الدفع (POST /claim) حتى يعرف البائع
     * طريقة الدفع والمبلغ المتوقع في صفحة المراجعة؛ الاسم المعروض يأتي من
     * ملفات النصوص حسب لغة الواجهة.
     * - الواجهة العربية: إنستاباي + محفظة وي (399 جنيه).
     * - الواجهة الإنجليزية: محفظة وي فقط (إنستاباي لا يعمل من الخارج)،
     *   $9.99 تُرسل من الخارج (MoneyGram / Western Union / Remitly)
     *   وتصل المحفظة بالجنيه المصري.
     */
    data class PaymentMethod(val code: String, val number: String)

    val PAYMENT_METHODS_AR: List<PaymentMethod> = listOf(
        PaymentMethod("instapay", "01289131105"),
        PaymentMethod("we_wallet", "01554167100")
    )

    val PAYMENT_METHODS_EN: List<PaymentMethod> = listOf(
        PaymentMethod("we_wallet_intl", "01554167100")
    )

    fun paymentMethods(arabic: Boolean): List<PaymentMethod> =
        if (arabic) PAYMENT_METHODS_AR else PAYMENT_METHODS_EN

    const val PRICE_AR = "399 جنيه"
    const val PRICE_EN = "$9.99"
    const val WHATSAPP_NUMBER = "201289131105"

    /** كود الجهاز: أول 8 حروف (hex) من SHA-256 لمعرّف الجهاز، بصيغة ABCD-1234. */
    fun deviceCode(c: Context): String {
        val androidId = Settings.Secure.getString(
            c.applicationContext.contentResolver,
            Settings.Secure.ANDROID_ID
        ) ?: "unknown-device"
        val hex = sha256Hex(androidId).substring(0, 8).uppercase(Locale.US)
        return hex.substring(0, 4) + "-" + hex.substring(4, 8)
    }

    /** توحيد صيغة كود الجهاز قبل الحساب: إزالة الشرطة والمسافات وتحويله لكبير. */
    fun normalizeDeviceCode(code: String): String =
        code.replace("-", "").replace(" ", "").uppercase(Locale.US)

    /** كود التفعيل: 6 أرقام من أول 4 بايتات من SHA-256(السرّ + كود الجهاز). */
    fun expectedActivationCode(deviceCodeRaw: String): String {
        val code = normalizeDeviceCode(deviceCodeRaw)
        val digest = sha256(SECRET + code)
        val value = ((digest[0].toLong() and 0xFF) shl 24) or
            ((digest[1].toLong() and 0xFF) shl 16) or
            ((digest[2].toLong() and 0xFF) shl 8) or
            (digest[3].toLong() and 0xFF)
        return String.format(Locale.US, "%06d", value % 1_000_000L)
    }

    /** التحقق من كود تفعيل أدخله المشتري. */
    fun verify(c: Context, enteredCode: String): Boolean {
        val entered = enteredCode.trim()
        if (entered.length != 6 || !entered.all { it.isDigit() }) return false
        return entered == expectedActivationCode(deviceCode(c))
    }

    private fun sha256(input: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))

    private fun sha256Hex(input: String): String {
        val sb = StringBuilder()
        for (b in sha256(input)) sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }
}
