package com.haris.shield

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * خدمة VPN محلية تلتقط استعلامات DNS فقط (IPv4 و IPv6) دون تمرير باقي حركة الإنترنت.
 * - تعمل كخدمة أمامية (Foreground Service) متوافقة مع Android 8 إلى Android 15.
 * - القائمة المسموحة دائماً تمر عبر DNS غير مفلتر حتى تعمل فعلياً إذا حجب الفلتر موقعاً سليماً.
 * - باقي الاستعلامات تُفحص محلياً ثم تمر حصراً عبر سيرفرات DNS العائلية الآمنة.
 */
class DnsVpnService : VpnService() {

    companion object {
        const val ACTION_STOP = "com.haris.shield.ACTION_STOP"

        private const val NOTIF_CHANNEL_ID = "haris_shield_status"
        private const val NOTIF_ID = 1001

        private const val VPN_ADDRESS_V4 = "10.111.222.1"
        private const val VPN_DNS_V4 = "10.111.222.2"
        private const val VPN_ADDRESS_V6 = "fd00:1:fd00:1:fd00:1:fd00:1"
        private const val VPN_DNS_V6 = "fd00:1:fd00:1:fd00:1:fd00:2"

        // وضع الأطفال الصارم: CleanBrowsing Family + AdGuard Family (إباحي + SafeSearch + بروكسي)
        private val UPSTREAMS_STRICT = listOf(
            "185.228.168.168",
            "185.228.169.168",
            "94.140.14.15",
            "94.140.15.16"
        )

        // الوضع القياسي: CleanBrowsing Adult + Cloudflare Families (محتوى إباحي فقط)
        private val UPSTREAMS_STANDARD = listOf(
            "185.228.168.10",
            "185.228.169.11",
            "1.1.1.3",
            "1.0.0.3"
        )

        // يُستخدم حصراً للدومينات التي أضافها الأب/الأم يدوياً في قائمة "المسموحة دائماً"
        private val UPSTREAMS_ALLOWLIST = listOf("1.1.1.1", "8.8.8.8")

        @Volatile
        var isRunning: Boolean = false
    }

    @Volatile
    private var running = false
    private var tun: ParcelFileDescriptor? = null
    private var worker: Thread? = null
    private var pool: ExecutorService? = null
    private val writeLock = Any()

    @Volatile
    private var lastNotifUpdateMs: Long = 0L

    override fun attachBaseContext(newBase: Context) {
        // نفس لغة الواجهة حتى يظهر الإشعار واسم جلسة الـ VPN بها
        super.attachBaseContext(Lang.wrap(newBase))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // لا تشغيل للحماية بعد انتهاء التجربة دون شراء (يشمل إعادة تشغيل النظام)
        Prefs.ensureTrialStarted(this)
        if (!Prefs.isAccessAllowed(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        startForegroundSafe(buildNotification())
        startVpn()
        return START_STICKY
    }

    override fun onRevoke() {
        shutdown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = getString(R.string.notif_channel_desc)
            channel.setShowBadge(false)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val today = Prefs.todayBlockedCount(this)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIF_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text, today))
            .setSmallIcon(R.drawable.ic_shield_notif)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundSafe(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            // في حال حدوث استثناء نادر من النظام لا نوقف التطبيق
        }
    }

