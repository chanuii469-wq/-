package com.adlull.android.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.adlull.android.AdlullApp
import com.adlull.android.AppRules
import com.adlull.android.Diagnostics
import com.adlull.android.Prefs
import com.adlull.android.R
import com.adlull.android.Stats
import com.adlull.android.dns.AppOwner
import com.adlull.android.dns.DnsCache
import com.adlull.android.dns.DnsEngine
import com.adlull.android.dns.UdpPacket
import com.adlull.android.filter.Blocklist
import com.adlull.android.filter.FilterManager
import com.adlull.android.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * 로컬 VPN으로 기기의 DNS 질의만 가로채서 광고 도메인을 차단한다.
 * 가상 DNS 서버(10.111.222.1)로 가는 경로만 터널에 넣으므로 일반 트래픽은 그대로 통과한다.
 * DNS 처리 자체는 DnsEngine이 맡고, 이 서비스는 VPN 연결·알림·앱 조회만 담당한다.
 */
class AdBlockVpnService : VpnService() {

    companion object {
        private const val TAG = "AdBlockVpn"
        const val ACTION_START = "com.adlull.START"
        const val ACTION_STOP = "com.adlull.STOP"
        const val ACTION_RESTART = "com.adlull.RESTART"
        private const val VPN_ADDRESS = "10.111.222.2"
        private const val VPN_DNS = "10.111.222.1"
        private const val CHANNEL = "vpn"
        private const val NOTIF_ID = 1

        fun start(ctx: Context) = send(ctx, ACTION_START)
        fun stop(ctx: Context) = send(ctx, ACTION_STOP)

        private const val RESTART_DELAY_MS = 1200L
        private var restartJob: Job? = null

        /**
         * 설정이 바뀌어 다시 연결해야 할 때. 연달아 바꾸면 마지막 변경 뒤 한 번만 하고, 그 화면을 떠나도 반영된다.
         * 다시 연결하면 안드로이드가 담아 둔 이전 DNS 답도 버려져, 바뀐 설정이 바로 적용된다.
         */
        @Synchronized
        fun restartSoon(ctx: Context) {
            val app = ctx.applicationContext
            restartJob?.cancel()
            restartJob = AdlullApp.appScope.launch(Dispatchers.Main) {
                delay(RESTART_DELAY_MS)
                if (Stats.running.value) runCatching { send(app, ACTION_RESTART) }.onFailure { Log.w(TAG, "restart denied", it) }
            }
        }

        /** VPN을 다시 연결해도 DNS 캐시는 유지 */
        private val sharedCache = DnsCache()
        private const val LIST_WAIT_MS = 8_000L
        private const val RECONNECT_DELAY_MS = 1000L
        private const val MAX_RECONNECTS = 5
        /** 이만큼 버틴 연결은 정상이었다고 보고 재연결 횟수를 처음부터 다시 셈 */
        private const val STABLE_MS = 60_000L

        private fun send(ctx: Context, action: String) {
            val i = Intent(ctx, AdBlockVpnService::class.java).setAction(action)
            if (action == ACTION_STOP) ctx.startService(i) else ContextCompat.startForegroundService(ctx, i)
        }
    }

    @Volatile private var tun: ParcelFileDescriptor? = null
    private var reader: Thread? = null
    @Volatile private var out: FileOutputStream? = null
    private lateinit var upstream: Upstream
    private lateinit var engine: DnsEngine
    private val owners = ConcurrentHashMap<Int, AppOwner>()
    @Volatile private var lastNotify = 0L

    override fun onCreate() {
        super.onCreate()
        engine = DnsEngine(EngineHost(), cache = sharedCache)
        upstream = Upstream(this) { if (::engine.isInitialized) engine.requestRebind() }
        engine.start()
        java.io.File(filesDir, "dns-cache.bin").delete() // 예전 버전이 저장하던 DNS 캐시
        Diagnostics.poolInfo = {
            val lookup = engine.lookupNanos.let { if (it == Long.MAX_VALUE) "" else "(%.1fms)".format(it / 1e6) }
            "대기 중 질의 ${engine.pendingCount()}개 · 앱 조회 ${engine.ownerLookups}회$lookup · SERVFAIL ${engine.servfails}회"
        }
    }

