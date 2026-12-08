package com.haris.shield

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * تسجيل التجربة على سيرفر (Cloudflare Worker + KV) حتى لا يعيد المستخدم
 * تشغيل التجربة بمسح التطبيق وإعادة تنزيله.
 *
 * - المعرّف هو كود الجهاز نفسه من License (مشتق من ANDROID_ID، ثابت عبر
 *   إعادة التثبيت، يتغير فقط بفورمات الجهاز).
 * - السيرفر يحفظ أول مرة رأى فيها الجهاز ولا يغيّرها أبداً؛ التطبيق يحفظ
 *   النتيجة محلياً ويعتمد عليها.
 * - إذا كان رابط السيرفر ما زال نموذجياً (فيه YOUR-SUBDOMAIN) أو لا يوجد
 *   اتصال أو فشل السيرفر لأي سبب، يعود التطبيق بصمت إلى منطق التجربة
 *   المحلي الموجود أصلاً — لا يتوقف التطبيق أبداً بسبب السيرفر.
 * - لا مكتبات جديدة: HttpURLConnection فقط.
 */
object TrialServer {

    /**
     * رابط السيرفر بعد النشر — يُستبدل بالرابط الحقيقي بعد `wrangler deploy`
     * (مثال: https://haris-trial.mohamedsamir.workers.dev).
     * طالما بقي فيه YOUR-SUBDOMAIN فحص السيرفر متوقف تماماً.
     */
    const val WORKER_URL = "https://haris-trial.mohamedsamersamir.workers.dev"

    private const val CONNECT_TIMEOUT_MS = 5000
    private const val READ_TIMEOUT_MS = 5000

    fun isConfigured(): Boolean = !WORKER_URL.contains("YOUR-SUBDOMAIN")

    /**
     * يسجّل الجهاز على السيرفر في خيط خلفي ويحفظ النتيجة في Prefs.
     * الاستدعاء onDone يعمل على خيط الواجهة (true إذا وصل رد صالح من السيرفر).
     */
    fun checkTrialAsync(c: Context, deviceCode: String, onDone: (Boolean) -> Unit) {
        val appContext = c.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        Thread {
            var ok = false
            try {
                if (isConfigured()) {
                    val result = postRegister(deviceCode)
                    if (result != null) {
                        Prefs.setServerTrial(appContext, result.firstSeenMs, result.status)
                        ok = true
                    }
                }
            } catch (e: Exception) {
                // أي فشل (لا يوجد إنترنت، السيرفر لا يرد، رد غير مفهوم)
                // يعني ببساطة: نكمل بالتجربة المحلية. لا نرمي استثناء أبداً.
                ok = false
            }
            mainHandler.post { onDone(ok) }
        }.start()
    }

    private data class RegisterResult(val firstSeenMs: Long, val status: String)

    data class StatusResult(
        val graceUntilMs: Long?,
        val claimStatus: String?,
        val activationCode: String?,
    )

    data class ClaimResult(val status: String, val graceUntilMs: Long?)

    @Volatile
    private var statusCheckInFlight = false

    /**
     * يجلب حالة الطلب/التفعيل المؤقت من السيرفر (GET /status) ويحفظها في Prefs.
     * الاستدعاء onDone يعمل على خيط الواجهة (null إذا فشل الطلب).
     * لا يرمي استثناء أبداً، ولا يمسح أي حالة محفوظة عند الفشل.
     */
    fun checkStatusAsync(c: Context, deviceCode: String, onDone: (StatusResult?) -> Unit) {
        val appContext = c.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        if (statusCheckInFlight) {
            mainHandler.post { onDone(null) }
            return
        }
        statusCheckInFlight = true
        Thread {
            var result: StatusResult? = null
            try {
                if (isConfigured()) {
                    Prefs.stampServerStatusChecked(appContext)
                    result = getStatus(deviceCode)
                    if (result != null) {
                        Prefs.setServerClaim(
                            appContext,
                            result.graceUntilMs,
                            result.claimStatus,
                            result.activationCode,
                        )
                    }
                }
            } catch (e: Exception) {
                result = null
            } finally {
                statusCheckInFlight = false
            }
            val done = result
            mainHandler.post { onDone(done) }
        }.start()
    }

    private fun getStatus(deviceCode: String): StatusResult? {
        val url = URL(
            WORKER_URL.trimEnd('/') + "/status?deviceId=" +
                java.net.URLEncoder.encode(deviceCode, "UTF-8")
        )
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(body)
            val graceRaw = json.optLong("graceUntilMs", -1L)
            val claimStatus = json.optString("claimStatus", "").ifEmpty { null }
            val activationCode = json.optString("activationCode", "").ifEmpty { null }
            return StatusResult(
                graceUntilMs = if (graceRaw > 0L) graceRaw else null,
                claimStatus = claimStatus,
                activationCode = activationCode,
            )
        } finally {
            conn.disconnect()
        }
    }

    /**
     * يسجّل أن المستخدم أرسل الدفع (POST /claim) فيمنح السيرفر تفعيلاً
     * مؤقتاً 24 ساعة. الاستدعاء onDone يعمل على خيط الواجهة
     * (null إذا فشل الطلب — لا يغيّر أي حالة محلية عند الفشل).
     */
    fun claimAsync(c: Context, deviceCode: String, method: String, onDone: (ClaimResult?) -> Unit) {
        val appContext = c.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        Thread {
            var result: ClaimResult? = null
            try {
                if (isConfigured()) {
                    result = postClaim(deviceCode, method)
                    if (result != null) {
                        Prefs.setServerClaim(
                            appContext,
                            result.graceUntilMs,
                            result.status,
                            Prefs.serverActivationCode(appContext).ifEmpty { null },
                        )
                    }
                }
            } catch (e: Exception) {
                result = null
            }
            val done = result
            mainHandler.post { onDone(done) }
        }.start()
    }

    private fun postClaim(deviceCode: String, method: String): ClaimResult? {
        val url = URL(WORKER_URL.trimEnd('/') + "/claim")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                w.write(
                    JSONObject()
                        .put("deviceId", deviceCode)
                        .put("method", method)
                        .toString()
                )
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(body)
            val status = json.optString("status", "")
            if (status != "pending" && status != "approved") return null
            val graceRaw = json.optLong("graceUntilMs", -1L)
            return ClaimResult(
                status = status,
                graceUntilMs = if (graceRaw > 0L) graceRaw else null,
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun postRegister(deviceCode: String): RegisterResult? {
        val url = URL(WORKER_URL.trimEnd('/') + "/register")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                w.write(JSONObject().put("deviceId", deviceCode).toString())
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(body)
            val firstSeenMs = json.optLong("firstSeenMs", 0L)
            val status = json.optString("status", "")
            if (firstSeenMs <= 0L || (status != "trial" && status != "expired")) return null
            return RegisterResult(firstSeenMs, status)
        } finally {
            conn.disconnect()
        }
    }
}
