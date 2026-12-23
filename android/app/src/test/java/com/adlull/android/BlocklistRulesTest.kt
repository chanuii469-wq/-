package com.adlull.android

import com.adlull.android.dns.DnsPackets
import com.adlull.android.filter.Blocklist
import com.adlull.android.filter.UserRules
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import kotlin.random.Random

class BlocklistRulesTest {
    private fun build(list: List<String>, user: List<String> = emptyList()): Blocklist {
        val b = Blocklist.Builder()
        list.forEach { Blocklist.parseLine(it, b) }
        user.forEach { Blocklist.parseLine(it, b, Blocklist.USER) }
        return b.build()
    }

    @Test fun wildcardRules() {
        val bl = build(listOf("||ads*-adnow.com^", "||ad-backup-*.aliyuncs.com^", "||reach-av.*.amazonaws.com^", "||api*.amplitude.com^"))
        assertTrue(bl.isBlocked("ads12-adnow.com"))
        assertTrue(bl.isBlocked("x.ads-adnow.com"))
        assertFalse(bl.isBlocked("myads1-adnow.com")) // || 는 이름 조각의 시작에서만
        assertTrue(bl.isBlocked("ad-backup-7.aliyuncs.com"))
        assertFalse(bl.isBlocked("oss.aliyuncs.com"))
        assertTrue(bl.isBlocked("reach-av.s3.us-east-1.amazonaws.com"))
        assertFalse(bl.isBlocked("s3.amazonaws.com"))
        assertTrue(bl.isBlocked("API2.Amplitude.com."))
        assertFalse(bl.isBlocked("amplitude.com"))
        assertFalse(bl.isBlocked("api.amplitude.com.evil.org"))
    }

    @Test fun anchorsAndPartialNames() {
        val bl = build(listOf("|only.example.com^|", ".bbelements.com^", "||adserver.", "-adx-*.rayjump.com^"))
        assertTrue(bl.isBlocked("only.example.com"))
        assertFalse(bl.isBlocked("sub.only.example.com"))
        assertTrue(bl.isBlocked("go.bbelements.com"))
        assertTrue(bl.isBlocked("adserver.site.net"))
        assertTrue(bl.isBlocked("cdn.adserver.site.net"))
        assertFalse(bl.isBlocked("myadserver.site.net"))
        assertTrue(bl.isBlocked("sg-adx-01.rayjump.com"))
    }

    @Test fun junkLinesNeverBecomeBroadRules() {
        val bl = build(listOf("localhost", "html", "<html>", "/ads/", "||*^", "*.", "||a^", "*", "com", "||example.com^\$dnstype=A", "/^ad.*/"))
        listOf("localhost", "naver.com", "html.spec.org", "example.com", "a.com").forEach { assertFalse(it, bl.isBlocked(it)) }
    }

    @Test fun badfilterCancelsListRuleButNotUserRule() {
        assertFalse(build(listOf("||pl.ua^", "||pl.ua^\$badfilter")).isBlocked("shop.pl.ua"))
        assertTrue(build(listOf("||pl.ua^\$badfilter"), user = listOf("||pl.ua^")).isBlocked("shop.pl.ua"))
    }

    /** 사용자 허용 > 사용자 차단 > 목록 허용 > 목록 차단 */
    @Test fun rulePriority() {
        assertEquals(0, build(listOf("||x.com^", "@@||x.com^")).match("x.com"))
        assertEquals(Blocklist.USER, build(listOf("@@||x.com^"), user = listOf("||x.com^")).match("x.com"))
        assertEquals(0, build(listOf("||x.com^"), user = listOf("@@||x.com^", "||x.com^")).match("x.com"))
        assertTrue(build(listOf("||x.com^", "@@|api.x.com^|")).isAllowed("api.x.com"))
        assertTrue(build(listOf("||x.com^", "@@|api.x.com^|")).isBlocked("y.api.x.com"))
    }

    @Test fun patternsSurviveSaveAndLoad() {
        val bl = build(listOf("||a.com^", "||ads*.b.com^", "@@|ok.ads1.b.com^|"), user = listOf("@@||u.com^"))
        val bytes = ByteArrayOutputStream().also { bl.writeTo(DataOutputStream(it)) }.toByteArray()
        val back = Blocklist.readFrom(DataInputStream(ByteArrayInputStream(bytes)))
        assertEquals(bl.size, back.size)
        assertTrue(back.isBlocked("ads9.b.com"))
        assertTrue(back.isAllowed("ok.ads1.b.com"))
        assertTrue(back.isAllowed("u.com"))
    }

