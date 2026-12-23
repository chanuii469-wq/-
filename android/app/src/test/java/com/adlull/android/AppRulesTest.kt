package com.adlull.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRulesTest {
    /** 기록을 꺼 둔 앱이 있으면, 어느 앱인지 모르는 요청도 남기지 않아야 함 */
    @Test fun turnedOffLogNeverLeaksUnknownRequests() {
        val r = AppRuleSet(mapOf("bank.app" to AppRule(log = false)))
        assertFalse(r.logs(listOf("bank.app")))
        assertFalse(r.logs(null))
        assertTrue(r.logs(listOf("other.app")))
        assertTrue(AppRuleSet().logs(null))
        assertFalse("기록만 바꿨으면 차단 판단은 그대로", r.affectsBlocking)
    }

    /** UID를 함께 쓰는 앱(구글 플레이 서비스 등)은 그중 어느 것을 바꿔도 적용돼야 함 */
    @Test fun sharedUidFollowsTheChangedPackage() {
        val off = AppRule(ads = false)
        val r = AppRuleSet(mapOf("b.app" to off))
        assertEquals(off, r.of(listOf("a.app", "b.app")))
        assertTrue(r.of(listOf("a.app")).isDefault)
        assertTrue(r.of(null).isDefault)
        assertTrue(r.affectsBlocking)
    }
}
