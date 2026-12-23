package com.adlull.android.ui

import android.content.Context
import android.widget.Toast
import com.adlull.android.AdlullApp
import com.adlull.android.vpn.AdBlockVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 필터·규칙 변경. 화면을 떠나도 끝까지 하고, 끝나면 VPN을 다시 연결해 바로 적용한다.
 * @param change 설정을 바꾸고 새 목록이 만들어질 때까지 기다리는 작업. 알릴 말이 있으면 돌려줌
 */
fun applyChange(ctx: Context, change: suspend () -> String?) = runToEnd(ctx) {
    change().also { AdBlockVpnService.restartSoon(ctx) }
}

/** 화면을 떠나도 끝까지 하고, 결과를 토스트로 알리는 작업 */
fun runToEnd(ctx: Context, work: suspend () -> String?) {
    val app = ctx.applicationContext
    // Main.immediate: 누르는 즉시 설정 값이 바뀌어, 연달아 눌러도 앞의 변경을 덮어쓰지 않음
    AdlullApp.appScope.launch(Dispatchers.Main.immediate) {
        work()?.let { Toast.makeText(app, it, Toast.LENGTH_SHORT).show() }
    }
}
