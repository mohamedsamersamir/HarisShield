package com.haris.shield

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build

/** يشغّل الحماية تلقائياً بعد إعادة تشغيل الجهاز أو تحديث التطبيق (إذا كانت مفعّلة). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        if (!Prefs.isEnabled(context)) return
        try {
            if (VpnService.prepare(context) == null) {
                val svcIntent = Intent(context, DnsVpnService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
            }
        } catch (e: Exception) {
            // إذا منع النظام التشغيل في الخلفية، يفعّل المستخدم Always-on VPN
        }
    }
}