    @Test fun userWildcardRulesCanBeAddedAndToggled() {
        assertEquals("||ads*.shop.kr^", UserRules.normalize("ads*.shop.kr", false))
        val off = UserRules.format(UserRules.parse("||ads*.shop.kr^").map { it.copy(enabled = false) })
        assertEquals(1, UserRules.parse(off).size)
        assertFalse(UserRules.parse(off)[0].enabled)
    }

    /** 규칙 추가: 와일드카드도 되고(예전엔 강제 종료), 같은 대상은 새 규칙으로 바뀜 */
    @Test fun addingUserRulesReplacesTheSameTarget() {
        var text = UserRules.add("", "ads*.shop.kr", false)!!
        assertEquals("||ads*.shop.kr^\n", text)
        text = UserRules.add(text, "ads*.shop.kr", true)!!
        assertEquals("@@||ads*.shop.kr^\n", text)
        text = UserRules.add(text, "track.shop.kr", false)!!
        text = UserRules.add(text, "track.shop.kr", true)!!
        assertEquals("@@||ads*.shop.kr^\n@@||track.shop.kr^\n", text)
        assertEquals(null, UserRules.add(text, "이건 도메인이 아님", false))
    }

    /** 내장 목록이 페이지를 멈추게 하는 도메인을 막지 않는지 */
    @Test fun builtInListsNeverBlockPageCriticalHosts() {
        val b = Blocklist.Builder()
        val dir = File("src/main/assets")
        File(dir, "default_ads.txt").forEachLine { Blocklist.parseLine(it, b) }
        File(dir, "default_trackers.txt").forEachLine { Blocklist.parseLine(it, b, Blocklist.TRACKERS) }
        // 다른 목록이 막는 경우
        listOf("googletagmanager.com", "hackle.io", "api2.branch.io", "appsflyersdk.com").forEach { b.add(it, Blocklist.ADS) }
        File(dir, "default_compat.txt").forEachLine { Blocklist.parseLine(it, b) }
        val bl = b.build()
        listOf(
            "sdk.hackle.io", "api2.branch.io", "01klrt-launches.appsflyersdk.com", "gcdsdk.appsflyersdk.com",
            "www.googletagmanager.com", "www.googletagservices.com", "adobe.tt.omtrdc.net", "cmp.inmobi.com",
            "www.naver.com", "ssl.pstatic.net", "www.google.com", "www.gstatic.com", "t1.daumcdn.net", "firebaseremoteconfig.googleapis.com",
        ).forEach { assertFalse(it, bl.isBlocked(it)) }
        listOf("pagead2.googlesyndication.com", "securepubads.g.doubleclick.net", "ads.mopub.com", "www.google-analytics.com")
            .forEach { assertTrue(it, bl.isBlocked(it)) }
    }

    @Test fun readsCompressedCnameTargets() {
        // 질문 metrics.shop.kr → CNAME shop.track.net(뒷부분 track.net은 따로), A 레코드 하나
        val q = DnsEngineTest.query(1, "metrics.shop.kr")
        val out = ByteArrayOutputStream().apply {
            write(q); write(byteArrayOf(0xC0.toByte(), 12, 0, 5, 0, 1, 0, 0, 0, 60, 0, 16))
            write(4); write("shop".toByteArray()); write(5); write("track".toByteArray()); write(3); write("net".toByteArray()); write(0)
            write(byteArrayOf(0xC0.toByte(), (q.size + 12).toByte(), 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4))
        }.toByteArray()
        out[2] = 0x81.toByte(); out[3] = 0x80.toByte(); out[7] = 2
        assertEquals(listOf("shop.track.net"), DnsPackets.cnameTargets(out))
        assertEquals(emptyList<String>(), DnsPackets.cnameTargets(DnsEngineTest.answerFor(q)))
        // 자기 자신을 가리키는 고리는 무시하고 멈추지 않음
        val loop = q + byteArrayOf(0xC0.toByte(), 12, 0, 5, 0, 1, 0, 0, 0, 60, 0, 2, 0xC0.toByte(), (q.size + 12).toByte())
        loop[2] = 0x81.toByte(); loop[7] = 1
        assertEquals(emptyList<String>(), DnsPackets.cnameTargets(loop))
    }

    private fun bytesOf(b: Blocklist.Builder) =
        ByteArrayOutputStream().also { b.build().writeTo(DataOutputStream(it)) }.toByteArray()

