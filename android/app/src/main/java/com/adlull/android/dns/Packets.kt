package com.adlull.android.dns

/** IPv4 + UDP 패킷 파싱/생성 (DNS 처리에 필요한 최소 기능) */
class UdpPacket(
    val srcIp: ByteArray,
    val dstIp: ByteArray,
    val srcPort: Int,
    val dstPort: Int,
    val payload: ByteArray,
)

object IpPackets {
    private fun u16(b: ByteArray, off: Int) = ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    fun parseUdp(buf: ByteArray, len: Int): UdpPacket? {
        if (len < 28) return null
        val version = (buf[0].toInt() shr 4) and 0xF
        if (version != 4) return null
        val ihl = (buf[0].toInt() and 0xF) * 4
        if (ihl < 20 || buf[9].toInt() != 17) return null // UDP만
        val total = minOf(u16(buf, 2), len)
        if (total < ihl + 8) return null
        val udpLen = u16(buf, ihl + 4)
        val end = minOf(ihl + udpLen, total)
        if (end <= ihl + 8) return null
        return UdpPacket(
            srcIp = buf.copyOfRange(12, 16),
            dstIp = buf.copyOfRange(16, 20),
            srcPort = u16(buf, ihl),
            dstPort = u16(buf, ihl + 2),
            payload = buf.copyOfRange(ihl + 8, end),
        )
    }

    fun buildUdp(src: ByteArray, dst: ByteArray, srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
        val total = 28 + payload.size
        val p = ByteArray(total)
        p[0] = 0x45
        p[2] = (total shr 8).toByte(); p[3] = total.toByte()
        p[6] = 0x40 // Don't Fragment
        p[8] = 64 // TTL
        p[9] = 17 // UDP
        System.arraycopy(src, 0, p, 12, 4)
        System.arraycopy(dst, 0, p, 16, 4)
        val cs = checksum(p, 0, 20)
        p[10] = (cs shr 8).toByte(); p[11] = cs.toByte()
        p[20] = (srcPort shr 8).toByte(); p[21] = srcPort.toByte()
        p[22] = (dstPort shr 8).toByte(); p[23] = dstPort.toByte()
        val udpLen = 8 + payload.size
        p[24] = (udpLen shr 8).toByte(); p[25] = udpLen.toByte()
        // UDP 체크섬 0 = 사용 안 함 (IPv4에서 허용)
        System.arraycopy(payload, 0, p, 28, payload.size)
        return p
    }

    /**
     * 터널로 들어온 TCP SYN(53번 포트)에 RST로 즉시 응답한다.
     * 큰 DNS 응답을 TCP로 다시 받으려는 시도가 5초씩 기다리지 않고 바로 실패하게 함.
     * (큰 응답은 업스트림에서 TCP로 받아 UDP로 그대로 전달하므로 보통은 TCP 재시도가 생기지 않음)
     */
    fun tcpResetFor(buf: ByteArray, len: Int): ByteArray? {
        if (len < 40 || (buf[0].toInt() shr 4) and 0xF != 4 || buf[9].toInt() != 6) return null
        val ihl = (buf[0].toInt() and 0xF) * 4
        if (len < ihl + 20) return null
        val flags = buf[ihl + 13].toInt()
        if (flags and 0x02 == 0 || flags and 0x04 != 0) return null // SYN만, RST에는 응답 안 함
        val seq = ((buf[ihl + 4].toLong() and 0xFF) shl 24) or ((buf[ihl + 5].toLong() and 0xFF) shl 16) or
            ((buf[ihl + 6].toLong() and 0xFF) shl 8) or (buf[ihl + 7].toLong() and 0xFF)
        val ack = (seq + 1) and 0xFFFFFFFFL
        val p = ByteArray(40)
        p[0] = 0x45; p[3] = 40; p[6] = 0x40; p[8] = 64; p[9] = 6
        System.arraycopy(buf, 16, p, 12, 4) // 출발지 = 원래 목적지
        System.arraycopy(buf, 12, p, 16, 4)
        val ipCs = checksum(p, 0, 20)
        p[10] = (ipCs shr 8).toByte(); p[11] = ipCs.toByte()
        // TCP 헤더: 포트 교환, seq=0, ack=seq+1, RST|ACK
        p[20] = buf[ihl + 2]; p[21] = buf[ihl + 3]; p[22] = buf[ihl]; p[23] = buf[ihl + 1]
        p[28] = (ack shr 24).toByte(); p[29] = (ack shr 16).toByte(); p[30] = (ack shr 8).toByte(); p[31] = ack.toByte()
        p[32] = 0x50; p[33] = 0x14
        // TCP 체크섬 (의사 헤더 포함)
        val pseudo = ByteArray(12 + 20)
        System.arraycopy(p, 12, pseudo, 0, 8)
        pseudo[9] = 6; pseudo[11] = 20
        System.arraycopy(p, 20, pseudo, 12, 20)
        val cs = checksum(pseudo, 0, pseudo.size)
        p[36] = (cs shr 8).toByte(); p[37] = cs.toByte()
        return p
    }

    private fun checksum(b: ByteArray, off: Int, len: Int): Int {
        var sum = 0
        var i = off
        while (i < off + len) {
            sum += u16(b, i)
            i += 2
        }
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }
}

class DnsQuery(val name: String, val qtype: Int, val questionEnd: Int)

object DnsPackets {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28

    const val RCODE_SERVFAIL = 2

    /** 질의 패킷의 질문을 해석 (응답 패킷이면 null) */
    fun parse(msg: ByteArray): DnsQuery? {
        if (msg.size < 12) return null
        if (msg[2].toInt() and 0x80 != 0) return null // 응답 패킷
        return question(msg)
    }

