package com.haris.shield

/**
 * أدوات قراءة وبناء حزم DNS و IPv4/IPv6 + UDP بدقة متوافقة مع RFC 768 و RFC 1035 و RFC 8200.
 */
object DnsUtil {

    class Question(val name: String, val end: Int, val qType: Int)

    class IncomingDnsPacket(
        val isIpv6: Boolean,
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcPort: Int,
        val dstPort: Int,
        val dnsPayload: ByteArray
    )

    /** يستخرج حزمة DNS عبر UDP من حزمة IPv4 أو IPv6 قادمة من واجهة TUN. */
    fun extractUdpDnsPacket(pkt: ByteArray, length: Int): IncomingDnsPacket? {
        if (length < 28) return null
        val version = (pkt[0].toInt() shr 4) and 0x0F
        return when (version) {
            4 -> extractIpv4(pkt, length)
            6 -> extractIpv6(pkt, length)
            else -> null
        }
    }

    private fun extractIpv4(pkt: ByteArray, len: Int): IncomingDnsPacket? {
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl + 8) return null
        if ((pkt[9].toInt() and 0xFF) != 17) return null // UDP only

        val srcPort = readU16(pkt, ihl)
        val dstPort = readU16(pkt, ihl + 2)
        if (dstPort != 53) return null

        val udpLen = readU16(pkt, ihl + 4)
        if (udpLen < 8) return null
        val payloadLen = minOf(udpLen - 8, len - ihl - 8)
        if (payloadLen <= 0) return null

