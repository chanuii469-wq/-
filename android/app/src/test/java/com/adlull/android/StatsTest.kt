package com.adlull.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsTest {
    /** 같은 앱이 같은 순간 같은 이름을 두 번 물어도 목록에서 구분돼야 함 (안 그러면 기록 화면이 강제 종료됨) */
    @Test fun identicalEntriesInTheSameInstantStayDistinct() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        Stats.startPublisher(scope)
        Stats.clearLog()
        repeat(100) { Stats.record("same.example", 1, isBlocked = false, app = "앱", pkg = "some.app") }
        val log = withTimeout(3000) { Stats.log.first { l -> l.count { it.domain == "same.example" } == 100 } }
        assertEquals(log.size, log.toSet().size)
        Stats.clearLog()
        scope.cancel()
    }

    /** 화면이 닫혀 있으면 아무것도 내보내지 않고, 열면 그동안 쌓인 값을 바로 보여줌 */
    @Test fun publishesOnlyWhileSomethingIsWatching() = runBlocking {
        Stats.clearLog()
        val shown = Stats.totalBlocked.value
        val top = Stats.topDomains.value
        val blocked = Stats.blockedNow()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        Stats.startPublisher(scope)
        repeat(50) { Stats.record("ad$it.example", 1, isBlocked = true, app = "앱") }
        delay(900)
        assertTrue(Stats.log.value.isEmpty())
        assertEquals(shown, Stats.totalBlocked.value)
        assertEquals(blocked + 50, Stats.blockedNow())

        // 기록 화면을 열면 바로 보임
        withTimeout(3000) { Stats.log.first { it.size == 50 } }
        // 다른 화면이 보는 값은 그대로 두고 필요한 것만 계산
        assertEquals(top, Stats.topDomains.value)

        // 보고 있는 동안 새로 생긴 것도 이어서 보임
        val seen = scope.launch { Stats.log.first { it.size == 51 } }
        delay(100)
        Stats.record("new.example", 1, isBlocked = false, app = null)
        withTimeout(3000) { seen.join() }
        withTimeout(3000) { Stats.topDomains.first { it.size == 10 } }
        scope.cancel()
    }
}