    /** 엔진이 VPN·설정·통계에 접근하는 통로 */
    private inner class EngineHost : DnsEngine.Host {
        override fun writeToTun(packet: ByteArray) = write(packet)
        override fun match(name: String) = Stats.blocklist.match(name)
        override fun isAllowed(name: String) = Stats.blocklist.isAllowed(name)
        override fun appRulesActive() = AppRules.active.affectsBlocking
        override fun isBlocked(mask: Int, owner: AppOwner?): Boolean {
            val rule = AppRules.active.of(owner?.pkgs)
            return (mask and (Blocklist.ADS or Blocklist.USER) != 0 && rule.ads) ||
                (mask and Blocklist.TRACKERS != 0 && rule.trackers)
        }
        override fun logEnabled() = Prefs.hot.logQueries
        override fun lookupOwner(packet: UdpPacket) = ownerApp(packet)
        override fun record(name: String, qtype: Int, blocked: Boolean, owner: AppOwner?) {
            Stats.record(name, qtype, blocked, owner?.label, owner?.pkg, AppRules.active.logs(owner?.pkgs))
            if (blocked) updateNotification()
        }
        override fun servers(): List<InetSocketAddress> = upstream.servers()
        override fun raceServers(): List<InetSocketAddress> = upstream.raceServers()
        override fun cacheScope() = upstream.scope()
        override fun dohUrl() = upstream.dohUrl()
        override fun onResolved(ms: Long, fromCache: Boolean) {
            Stats.recordResolve(ms, fromCache)
            if (!fromCache) Diagnostics.latency(ms)
        }
        override fun onFailure() = Diagnostics.failure()
        override fun onEngineThread() = raisePriority()
    }

