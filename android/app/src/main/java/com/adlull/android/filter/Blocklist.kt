package com.adlull.android.filter

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * 도메인 차단/허용 목록 (메모리 절약형).
 *
 * 도메인 문자열 대신 64비트 해시를 분류별 정렬 배열에 저장한다.
 * 30만 개 기준 HashMap<String> 약 30MB → 약 2.4MB. 64비트 해시라 충돌 확률은 사실상 0.
 * 조회는 도메인과 모든 상위 도메인(서브도메인 포함 차단)을 이진 탐색한다.
 * 와일드카드처럼 해시로 못 찾는 규칙은 [HostPattern]으로 따로 비교한다.
 *
 * 우선순위: 사용자 허용 > 사용자 차단 > 목록 허용 > 목록 차단
 */
class Blocklist private constructor(
    private val ads: LongArray,
    private val trackers: LongArray,
    private val user: LongArray,
    private val allow: LongArray,
    private val userAllow: LongArray,
    private val patterns: List<HostPattern>,
    /** 중복을 뺀 차단 도메인 수 */
    val size: Int,
) {
    /** 뒷부분 도메인(예: aliyuncs.com)이 정해진 패턴은 그 해시로 묶어 두고 필요할 때만 비교 */
    private val bySuffix = HashMap<Long, ArrayList<HostPattern>>()
    private val loose = ArrayList<HostPattern>()

    init {
        for (p in patterns) {
            val key = p.suffixKey()
            if (key == null) loose.add(p) else bySuffix.getOrPut(key) { ArrayList(2) }.add(p)
        }
    }

    /** 일치한 분류 플래그(0이면 차단 대상 아님) */
    fun match(domain: String): Int = lookup(domain).let { if (it == ALLOWED) 0 else it }

    /** 허용 규칙(사용자 또는 목록)에 걸린 이름인가 */
    fun isAllowed(domain: String): Boolean = lookup(domain) == ALLOWED

    private fun lookup(domain: String): Int {
        var end = domain.length
        while (end > 0 && domain[end - 1] == '.') end--
        if (end == 0) return 0
        var hit = 0
        var start = 0
        while (true) {
            val h = hash(domain, start, end)
            if (userAllow.binarySearch(h) >= 0) return ALLOWED
            if (allow.binarySearch(h) >= 0) hit = hit or ALLOWED
            if (ads.binarySearch(h) >= 0) hit = hit or ADS
            if (trackers.binarySearch(h) >= 0) hit = hit or TRACKERS
            if (user.binarySearch(h) >= 0) hit = hit or USER
            if (bySuffix.isNotEmpty()) bySuffix[h]?.let { hit = hit or matchPatterns(it, domain, end) }
            val dot = domain.indexOf('.', start)
            if (dot < 0 || dot >= end) break
            start = dot + 1
        }
        if (loose.isNotEmpty()) hit = hit or matchPatterns(loose, domain, end)
        return when {
            hit and USER != 0 -> USER
            hit and ALLOWED != 0 -> ALLOWED
            else -> hit
        }
    }

    private fun matchPatterns(list: List<HostPattern>, domain: String, end: Int): Int {
        var hit = 0
        for (i in list.indices) {
            val p = list[i]
            val f = if (p.allow) ALLOWED else p.flag
            if (hit and f != f && p.matches(domain, end)) hit = hit or f
        }
        return hit
    }

    fun isBlocked(domain: String) = match(domain) != 0

    fun writeTo(out: DataOutputStream) {
        out.writeInt(size)
        for (a in arrayOf(ads, trackers, user, allow, userAllow)) {
            out.writeInt(a.size)
            val bytes = ByteBuffer.allocate(a.size * 8)
            bytes.asLongBuffer().put(a)
            out.write(bytes.array())
        }
        out.writeInt(patterns.size)
        for (p in patterns) p.writeTo(out)
    }

    /** 규칙을 모아 Blocklist를 만든다. */
    class Builder {
        private val ads = LongList()
        private val trackers = LongList()
        private val user = LongList()
        private val allowed = LongList()
        private val userAllowed = LongList()
        private val disabled = LongList()
        private val patterns = LinkedHashSet<HostPattern>()

        fun add(domain: String, flag: Int) = add(hash(domain, 0, domain.length), flag)

        internal fun add(hash: Long, flag: Int) = when (flag) {
            TRACKERS -> trackers.add(hash)
            USER -> user.add(hash)
            else -> ads.add(hash)
        }

        fun allow(domain: String, flag: Int = ADS) {
            (if (flag == USER) userAllowed else allowed).add(hash(domain, 0, domain.length))
        }

        /** $badfilter: 목록이 스스로 취소한 규칙. 같은 도메인의 목록 차단 규칙을 없앤다. */
        fun disable(domain: String) { disabled.add(hash(domain, 0, domain.length)) }

        fun add(pattern: HostPattern) { patterns.add(pattern) }

        fun build(): Blocklist {
            val off = disabled.sortedUnique()
            val a = ads.sortedUnique(off)
            val t = trackers.sortedUnique(off)
            val u = user.sortedUnique()
            return Blocklist(
                a, t, u, allowed.sortedUnique(), userAllowed.sortedUnique(), patterns.toList(),
                unionSize(a, t, u) + patterns.count { !it.allow },
            )
        }
    }

    companion object {
        /** 차단 규칙이 없는(허용 전용) 목록 */
        const val NONE = 0
        const val ADS = 1
        const val TRACKERS = 2
        const val USER = 4
        private const val ALLOWED = 8

        val EMPTY = Builder().build()

        fun readFrom(input: DataInputStream): Blocklist {
            val size = input.readInt()
            val a = Array(5) {
                // 숫자를 하나씩 읽으면 앱이 켜질 때마다 수십만 번 호출하게 되므로 통째로 읽음
                val bytes = ByteArray(input.readInt() * 8)
                input.readFully(bytes)
                LongArray(bytes.size / 8).also { ByteBuffer.wrap(bytes).asLongBuffer().get(it) }
            }
            val patterns = List(input.readInt()) { HostPattern.readFrom(input) }
            return Blocklist(a[0], a[1], a[2], a[3], a[4], patterns, size)
        }

        private const val FNV_START = -0x340d631b7bdddcdbL
        private const val FNV_PRIME = 0x100000001b3L

        /** FNV-1a 64비트. 대문자는 소문자로 취급 (문자열 할당 없이 부분 문자열 해시) */
        fun hash(s: String, start: Int, end: Int): Long {
            var h = FNV_START
            for (i in start until end) {
                var c = s[i].code
                if (c in 65..90) c += 32
                h = (h xor c.toLong()) * FNV_PRIME
            }
            return h
        }

        private fun unionSize(vararg arrays: LongArray): Int {
            val idx = IntArray(arrays.size)
            var count = 0
            while (true) {
                var min = Long.MAX_VALUE
                var any = false
                for (k in arrays.indices) if (idx[k] < arrays[k].size) {
                    any = true
                    if (arrays[k][idx[k]] < min) min = arrays[k][idx[k]]
                }
                if (!any) return count
                count++
                for (k in arrays.indices) if (idx[k] < arrays[k].size && arrays[k][idx[k]] == min) idx[k]++
            }
        }

        private val HOST_IPS = setOf("0.0.0.0", "127.0.0.1", "::", "::1", "::0", "0:0:0:0:0:0:0:0")
        private val SKIP = setOf("localhost", "localhost.localdomain", "local", "broadcasthost", "ip6-localhost", "ip6-loopback")
        internal val OK_OPTIONS = setOf("important", "all", "third-party", "3p")

        /** 도메인 형식 검사 (정규식보다 빠른 수동 검사): 영문·숫자·_- 라벨 2개 이상 */
        private fun isDomain(s: String): Boolean {
            if (s.isEmpty() || s.length > MAX_DOMAIN) return false
            var labelLen = 0
            var dots = 0
            for (c in s) {
                when {
                    c == '.' -> { if (labelLen == 0) return false; dots++; labelLen = 0 }
                    c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' -> labelLen++
                    else -> return false
                }
            }
            return dots > 0 && labelLen > 0
        }

        /** 한 줄을 해석. @return (소문자 도메인, 허용규칙 여부) 또는 null */
        fun parseRule(raw: String): Pair<String, Boolean>? {
            var l = raw.trim()
            if (l.isEmpty()) return null
            val first = l[0]
            if (first == '!' || first == '#' || first == '[') return null
            if (l.indexOf('#') >= 0) {
                if ("##" in l || "#@#" in l || "#?#" in l || "#$#" in l) return null
                val c = l.indexOf(" #")
                if (c >= 0) l = l.substring(0, c).trim()
            }

            var isAllow = false
            if (l.startsWith("@@")) { isAllow = true; l = l.substring(2) }

            if (l.startsWith("||")) {
                l = l.substring(2)
                val end = l.indexOfFirst { it == '^' || it == '$' || it == '/' || it == '|' }
                if (end >= 0) {
                    val dollar = l.indexOf('$')
                    if (dollar >= 0) {
                        val opts = l.substring(dollar + 1).split(',')
                        if (!opts.all { it.trim().lowercase() in OK_OPTIONS }) return null
                    }
                    if (l[end] == '/') return null // 경로 규칙은 DNS로 처리 불가
                    l = l.substring(0, end)
                }
            } else {
                val ws = l.indexOfFirst { it == ' ' || it == '\t' }
                if (ws >= 0) { // hosts 형식: "0.0.0.0 domain"
                    if (l.substring(0, ws) !in HOST_IPS) return null
                    l = l.substring(ws).trim()
                    val ws2 = l.indexOfFirst { it == ' ' || it == '\t' }
                    if (ws2 >= 0) l = l.substring(0, ws2)
                } else if (first == '|' || first == '/' || first == '-' || first == '.') {
                    return null
                }
            }

            if (l.startsWith("*.")) l = l.substring(2)
            l = l.lowercase().trimEnd('.')
            if (l in SKIP || !isDomain(l)) return null
            return l to isAllow
        }

        /**
         * 목록 파일 전체를 해석해 builder에 추가. @return 규칙 수
         * 목록의 99%는 '||도메인^'처럼 단순한 줄이다. 이런 줄은 문자열을 만들지 않고 바이트에서 바로 해시를 구하고,
         * 조금이라도 다르게 생긴 줄만 [parseLine]으로 해석한다. 결과는 모든 줄을 parseLine으로 해석한 것과 같다.
         */
        fun parse(input: InputStream, builder: Builder, flag: Int = ADS): Int {
            var buf = ByteArray(1 shl 16)
            var len = 0
            var count = 0
            while (true) {
                val n = input.read(buf, len, buf.size - len)
                val scanned = len
                if (n > 0) len += n
                var start = 0
                for (i in scanned until len) {
                    val c = buf[i]
                    if (c <= CR && (c == LF || c == CR)) { // CRLF면 사이에 빈 줄이 하나 더 생길 뿐임
                        count += parseBytes(buf, start, i, builder, flag)
                        start = i + 1
                    }
                }
                if (n < 0) return if (start < len) count + parseBytes(buf, start, len, builder, flag) else count
                // 아직 끝나지 않은 줄은 앞으로 옮겨 이어 읽음
                buf.copyInto(buf, 0, start, len)
                len -= start
                if (len == buf.size) buf = buf.copyOf(len * 2)
            }
        }

        /** buf[from, to)의 한 줄을 해석 */
        private fun parseBytes(buf: ByteArray, from: Int, to: Int, builder: Builder, flag: Int): Int {
            if (from == to) return 0
            var end = to
            var i = from
            when (buf[from].toInt().toChar()) {
                '!', '#', '[' -> return 0 // 주석
                '|' -> if (end - from > 3 && buf[from + 1] == '|'.code.toByte() && buf[end - 1] == '^'.code.toByte()) {
                    i += 2
                    end--
                }
                '0' -> if (HOSTS_PREFIX.indices.all { from + it < end && buf[from + it] == HOSTS_PREFIX[it] }) i += HOSTS_PREFIX.size
                '-', '.' -> i = end // 단순한 줄이 아님
                else -> {}
            }
            var h = FNV_START
            var label = 0
            var dots = 0
            if (end - i > MAX_DOMAIN) i = end
            while (i < end) {
                val c = buf[i++].toInt()
                if (c in 97..122 || c in 48..57 || c == 45 || c == 95) { // a-z 0-9 - _
                    label++
                } else if (c == 46 && label > 0) {
                    label = 0
                    dots++
                } else {
                    label = 0
                    break
                }
                h = (h xor c.toLong()) * FNV_PRIME
            }
            if (dots > 0 && label > 0 && h != LOCALHOST) {
                builder.add(h, flag)
                return 1
            }
            return parseLine(String(buf, from, to - from, Charsets.UTF_8), builder, flag)
        }

        private const val LF = '\n'.code.toByte()
        private const val CR = '\r'.code.toByte()
        private const val MAX_DOMAIN = 253
        private val HOSTS_PREFIX = "0.0.0.0 ".toByteArray()
        private val LOCALHOST = "localhost.localdomain".let { hash(it, 0, it.length) }

        /** 한 줄을 해석해 builder에 추가. @return 규칙이면 1, 아니면 0 */
        fun parseLine(raw: String, builder: Builder, flag: Int = ADS): Int {
            val rule = parseRule(raw)
            if (rule != null) {
                if (rule.second) builder.allow(rule.first, flag) else builder.add(rule.first, flag)
                return 1
            }
            val l = raw.trim()
            if (l.endsWith("\$badfilter")) {
                parseRule(l.removeSuffix("\$badfilter"))?.let { builder.disable(it.first) }
                return 0
            }
            val p = HostPattern.parse(l, flag) ?: return 0
            builder.add(p)
            return 1
        }
    }
}

