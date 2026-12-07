package com.haris.shield

/**
 * محرك التصفية المحلي لتطبيق حارس.
 * الترتيب:
 * 1) القائمة المسموحة دائماً (تتجاوز الفلتر المحلي وفلتر DNS الخارجي).
 * 2) قائمة الحجب الإضافية.
 * 3) الكلمات والدومينات الإباحية (مع تجنب الأخطاء مع الكلمات السليمة).
 * 4) حماية منع تخطي الـ DNS (مواقع DoH والبروكسي) عند تفعيلها.
 * 5) الباقي يمر عبر سيرفرات DNS الآمنة.
 */
object Blocklist {

    enum class Verdict {
        ALLOWED_BY_LIST,
        BLOCKED_CUSTOM,
        BLOCKED_ADULT,
        BLOCKED_BYPASS,
        PASS_TO_UPSTREAM
    }

    // كلمات تظهر داخل اسم الدومين (محددة بدقة لتجنب حجب مواقع سليمة)
    private val ADULT_SUBSTRINGS = listOf(
        "porn", "pornhub", "xvideos", "xnxx", "xhamster", "redtube", "youporn",
        "spankbang", "eporner", "tnaflix", "tube8", "beeg", "xnxx2",
        "hentai", "brazzers", "bangbros", "naughtyamerica", "realitykings",
        "onlyfans", "fansly", "chaturbate", "stripchat", "bongacams",
        "cam4", "camsoda", "myfreecams", "livejasmin", "camgirl",
        "nsfw", "rule34", "e621", "nhentai", "hanime", "javhd", "javmost"
    )

    // كلمات تُطابق فقط إذا كانت جزءاً مستقلاً بين نقطتين أو شرطتين (لتجنب حجب essex أو sussex)
    private val ADULT_TOKENS = setOf(
        "xxx", "sex", "sexy", "sexcam", "sexcams", "nude", "nudes", "naked",
        "milf", "erotic", "erotica", "escort", "escorts", "fetish", "bdsm",
        "adult", "boobs", "tits", "pussy", "cock", "dick", "fuck", "fucking",
        "blowjob", "handjob", "shemale", "camsex", "sexchat", "sxyprn"
    )

    // دومينات تخطي DNS (DoH) ومواقع البروكسي المفتوحة لمنع الالتفاف حول الحماية
    private val BYPASS_DOMAINS = listOf(
        "use-application-dns.net",
        "mask.icloud.com",
        "mask-h2.icloud.com",
        "dns.google",
        "dns.google.com",
        "cloudflare-dns.com",
        "mozilla.cloudflare-dns.com",
        "doh.opendns.com",
        "dns.quad9.net",
        "dns.nextdns.io",
        "dns.adguard.com",
        "dns.adguard-dns.com",
        "doh.cleanbrowsing.org",
        "croxyproxy.com",
        "croxyproxy.rocks",
        "proxysite.com",
        "blockaway.net",
        "plainproxies.com",
        "kproxy.com",
        "hide.me",
        "hidester.com",
        "anonymouse.org",
        "hidemyass.com",
        "filterbypass.me",
        "whoer.net",
        "4everproxy.com"
    )

    fun parseEntries(text: String): List<String> {
        val out = ArrayList<String>()
        for (raw in text.split('\n', ',', ' ', '\t', '\r')) {
            val e = normalize(raw)
            if (e.isNotEmpty() && !out.contains(e)) {
                out.add(e)
            }
        }
        return out
    }

    fun normalize(raw: String): String {
        var s = raw.trim().lowercase()
        s = s.removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
        val slash = s.indexOf('/')
        if (slash >= 0) s = s.substring(0, slash)
        val query = s.indexOf('?')
        if (query >= 0) s = s.substring(0, query)
        val colon = s.indexOf(':')
        if (colon >= 0) s = s.substring(0, colon)
        return s.trim('.')
    }

    private fun matchesEntry(domain: String, entry: String): Boolean =
        domain == entry || domain.endsWith(".$entry")

    fun evaluate(
        domainRaw: String,
        custom: List<String>,
        allowed: List<String>,
        blockBypass: Boolean
    ): Verdict {
        val domain = normalize(domainRaw)
        if (domain.isEmpty()) return Verdict.PASS_TO_UPSTREAM

        for (a in allowed) {
            if (matchesEntry(domain, a)) return Verdict.ALLOWED_BY_LIST
        }

        for (b in custom) {
            if (matchesEntry(domain, b)) return Verdict.BLOCKED_CUSTOM
        }

        if (blockBypass) {
            for (bp in BYPASS_DOMAINS) {
                if (matchesEntry(domain, bp)) return Verdict.BLOCKED_BYPASS
            }
        }

        for (k in ADULT_SUBSTRINGS) {
            if (domain.contains(k)) return Verdict.BLOCKED_ADULT
        }

        val tokens = domain.split('.', '-', '_')
        for (t in tokens) {
            if (ADULT_TOKENS.contains(t)) return Verdict.BLOCKED_ADULT
        }

        return Verdict.PASS_TO_UPSTREAM
    }

    fun isBlockedVerdict(v: Verdict): Boolean =
        v == Verdict.BLOCKED_CUSTOM || v == Verdict.BLOCKED_ADULT || v == Verdict.BLOCKED_BYPASS
}