    /** 페이지를 여느라 CPU가 바쁠 때도 DNS 응답이 밀리지 않게 함 (일 자체는 아주 짧음) */
    private fun raisePriority() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Prefs.wasRunning = false
                shutDown()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                startForegroundCompat()
                if (tun != null) {
                    connect()
                } else if (starting?.isActive != true) { // 그 사이 사용자가 끔 (켜는 중이면 곧 새 설정으로 연결됨)
                    shutDown()
                    return START_NOT_STICKY
                }
            }
            // ACTION_START, 또는 시스템의 '상시 VPN'이 시작한 경우
            else -> {
                reconnects = 0
                startVpn()
            }
        }
        return START_STICKY
    }

    /** 다른 VPN이 켜지거나 사용자가 시스템 설정에서 끊음. 시스템이 다른 스레드에서 부르므로 메인으로 옮겨 처리 */
    override fun onRevoke() {
        mainHandler.post {
            Prefs.wasRunning = false
            shutDown()
        }
    }

    private fun shutDown() {
        stopVpn()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        Diagnostics.poolInfo = { "-" }
        stopVpn()
        engine.stop()
        upstream.close()
        super.onDestroy()
    }

    // ------------------------------------------------------------

    private var starting: Job? = null

    /** 차단 목록을 읽기 전에 켜면 그 사이 광고가 새므로, 목록이 준비되면 연결 (그동안은 원래 DNS를 그대로 씀) */
    private fun startVpn() {
        if (tun != null || starting?.isActive == true) return
        startForegroundCompat()
        if (FilterManager.ready.value) {
            connect()
            return
        }
        starting = AdlullApp.appScope.launch(Dispatchers.Main) {
            withTimeoutOrNull(LIST_WAIT_MS) { FilterManager.ready.first { it } }
            connect()
        }
    }

    /**
     * VPN 연결. 이미 연결돼 있으면 새 연결을 먼저 만든 뒤 이전 것을 닫는다.
     * 먼저 닫고 다시 만들면 두 작업이 겹쳐 DNS로 가는 경로가 사라지고, 인터넷이 안 될 때가 있다.
     */
    private fun connect() {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .addAddress(VPN_ADDRESS, 32)
            .addDnsServer(VPN_DNS)
            .addRoute(VPN_DNS, 32)
            // 중요: IPv6 주소를 추가하지 않은 VPN은 기본적으로 '모든 IPv6 통신을 차단'한다(안드로이드 규칙).
            // 그러면 IPv6가 기본인 모바일 데이터에서 모든 통신이 IPv4 변환(CLAT)을 거쳐 느려지고 열이 난다.
            // IPv6는 터널로 받지 않고 원래 네트워크로 그대로 나가도록 허용한다.
            .allowFamily(OsConstants.AF_INET6)
            .allowFamily(OsConstants.AF_INET)
            // allowBypass()는 넣지 말 것: VPN을 끄거나 다시 연결할 때 다른 앱의 연결이 끊기지 않고 멈춰 버려,
            // 앱이 시간 초과까지 기다린다(에뮬레이터에서 확인). 없으면 바로 끊겨서 앱이 곧바로 다시 연결한다.
            .setMtu(1500)
            .setBlocking(true)
            .setConfigureIntent(mainIntent())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)

        // 이 앱 자신(필터 다운로드, DoH)과 사용자가 제외한 앱은 VPN을 거치지 않음.
        // 제외 목록이 직전 연결과 똑같으면 안드로이드가 새로 만들지 않고 직전 네트워크를 이어 쓰는데, 그러면
        // 담아 둔 DNS 답이 남고, 껐다 바로 켰을 때는 DNS로 가는 경로가 빠져 인터넷이 막히기도 한다.
        // 이 앱을 번갈아 한 번 더 넣어(효과는 같음) 늘 새 네트워크로 연결한다.
        val twice = !Prefs.connectionFlip
        Prefs.connectionFlip = twice
        val self = if (twice) listOf(packageName, packageName) else listOf(packageName)
        (self + (Prefs.excludedApps - packageName)).forEach { // 목록끼리 더해야 중복이 남음
            try { builder.addDisallowedApplication(it) } catch (_: PackageManager.NameNotFoundException) {}
        }

        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish failed", e)
            null
        }
        if (pfd == null) { // VPN 권한 없음
            shutDown()
            return
        }
        val oldTun = tun
        val oldReader = reader
        tun = pfd
        out = FileOutputStream(pfd.fileDescriptor)
        connectedAt = SystemClock.elapsedRealtime()
        reader = Thread({ readLoop(pfd) }, "vpn-reader").also { it.start() }
        close(oldTun, oldReader)
        Stats.running.value = true
        Prefs.wasRunning = true
        Diagnostics.vpnStarts++
    }

    private fun close(tunnel: ParcelFileDescriptor?, reader: Thread?) {
        reader?.interrupt()
        runCatching { tunnel?.close() }
    }

    private fun stopVpn() {
        starting?.cancel()
        starting = null
        val oldTun = tun
        tun = null
        out = null
        close(oldTun, reader)
        reader = null
        Stats.running.value = false
        Stats.save()
    }

    /**
     * 터널에서 패킷을 읽는 루프.
     * 주의: read()가 -1(스트림 끝)을 돌려주면 다음 read()도 즉시 -1을 돌려주므로
     * 그냥 continue하면 CPU를 100% 쓰며 헛도는 문제가 생긴다(발열 원인).
     * 끝이면 루프를 빠져나와 VPN을 다시 연결하고, 0이면 잠깐 쉰다.
     */
    private fun readLoop(pfd: ParcelFileDescriptor) {
        raisePriority()
        val input = FileInputStream(pfd.fileDescriptor)
        val buf = ByteArray(32767)
        var empty = 0
        try {
            while (!Thread.currentThread().isInterrupted) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) {
                    if (++empty > 3) Thread.sleep(20)
                    continue
                }
                empty = 0
                engine.onPacket(buf, n)
            }
        } catch (e: Exception) {
            // tun이 닫히면 여기로 옴
        }
        // 직접 끈 게 아닌데 터널이 끊겼으면(네트워크 전환 등) 잠시 뒤 다시 연결
        if (!Thread.currentThread().isInterrupted && tun === pfd) {
            Diagnostics.tunnelEnds++
            mainHandler.postDelayed({ reconnect(pfd) }, RECONNECT_DELAY_MS)
        }
    }

    /**
     * 끊긴 터널을 닫고 다시 연결. 연결하자마자 계속 끊기면 깨끗이 끈다.
     * (읽는 쪽이 없는 터널을 그대로 두면 모든 앱의 DNS가 막혀 인터넷이 안 됨)
     */
    private fun reconnect(ended: ParcelFileDescriptor) {
        if (tun !== ended) return
        if (SystemClock.elapsedRealtime() - connectedAt > STABLE_MS) reconnects = 0
        if (reconnects++ < MAX_RECONNECTS) {
            Log.w(TAG, "tunnel ended, reconnecting")
            Diagnostics.autoReconnects++
            connect()
        } else {
            Log.e(TAG, "tunnel keeps ending, turning off")
            shutDown()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var reconnects = 0
    private var connectedAt = 0L

    private fun write(packet: ByteArray) {
        val o = out ?: return
        try {
            synchronized(o) { o.write(packet) }
        } catch (_: Exception) {
        }
    }

    /** 어떤 앱이 요청했는지 (Android 10 이상) */
    private fun ownerApp(pkt: UdpPacket): AppOwner? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val uid = cm.getConnectionOwnerUid(
                OsConstants.IPPROTO_UDP,
                InetSocketAddress(InetAddress.getByAddress(pkt.srcIp), pkt.srcPort),
                InetSocketAddress(InetAddress.getByAddress(pkt.dstIp), pkt.dstPort),
            )
            if (uid < 0) null else owners.getOrPut(uid) { ownerFor(uid) }
        } catch (e: Exception) {
            null
        }
    }

    private fun ownerFor(uid: Int): AppOwner {
        val pkgs = packageManager.getPackagesForUid(uid)
        if (pkgs.isNullOrEmpty()) return AppOwner(null, if (uid == 1000) "Android 시스템" else "UID $uid")
        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkgs[0], 0)).toString()
        } catch (e: Exception) {
            pkgs[0]
        }
        return AppOwner(pkgs[0], label, pkgs.asList())
    }

    // ---------------- 알림 ----------------

    private fun mainIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "광고 차단 상태", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AdBlockVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_moon)
            .setContentTitle("광고 차단 중")
            .setContentText("지금까지 ${"%,d".format(Stats.blockedNow())}개 차단")
            .setContentIntent(mainIntent())
            .addAction(0, "중지", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun startForegroundCompat() {
        try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
        }
    }

    private fun updateNotification() {
        val now = System.currentTimeMillis()
        if (now - lastNotify < 30_000) return // 알림 갱신은 30초에 한 번만
        lastNotify = now
        if (!getSystemService(PowerManager::class.java).isInteractive) return // 화면이 꺼져 있으면 볼 사람이 없음
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        } catch (_: SecurityException) {
        }
    }
}