    /** 질의·응답 구분 없이 첫 질문을 해석 */
    fun question(msg: ByteArray): DnsQuery? {
        if (msg.size < 12) return null
        val qd = ((msg[4].toInt() and 0xFF) shl 8) or (msg[5].toInt() and 0xFF)
        if (qd < 1) return null
        val sb = StringBuilder()
        var pos = 12
        while (true) {
            if (pos >= msg.size) return null
            val l = msg[pos].toInt() and 0xFF
            if (l == 0) { pos++; break }
            if (l and 0xC0 != 0 || pos + 1 + l > msg.size || sb.length > 255) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (i in pos + 1..pos + l) sb.append((msg[i].toInt() and 0xFF).toChar())
            pos += l + 1
        }
        if (pos + 4 > msg.size) return null
        val qtype = ((msg[pos].toInt() and 0xFF) shl 8) or (msg[pos + 1].toInt() and 0xFF)
        return DnsQuery(sb.toString().lowercase(), qtype, pos + 4)
    }

    private const val TYPE_CNAME = 5

    /**
     * 응답 안의 CNAME(별칭) 대상 이름들.
     * 추적기가 'metrics.쇼핑몰.com'처럼 그 사이트의 이름으로 위장해도 실제 이름은 여기에 드러난다.
     */
    fun cnameTargets(msg: ByteArray): List<String> {
        if (msg.size < 12) return emptyList()
        val answers = u16(msg, 6)
        if (answers == 0) return emptyList()
        var pos = 12
        repeat(u16(msg, 4)) { pos = skipName(msg, pos) + 4 }
        var out: ArrayList<String>? = null
        repeat(minOf(answers, 32)) {
            pos = skipName(msg, pos)
            if (pos + 10 > msg.size) return out.orEmpty()
            val type = u16(msg, pos)
            val len = u16(msg, pos + 8)
            if (type == TYPE_CNAME) {
                readName(msg, pos + 10)?.let { n -> (out ?: ArrayList<String>(4).also { out = it }).add(n) }
            }
            pos += 10 + len
        }
        return out.orEmpty()
    }

    private fun u16(b: ByteArray, off: Int) = ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun skipName(msg: ByteArray, start: Int): Int {
        var pos = start
        while (pos < msg.size) {
            val l = msg[pos].toInt() and 0xFF
            if (l == 0) return pos + 1
            if (l and 0xC0 == 0xC0) return pos + 2
            pos += l + 1
        }
        return Int.MAX_VALUE / 2
    }

    /** 압축 포인터까지 따라가며 이름을 읽음. 잘못된 패킷(무한 고리 포함)이면 null */
    private fun readName(msg: ByteArray, start: Int): String? {
        val sb = StringBuilder()
        var pos = start
        var jumps = 0
        while (true) {
            if (pos >= msg.size) return null
            val l = msg[pos].toInt() and 0xFF
            if (l == 0) return sb.toString().lowercase()
            if (l and 0xC0 == 0xC0) {
                if (pos + 1 >= msg.size || ++jumps > 16) return null
                pos = ((l and 0x3F) shl 8) or (msg[pos + 1].toInt() and 0xFF)
                continue
            }
            if (pos + 1 + l > msg.size || sb.length > 255) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (i in pos + 1..pos + l) sb.append((msg[i].toInt() and 0xFF).toChar())
            pos += l + 1
        }
    }

    /** 오류 응답 (예: SERVFAIL). 질문만 담아 바로 돌려줘 앱이 오래 기다리지 않게 함 */
    fun errorResponse(query: ByteArray, q: DnsQuery, rcode: Int): ByteArray {
        val out = query.copyOf(q.questionEnd)
        out[2] = (0x80 or (query[2].toInt() and 0x01)).toByte() // QR + RD 유지
        out[3] = (0x80 or (rcode and 0x0F)).toByte() // RA + RCODE
        out[4] = 0; out[5] = 1
        for (i in 6 until 12) out[i] = 0
        return out
    }

    /**
     * 차단 응답: A → 0.0.0.0, AAAA → ::, 그 외 → 빈 응답.
     * '없는 도메인(NXDOMAIN)'으로 답하면 재시도하며 기다리는 앱이 있을 수 있어 쓰지 않는다.
     * 0.0.0.0은 연결이 바로 거절돼 앱이 곧장 포기한다.
     */
    fun blockedResponse(query: ByteArray, q: DnsQuery): ByteArray {
        val question = query.copyOfRange(12, q.questionEnd)
        val answer: ByteArray? = when (q.qtype) {
            TYPE_A -> rr(TYPE_A, ByteArray(4))
            TYPE_AAAA -> rr(TYPE_AAAA, ByteArray(16))
            else -> null
        }
        val out = ByteArray(12 + question.size + (answer?.size ?: 0))
        out[0] = query[0]; out[1] = query[1]
        out[2] = (0x80 or (query[2].toInt() and 0x01)).toByte() // QR + RD 유지
        out[3] = 0x80.toByte() // RA, 오류 없음
        out[5] = 1
        out[7] = if (answer != null) 1 else 0
        System.arraycopy(question, 0, out, 12, question.size)
        answer?.let { System.arraycopy(it, 0, out, 12 + question.size, it.size) }
        return out
    }

    private fun rr(type: Int, data: ByteArray): ByteArray {
        val r = ByteArray(12 + data.size)
        r[0] = 0xC0.toByte(); r[1] = 0x0C // 질문 이름 포인터
        r[2] = (type shr 8).toByte(); r[3] = type.toByte()
        r[5] = 1 // IN
        r[9] = 60 // TTL 60초
        r[11] = data.size.toByte()
        System.arraycopy(data, 0, r, 12, data.size)
        return r
    }
}