    /** 파일을 빠르게 읽는 길(parse)과 한 줄씩 해석한 결과(parseLine)가 같은지 */
    private fun assertSameResult(text: String, random: Random = Random(1)) {
        val slow = Blocklist.Builder()
        val expected = text.lineSequence().sumOf { Blocklist.parseLine(it, slow) }
        // 네트워크·디스크처럼 들쭉날쭉한 크기로 나눠 돌려주는 입력
        val chunks = object : InputStream() {
            val src = ByteArrayInputStream(text.toByteArray())
            override fun read() = src.read()
            override fun read(b: ByteArray, off: Int, len: Int) = src.read(b, off, minOf(len, random.nextInt(1, 7000)))
        }
        val fast = Blocklist.Builder()
        assertEquals("규칙 수: ${text.take(80)}", expected, Blocklist.parse(chunks, fast))
        assertArrayEquals("목록: ${text.take(80)}", bytesOf(slow), bytesOf(fast))
    }

    @Test fun fastFileParserMatchesLineParser() {
        fun long(n: Int) = "||${"a".repeat(n - 2)}.b^"
        val tricky = listOf(
            "||ads.example.com^", "||ADS.Example.com^", "||a.b^\$important", "||a.b^\$badfilter", "||a.b^\$client", "||x.y", "||x.y.^",
            "||.x.y^", "||a..b^", "||-a.b^", "||_a.b^", "||*.w.example^", "||ad*.w.example^", "|exact.example^|", "||c.d^|", "||e.f/path^",
            "||localhost.localdomain^", "||nodots^", "||^", "||", "|", "^", "|a.b^", "@@||ok.example^", "@@ok2.example", "@@||ok3.example^|",
            "plain.example", "-dash.example", ".dot.example", "_srv.example", "1.2.3.4", "0.0.0.0", "0.0.0.0 ", "0.0.0.1 z.example",
            "0.0.0.0 h.example", "0.0.0.0 0.0.0.0", "0.0.0.0 localhost", "0.0.0.0 localhost.localdomain", "0.0.0.0  two.example",
            "0.0.0.0\ttab.example", "0.0.0.0 h.example # 메모", "0.0.0.0 h.example other.example", "0.0.0.0 H.example", "0.0.0.0 -h.example",
            "127.0.0.1 l.example", ":: six.example", "1.1.1.1 no.example", "! 주석 \$badfilter", "# 주석", "[Adblock Plus]", "  ||space.example^  ",
            "||한글.example^", "\uFEFF||bom.example^", "##.ad", "a.b##.ad", "a.b #메모", "", " ", long(252), long(253), long(254), "! " + "x".repeat(200_000),
        )
        for (line in tricky) for (end in listOf("", "\n", "\r\n", "\r")) assertSameResult(line + end)
        for (end in listOf("\n", "\r\n", "\r", "\n\r")) assertSameResult("! 제목$end" + tricky.joinToString(end))

        val random = Random(7)
        val chars = "||@^\$.0 a-_*#!/A\tb1.c"
        repeat(20) {
            val lines = List(3000) {
                val body = String(CharArray(random.nextInt(0, 12)) { chars[random.nextInt(chars.length)] })
                listOf("", "||", "||", "@@||", "0.0.0.0 ", "|").random(random) + body + listOf("", "^", "^", ".com^", "^|").random(random)
            }
            assertSameResult(lines.joinToString(listOf("\n", "\r\n", "\r")[it % 3]), random)
        }
    }

    /** 실제 목록 파일이 있을 때만 도는 점검: 환경변수 ADLULL_LISTS=폴더 (목록은 저장소에 넣지 않음) */
    @Test fun realListsIfAvailable() {
        val dir = System.getenv("ADLULL_LISTS")?.let(::File) ?: return
        val t0 = System.nanoTime()
        val b = Blocklist.Builder()
        val n = listOf("adguard.txt", "listkr.txt", "hz-light.txt").sumOf { f -> File(dir, f).inputStream().use { Blocklist.parse(it, b) } }
        File("src/main/assets/default_compat.txt").forEachLine { Blocklist.parseLine(it, b) }
        val bl = b.build()
        val ms = (System.nanoTime() - t0) / 1_000_000
        val probe = File(dir, "probe.txt").readLines()
        repeat(3) { probe.forEach(bl::match) }
        val t1 = System.nanoTime()
        val hits = probe.count(bl::isBlocked)
        println("BENCH real lists: $n rules, size ${bl.size}, compile ${ms}ms, lookup ${"%.2f".format((System.nanoTime() - t1) / 1000.0 / probe.size)}us, blocked $hits/${probe.size}")
        File(dir, "blocked.txt").writeText(probe.filter(bl::isBlocked).joinToString("\n"))
        assertTrue(n > 200_000)
    }
}
