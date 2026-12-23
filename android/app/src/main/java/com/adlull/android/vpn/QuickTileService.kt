package com.adlull.android.vpn

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.adlull.android.AdlullApp
import com.adlull.android.Stats
import com.adlull.android.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 빠른 설정 타일로 켜고 끄기 */
class QuickTileService : TileService() {

    private var watching: Job? = null

    /** 빠른 설정 창이 열려 있는 동안 실제 상태를 따라감 (눌러서 켜고 끈 결과가 바로 보이도록) */
    override fun onStartListening() {
        watching?.cancel()
        watching = AdlullApp.appScope.launch(Dispatchers.Main) { Stats.running.collect { updateTile(it) } }
    }

    override fun onStopListening() {
        watching?.cancel()
        watching = null
    }

    override fun onDestroy() {
        watching?.cancel()
        super.onDestroy()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        if (Stats.running.value) {
            AdBlockVpnService.stop(this)
        } else if (VpnService.prepare(this) == null) {
            AdBlockVpnService.start(this)
        } else {
            // 처음엔 VPN 권한 승인이 필요하므로 앱을 연다
            val i = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_START, true)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(i)
            }
        }
    }

    private fun updateTile(running: Boolean) {
        val t = qsTile ?: return
        t.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.updateTile()
    }
}
