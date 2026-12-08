package com.haris.shield

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * لغة التطبيق (v2.4): نسخة واحدة بلغتين.
 * - عند أول تشغيل تُكتشف لغة الهاتف تلقائياً: عربي -> واجهة عربية،
 *   وأي لغة أخرى -> واجهة إنجليزية.
 * - يمكن للمستخدم تغيير اللغة يدوياً من الشاشة الرئيسية؛ يُحفظ الاختيار
 *   في Prefs ويُطبّق فوراً (اتجاه الواجهة ينعكس معه RTL/LTR).
 * - النصوص في res/values (إنجليزي، الافتراضي) و res/values-ar (عربي)،
 *   ويُغلّف سياق النشاط والخدمة باللغة المختارة حتى تعمل كل النصوص
 *   والإشعارات بنفس اللغة دون أي مكتبات خارجية.
 */
object Lang {

    const val AR = "ar"
    const val EN = "en"

    /** اللغة الحالية: اختيار المستخدم المحفوظ، أو لغة الهاتف عند أول تشغيل. */
    fun current(c: Context): String {
        Prefs.getLanguage(c)?.let { return it }
        return if (Locale.getDefault().language == AR) AR else EN
    }

    fun isArabic(c: Context): Boolean = current(c) == AR

    /** يغلّف السياق باللغة المختارة (يُستدعى من attachBaseContext). */
    fun wrap(base: Context): Context {
        val locale = Locale(current(base))
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }
}