/**
 * 해시로 찾을 수 없는 규칙: 와일드카드(||ads*.example.com^), 이름 앞부분만(||adserver.),
 * 정확히 그 이름만(|www.example.com^|) 등. AdGuard 목록에 수백 개 있다.
 */
data class HostPattern(
    val body: String,
    val anchor: Int,
    val toEnd: Boolean,
    val allow: Boolean,
    val flag: Int,
) {
    private val parts = body.split('*')

    /** domain의 앞 end글자가 이 규칙에 맞는지 */
    fun matches(domain: String, end: Int): Boolean = when (anchor) {
        BEGIN -> matchFrom(domain, end, 0, false)
        LABEL -> {
            var at = 0
            var ok = false
            while (!ok) {
                ok = matchFrom(domain, end, at, false)
                val dot = domain.indexOf('.', at)
                if (dot < 0 || dot + 1 >= end) break
                at = dot + 1
            }
            ok
        }
        else -> matchFrom(domain, end, 0, true)
    }

    private fun matchFrom(d: String, end: Int, from: Int, floating: Boolean): Boolean {
        var pos = from
        for (i in parts.indices) {
            val part = parts[i]
            val last = i == parts.lastIndex
            val free = i > 0 || floating // 앞에 *가 있거나 위치 제한이 없는 조각
            if (last && toEnd) {
                val at = end - part.length
                return at >= pos && (free || at == pos) && d.regionMatches(at, part, 0, part.length, ignoreCase = true)
            }
            if (part.isEmpty()) continue
            if (!free) {
                if (pos + part.length > end || !d.regionMatches(pos, part, 0, part.length, ignoreCase = true)) return false
                pos += part.length
            } else {
                val at = d.indexOf(part, pos, ignoreCase = true)
                if (at < 0 || at + part.length > end) return false
                pos = at + part.length
            }
        }
        return true
    }

    /** 이 규칙이 맞으려면 반드시 끝나야 하는 도메인의 해시. 정할 수 없으면 null */
    fun suffixKey(): Long? {
        if (!toEnd) return null
        val tail = parts.last()
        val whole = parts.size == 1 && anchor != ANYWHERE
        val s = if (whole) tail else tail.substringAfter('.', "")
        return if (s.isEmpty()) null else Blocklist.hash(s, 0, s.length)
    }

    fun writeTo(out: DataOutputStream) {
        out.writeUTF(body)
        out.writeByte(anchor)
        out.writeBoolean(toEnd)
        out.writeBoolean(allow)
        out.writeByte(flag)
    }

    companion object {
        /** 이름 안 어디든 */
        const val ANYWHERE = 0
        /** 점(.) 바로 뒤나 맨 앞 (||) */
        const val LABEL = 1
        /** 맨 앞만 (|) */
        const val BEGIN = 2

        fun readFrom(input: DataInputStream) = HostPattern(
            input.readUTF(), input.readByte().toInt(), input.readBoolean(), input.readBoolean(), input.readByte().toInt(),
        )

        /** 도메인 이름만 다루는 규칙이면 해석, 아니면(경로·정규식·지원 안 하는 옵션) null */
        fun parse(line: String, flag: Int): HostPattern? {
            var l = line.trim()
            if (l.isEmpty() || l[0] == '!' || l[0] == '#' || l[0] == '[' || l[0] == '/') return null
            val allow = l.startsWith("@@")
            if (allow) l = l.substring(2)
            val dollar = l.indexOf('$')
            if (dollar >= 0) {
                if (!l.substring(dollar + 1).split(',').all { it.trim().lowercase() in Blocklist.OK_OPTIONS }) return null
                l = l.substring(0, dollar)
            }
            var anchor = ANYWHERE
            if (l.startsWith("||")) { anchor = LABEL; l = l.substring(2) }
            else if (l.startsWith("|")) { anchor = BEGIN; l = l.substring(1) }
            var toEnd = false
            while (l.endsWith("^") || l.endsWith("|")) { toEnd = true; l = l.dropLast(1) }
            l = l.lowercase()
            // 너무 짧거나 점도 없는 낱말은 엉뚱한 도메인까지 걸리므로 받지 않음
            if (anchor == ANYWHERE && '.' !in l) return null
            if (l.count { it != '*' && it != '.' } < 4) return null
            if (!l.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' || it == '*' }) return null
            return HostPattern(l, anchor, toEnd, allow, flag)
        }
    }
}

/** 박싱 없는 Long 가변 배열 */
private class LongList {
    private var a = LongArray(1024)
    private var n = 0

    fun add(v: Long) {
        if (n == a.size) a = a.copyOf(n * 2)
        a[n++] = v
    }

    /** @param except 뺄 값 (정렬된 배열) */
    fun sortedUnique(except: LongArray = LongArray(0)): LongArray {
        val s = a.copyOf(n)
        s.sort()
        var w = 0
        var x = 0
        for (i in s.indices) {
            val v = s[i]
            if (i > 0 && v == s[i - 1]) continue
            while (x < except.size && except[x] < v) x++
            if (x == except.size || except[x] != v) s[w++] = v
        }
        return s.copyOf(w)
    }
}