        val srcIp = pkt.copyOfRange(12, 16)
        val dstIp = pkt.copyOfRange(16, 20)
        val dns = pkt.copyOfRange(ihl + 8, ihl + 8 + payloadLen)
        return IncomingDnsPacket(false, srcIp, dstIp, srcPort, dstPort, dns)
    }

    private fun extractIpv6(pkt: ByteArray, len: Int): IncomingDnsPacket? {
        if (len < 48) return null // 40 IPv6 header + 8 UDP header
        val nextHeader = pkt[6].toInt() and 0xFF
        if (nextHeader != 17) return null // UDP directly

        val srcPort = readU16(pkt, 40)
        val dstPort = readU16(pkt, 42)
        if (dstPort != 53) return null

        val udpLen = readU16(pkt, 44)
        if (udpLen < 8) return null
        val payloadLen = minOf(udpLen - 8, len - 48)
        if (payloadLen <= 0) return null

        val srcIp = pkt.copyOfRange(8, 24)
        val dstIp = pkt.copyOfRange(24, 40)
        val dns = pkt.copyOfRange(48, 48 + payloadLen)
        return IncomingDnsPacket(true, srcIp, dstIp, srcPort, dstPort, dns)
    }

    /** يقرأ اسم الدومين ونوع السؤال من أول سؤال في استعلام DNS. */
    fun parseQuestion(dns: ByteArray, len: Int): Question? {
        if (len < 17) return null
        // QR لازم يكون 0 (استعلام)
        if ((dns[2].toInt() and 0x80) != 0) return null
        val qd = readU16(dns, 4)
        if (qd < 1) return null

        var pos = 12
        val sb = StringBuilder()
        while (true) {
            if (pos >= len) return null
            val l = dns[pos].toInt() and 0xFF
            if (l == 0) {
                pos++
                break
            }
            // لا يوجد compression pointers في أول سؤال عادةً
            if ((l and 0xC0) != 0) return null
            if (pos + 1 + l > len) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (i in 1..l) {
                sb.append((dns[pos + i].toInt() and 0xFF).toChar())
            }
            pos += 1 + l
        }
        if (pos + 4 > len) return null
        val qType = readU16(dns, pos)
        return Question(sb.toString().lowercase(), pos + 4, qType)
    }

    /** يبني رد DNS بكود NXDOMAIN (الموقع غير موجود) متوافق مع RFC 1035. */
    fun buildNxdomain(dns: ByteArray, questionEnd: Int): ByteArray {
        val r = dns.copyOf(questionEnd)
        val opcodeAndRd = dns[2].toInt() and 0x79 // يحفظ OPCODE و RD
        r[2] = (0x80 or opcodeAndRd).toByte()     // QR=1
        r[3] = 0x83.toByte()                      // RA=1, RCODE=3 (NXDOMAIN)
        // نضمن أن QDCOUNT=1 ليطابق السؤال الوحيد المنسوخ، ونصفّر باقي العدادات
        r[4] = 0
        r[5] = 1
        for (i in 6..11) {
            r[i] = 0
        }
        return r
    }

    /** يبني حزمة الرد المناسبة (IPv4 أو IPv6) بناءً على نوع الحزمة الأصلية. */
    fun buildReplyPacket(orig: IncomingDnsPacket, dnsResponse: ByteArray): ByteArray {
        return if (orig.isIpv6) {
            buildIpv6UdpPacket(orig.dstIp, orig.srcIp, orig.dstPort, orig.srcPort, dnsResponse)
        } else {
            buildIpv4UdpPacket(orig.dstIp, orig.srcIp, orig.dstPort, orig.srcPort, dnsResponse)
        }
    }

    /** يبني حزمة IPv4 + UDP كاملة مع حساب IP Header Checksum و UDP Checksum. */
    fun buildIpv4UdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLen = 8 + payload.size
        val total = 20 + udpLen
        val p = ByteArray(total)

        // IPv4 Header (20 bytes)
        p[0] = 0x45
        p[1] = 0
        writeU16(p, 2, total)
        p[4] = 0
        p[5] = 0
        p[6] = 0x40 // Don't Fragment
        p[7] = 0
        p[8] = 64   // TTL
        p[9] = 17   // UDP
        p[10] = 0
        p[11] = 0
        System.arraycopy(srcIp, 0, p, 12, 4)
        System.arraycopy(dstIp, 0, p, 16, 4)

        val ipCk = finishChecksum(sumBytes(p, 0, 20))
        writeU16(p, 10, ipCk)

        // UDP Header (8 bytes)
        writeU16(p, 20, srcPort)
        writeU16(p, 22, dstPort)
        writeU16(p, 24, udpLen)
        p[26] = 0
        p[27] = 0
        System.arraycopy(payload, 0, p, 28, payload.size)

        // IPv4 UDP Pseudo-header checksum
        var udpSum = 0L
        udpSum += sumBytes(srcIp, 0, 4)
        udpSum += sumBytes(dstIp, 0, 4)
        udpSum += 17L
        udpSum += udpLen.toLong()
        udpSum += sumBytes(p, 20, udpLen)
        var udpCk = finishChecksum(udpSum)
        if (udpCk == 0) udpCk = 0xFFFF
        writeU16(p, 26, udpCk)

        return p
    }

    /** يبني حزمة IPv6 + UDP كاملة مع حساب UDP Checksum الإجباري في IPv6. */
    fun buildIpv6UdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLen = 8 + payload.size
        val total = 40 + udpLen
        val p = ByteArray(total)

        // IPv6 Header (40 bytes)
        p[0] = 0x60 // Version 6
        p[1] = 0
        p[2] = 0
        p[3] = 0
        writeU16(p, 4, udpLen) // Payload Length
        p[6] = 17              // Next Header = UDP
        p[7] = 64              // Hop Limit
        System.arraycopy(srcIp, 0, p, 8, 16)
        System.arraycopy(dstIp, 0, p, 24, 16)

        // UDP Header (8 bytes)
        writeU16(p, 40, srcPort)
        writeU16(p, 42, dstPort)
        writeU16(p, 44, udpLen)
        p[46] = 0
        p[47] = 0
        System.arraycopy(payload, 0, p, 48, payload.size)

        // IPv6 UDP Pseudo-header checksum (mandatory per RFC 8200)
        var udpSum = 0L
        udpSum += sumBytes(srcIp, 0, 16)
        udpSum += sumBytes(dstIp, 0, 16)
        udpSum += ((udpLen ushr 16) and 0xFFFF).toLong()
        udpSum += (udpLen and 0xFFFF).toLong()
        udpSum += 17L
        udpSum += sumBytes(p, 40, udpLen)
        var udpCk = finishChecksum(udpSum)
        if (udpCk == 0) udpCk = 0xFFFF
        writeU16(p, 46, udpCk)

        return p
    }

    private fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun writeU16(b: ByteArray, off: Int, value: Int) {
        b[off] = ((value shr 8) and 0xFF).toByte()
        b[off + 1] = (value and 0xFF).toByte()
    }

    /** يحسب مجموع الـ 16-bit words مع معالجة الأطوال الفردية بشكل صحيح. */
    private fun sumBytes(b: ByteArray, off: Int, len: Int): Long {
        var sum = 0L
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += (((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if (i < end) {
            sum += ((b[i].toInt() and 0xFF) shl 8).toLong()
        }
        return sum
    }

    private fun finishChecksum(initialSum: Long): Int {
        var sum = initialSum
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }
}