    private fun updateNotificationThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastNotifUpdateMs < 5_000L) return
        lastNotifUpdateMs = now
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification())
        } catch (e: Exception) {
            // تجاهل إذا كانت صلاحية الإشعارات غير ممنوحة
        }
    }

    @Synchronized
    private fun startVpn() {
        if (running) return
        val fd: ParcelFileDescriptor? = try {
            val b = Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(1500)
                .addAddress(VPN_ADDRESS_V4, 24)
                .addDnsServer(VPN_DNS_V4)
                .addRoute(VPN_DNS_V4, 32)
                .setBlocking(true)

            // دعم IPv6 لمنع تخطي الحماية على شبكات الموبايل والراوترات الحديثة
            try {
                b.addAddress(VPN_ADDRESS_V6, 128)
                b.addDnsServer(VPN_DNS_V6)
                b.addRoute(VPN_DNS_V6, 128)
            } catch (e: Exception) {
                // بعض الأجهزة القديمة لا تدعم IPv6 على TUN
            }

            // استثناء تطبيق حارس نفسه من الـ VPN لمنع أي حلقة مفرغة
            try {
                b.addDisallowedApplication(packageName)
            } catch (e: Exception) {
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                b.setMetered(false)
            }

            b.establish()
        } catch (e: Exception) {
            null
        }

        if (fd == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        tun = fd
        running = true
        isRunning = true
        pool = Executors.newFixedThreadPool(12)
        val t = Thread({ runLoop(fd) }, "haris-vpn")
        worker = t
        t.start()
    }

    @Synchronized
    private fun shutdown() {
        running = false
        isRunning = false
        try {
            tun?.close()
        } catch (e: Exception) {
        }
        tun = null
        pool?.shutdownNow()
        pool = null
        worker?.interrupt()
        worker = null
    }

    private fun runLoop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val buf = ByteArray(32767)
        try {
            while (running) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) {
                    Thread.sleep(10)
                    continue
                }
                val pkt = buf.copyOf(n)
                val p = pool ?: break
                try {
                    p.execute { handlePacket(pkt, output) }
                } catch (e: RejectedExecutionException) {
                    break
                }
            }
        } catch (e: Exception) {
            // الإغلاق الطبيعي عند إيقاف الخدمة
        } finally {
            if (running) {
                shutdown()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun handlePacket(pkt: ByteArray, out: FileOutputStream) {
        if (!running) return
        try {
            val incoming = DnsUtil.extractUdpDnsPacket(pkt, pkt.size) ?: return
            val dns = incoming.dnsPayload
            val q = DnsUtil.parseQuestion(dns, dns.size)

            var response: ByteArray? = null
            var useAllowlistUpstream = false

            if (q != null) {
                val verdict = Blocklist.evaluate(
                    domainRaw = q.name,
                    custom = Prefs.getBlockList(this),
                    allowed = Prefs.getAllowList(this),
                    blockBypass = Prefs.isBypassBlockEnabled(this)
                )
                when {
                    Blocklist.isBlockedVerdict(verdict) -> {
                        Prefs.recordBlocked(this, q.name)
                        updateNotificationThrottled()
                        response = DnsUtil.buildNxdomain(dns, q.end)
                    }
                    verdict == Blocklist.Verdict.ALLOWED_BY_LIST -> {
                        useAllowlistUpstream = true
                    }
                }
            }

            if (response == null) {
                val upstreams = when {
                    useAllowlistUpstream -> UPSTREAMS_ALLOWLIST
                    Prefs.getProtectionMode(this) == Prefs.MODE_STANDARD -> UPSTREAMS_STANDARD
                    else -> UPSTREAMS_STRICT
                }
                response = forward(dns, upstreams)
            }
            if (response == null || !running) return

            val reply = DnsUtil.buildReplyPacket(incoming, response)
            synchronized(writeLock) {
                if (running) {
                    out.write(reply)
                }
            }
        } catch (e: Exception) {
            // تجاهل أي حزمة تالفة أو مقطوعة أثناء الإغلاق
        }
    }

    private fun forward(query: ByteArray, upstreams: List<String>): ByteArray? {
        if (query.size < 2) return null
        for (host in upstreams) {
            if (!running) return null
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                if (!protect(sock)) continue
                sock.soTimeout = 2500
                val addr = InetAddress.getByName(host)
                sock.send(DatagramPacket(query, query.size, addr, 53))
                val rb = ByteArray(4096)
                val rp = DatagramPacket(rb, rb.size)
                sock.receive(rp)
                // التحقق من تطابق معرف المعاملة (DNS Transaction ID)
                if (rp.length >= 2 && rb[0] == query[0] && rb[1] == query[1]) {
                    return rb.copyOf(rp.length)
                }
            } catch (e: Exception) {
                // جرّب السيرفر الاحتياطي التالي
            } finally {
                try {
                    sock?.close()
                } catch (e: Exception) {
                }
            }
        }
        return null
    }
}
