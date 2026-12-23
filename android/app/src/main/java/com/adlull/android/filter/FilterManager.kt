package com.adlull.android.filter

import android.content.Context
import android.util.Log
import com.adlull.android.BuildConfig
import com.adlull.android.Prefs
import com.adlull.android.Stats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class FilterSub(
    val id: String,
    val name: String,
    val url: String?,          // null 또는 asset:파일명 = 앱에 내장된 목록
    val description: String = "",
    val category: Int = Blocklist.ADS,
    val enabled: Boolean = true,
    val custom: Boolean = false,
    val lastUpdated: Long = 0,
    val ruleCount: Int = 0,
    /** 서버가 준 판 번호. 다음에 받을 때 보내면 바뀌지 않은 목록은 다시 받지 않음 */
    val etag: String = "",
) {
    val remote: Boolean get() = url != null && !url.startsWith("asset:")
}

object FilterManager {
    private const val TAG = "FilterManager"
    private const val MAX_BYTES = 40L * 1024 * 1024
    /** 앱을 업데이트하면(내장 목록·해석기가 바뀔 수 있음) 항상 다시 만듦 */
    private const val CACHE_FORMAT = "v2-"
    private const val CACHE_VERSION = "$CACHE_FORMAT${BuildConfig.VERSION_CODE}"

    private val DEFAULTS = listOf(
        FilterSub("builtin_ads", "Adlull 기본 광고 목록", "asset:default_ads.txt", "앱 광고 SDK·국내외 광고 네트워크 (내장)"),
        FilterSub(
            "builtin_trackers", "Adlull 기본 추적기 목록", "asset:default_trackers.txt",
            "분석·추적 도구 (내장)", category = Blocklist.TRACKERS,
        ),
        FilterSub(
            "builtin_compat", "호환성 예외", "asset:default_compat.txt",
            "막으면 사이트 기능이 깨질 수 있는 도메인은 허용 (내장)", category = Blocklist.NONE,
        ),
        FilterSub(
            "adguard_dns", "AdGuard DNS 필터",
            "https://adguardteam.github.io/AdGuardSDNSFilter/Filters/filter.txt",
            "모바일에 최적화된 광고·추적기 목록", enabled = true,
        ),
        FilterSub(
            "listkr_dns", "List-KR DNS",
            "https://cdn.jsdelivr.net/npm/@list-kr/filterslists@latest/dist/filterslist-DNS.txt",
            "국내 웹사이트·앱의 광고와 추적기",
        ),
        FilterSub(
            "hagezi_light", "HaGeZi Light",
            "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/adblock/light.txt",
            "광고·추적기를 더 폭넓게 차단",
        ),
        FilterSub(
            "hagezi_pro_mini", "HaGeZi Pro mini (강력)",
            "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/adblock/pro.mini.txt",
            "오류 수집·원격 측정까지 차단. 일부 앱에 문제가 생길 수 있음", enabled = false,
        ),
        FilterSub(
            "stevenblack", "StevenBlack Unified hosts",
            "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
            "광고·악성코드 도메인 hosts 목록", enabled = false,
        ),
    )

    private lateinit var appCtx: Context
    private val mutex = Mutex()
    /** 자동 업데이트와 사용자의 업데이트가 겹쳐 같은 임시 파일에 섞어 쓰지 않도록 한 번에 하나씩 받음 */
    private val downloading = Mutex()

    private val _subs = MutableStateFlow<List<FilterSub>>(emptyList())
    val subs: StateFlow<List<FilterSub>> = _subs

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    /** 차단 목록을 한 번이라도 불러왔는지 (VPN은 이걸 기다렸다 켬) */
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    private val _ruleCount = MutableStateFlow(0)
    val ruleCount: StateFlow<Int> = _ruleCount

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        val subs = loadSubs()
        saveSubs(subs)
        // 목록에서 빠진 필터(이전 버전 기본 목록 등)의 파일 정리
        val keep = subs.map { "${it.id}.txt" }.toSet()
        dir().listFiles()?.filter { it.name !in keep }?.forEach { it.delete() }
    }

    private fun dir() = File(appCtx.filesDir, "filters").apply { mkdirs() }
    private fun fileFor(s: FilterSub) = File(dir(), "${s.id}.txt")

    /** 내려받아 둔 목록이 있는지 (비어 있으면 없는 것으로 보고 다시 받음) */
    private fun hasFile(s: FilterSub) = fileFor(s).length() > 0

    fun needsInitialDownload() = _subs.value.any { it.enabled && it.remote && !hasFile(it) }

    // ---------- 구독 목록 저장/불러오기 ----------
    private fun loadSubs(): List<FilterSub> {
        val json = Prefs.subscriptionsJson ?: return DEFAULTS
        return runCatching {
            val arr = JSONArray(json)
            val saved = (0 until arr.length()).map { arr.getJSONObject(it) }.map {
                FilterSub(
                    id = it.getString("id"),
                    name = it.getString("name"),
                    url = it.optString("url").ifEmpty { null },
                    description = it.optString("description"),
                    enabled = it.optBoolean("enabled", true),
                    custom = it.optBoolean("custom", false),
                    lastUpdated = it.optLong("lastUpdated"),
                    ruleCount = it.optInt("ruleCount"),
                    etag = it.optString("etag"),
                    category = it.optInt("category", Blocklist.ADS),
                )
            }.filter { it.custom || DEFAULTS.any { d -> d.id == it.id } } // 없어진 기본 목록 제거
                .map { s -> DEFAULTS.firstOrNull { it.id == s.id }?.let { d -> // 기본 목록의 이름·설명·주소는 새 버전 것을 씀
                    s.copy(
                        name = d.name, url = d.url, description = d.description, category = d.category,
                        etag = if (d.url == s.url) s.etag else "",
                    )
                } ?: s }
            // 새 버전에서 추가된 기본 목록 합치기
            saved + DEFAULTS.filter { d -> saved.none { it.id == d.id } }
        }.getOrDefault(DEFAULTS)
    }

    private fun saveSubs(list: List<FilterSub>) {
        _subs.value = list
        Prefs.subscriptionsJson = JSONArray(list.map {
            JSONObject()
                .put("id", it.id).put("name", it.name).put("url", it.url ?: "")
                .put("description", it.description).put("enabled", it.enabled)
                .put("custom", it.custom).put("lastUpdated", it.lastUpdated).put("ruleCount", it.ruleCount)
                .put("category", it.category).put("etag", it.etag)
        }).toString()
    }

    /** 자동 업데이트 중에 화면에서 바꿔도 서로의 변경을 덮어쓰지 않게 함 */
    @Synchronized
    private fun edit(f: (List<FilterSub>) -> List<FilterSub>) = saveSubs(f(_subs.value))

    private fun update(id: String, f: (FilterSub) -> FilterSub) =
        edit { list -> list.map { if (it.id == id) f(it) else it } }

    // ---------- 사용자 조작 ----------
    /** @return 목록을 받지 못했으면 false (켜 둔 채로 두고 다음 업데이트 때 다시 받음) */
    suspend fun setEnabled(id: String, enabled: Boolean): Boolean {
        update(id) { it.copy(enabled = enabled) }
        val sub = _subs.value.firstOrNull { it.id == id } ?: return true
        return busy {
            val ok = !enabled || !sub.remote || hasFile(sub) || download(sub)
            rebuild()
            ok
        }
    }

    /** @return 목록을 받지 못했으면 false */
    suspend fun addCustom(name: String, url: String, category: Int = Blocklist.ADS): Boolean {
        val id = "custom_" + System.currentTimeMillis()
        val sub = FilterSub(id, name.ifBlank { url }, url, "사용자 추가 목록", category = category, custom = true)
        edit { it + sub }
        return busy {
            val ok = download(sub)
            rebuild()
            ok
        }
    }

    suspend fun remove(id: String) {
        _subs.value.firstOrNull { it.id == id }?.let { fileFor(it).delete() }
        edit { list -> list.filterNot { it.id == id } }
        busy { rebuild() }
    }

    suspend fun setUserRules(text: String) {
        Prefs.userRules = text
        rebuild()
    }

    suspend fun setUserRuleList(rules: List<UserRule>) = setUserRules(UserRules.format(rules))

    /** 켜진 원격 목록 모두 다운로드. @return 실패한 목록 이름 */
    suspend fun updateAll(): List<String> {
        val failed = mutableListOf<String>()
        busy {
            for (s in _subs.value.filter { it.enabled && it.remote }) {
                if (!download(s)) failed += s.name
            }
            rebuild()
        }
        return failed
    }

    private suspend fun <T> busy(block: suspend () -> T): T {
        countBusy(1)
        try {
            return block()
        } finally {
            countBusy(-1)
        }
    }

    private var busyCount = 0

    /** 작업이 겹칠 수 있으므로(자동 업데이트 중에 필터를 켜는 등) 모두 끝나야 false */
    @Synchronized
    private fun countBusy(delta: Int) {
        busyCount += delta
        _busy.value = busyCount > 0
    }

    private suspend fun download(s: FilterSub): Boolean = downloading.withLock { withContext(Dispatchers.IO) { fetch(s) } }

    private fun fetch(s: FilterSub): Boolean {
        val tmp = File(dir(), "${s.id}.tmp")
        return try {
            var url = URL(s.url)
            var conn: HttpURLConnection
            var redirects = 0
            while (true) {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Adlull/1.0 (Android)")
                    if (s.etag.isNotEmpty() && hasFile(s)) setRequestProperty("If-None-Match", s.etag)
                }
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) { // 지난번 받은 것 그대로
                    conn.disconnect()
                    update(s.id) { it.copy(lastUpdated = System.currentTimeMillis()) }
                    return true
                }
                if (code in 300..399 && redirects++ < 5) {
                    url = URL(url, conn.getHeaderField("Location"))
                    conn.disconnect()
                    continue
                }
                if (code != 200) throw IllegalStateException("HTTP $code")
                break
            }
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) throw IllegalStateException("too large")
                        out.write(buf, 0, n)
                    }
                    out.fd.sync() // 저장 도중 전원이 꺼져도 깨진 파일로 바뀌지 않게 함
                }
            }
            val etag = conn.getHeaderField("ETag").orEmpty()
            conn.disconnect()
            // 규칙이 하나라도 있는지만 확인 (전체 해석은 rebuild에서 한 번만 함)
            val valid = tmp.useLines { seq -> seq.any { Blocklist.parseRule(it) != null } }
            if (!valid) throw IllegalStateException("no rules")
            // 내용이 같으면 파일을 그대로 두어 목록을 처음부터 다시 만들지 않게 함
            if (sameContent(tmp, fileFor(s))) tmp.delete() else tmp.renameTo(fileFor(s))
            update(s.id) { it.copy(lastUpdated = System.currentTimeMillis(), etag = etag) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "download failed: ${s.url}", e)
            tmp.delete()
            false
        }
    }

    private fun sameContent(a: File, b: File): Boolean {
        if (a.length() != b.length()) return false
        val x = ByteArray(1 shl 16)
        val y = ByteArray(1 shl 16)
        DataInputStream(a.inputStream()).use { p ->
            DataInputStream(b.inputStream()).use { q ->
                var left = a.length()
                while (left > 0) {
                    val n = minOf(left, x.size.toLong()).toInt()
                    p.readFully(x, 0, n)
                    q.readFully(y, 0, n)
                    if (!x.contentEquals(y)) return false
                    left -= n
                }
                return true
            }
        }
    }

    /** 지금 쓰고 있는 목록의 서명 (rebuild의 잠금 안에서만 사용) */
    private var loadedSignature: String? = null

    private fun cacheFile() = File(appCtx.filesDir, "compiled.bin")

    /** 현재 필터 구성을 나타내는 서명. 바뀌면 캐시를 다시 만든다. */
    private fun signature(): String = buildString {
        append(CACHE_VERSION)
        for (s in _subs.value.filter { it.enabled }) {
            append('|').append(s.id).append(':').append(s.category).append(':')
            append(if (s.remote) fileFor(s).let { "${it.length()}-${it.lastModified()}" } else s.url)
        }
        append('|').append(Prefs.userRules.hashCode())
    }

    /** 켜진 모든 목록 + 사용자 규칙으로 차단 목록을 다시 만듦. 바뀐 게 없으면 컴파일된 캐시를 읽음. */
    suspend fun rebuild() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val sig = signature()
            if (sig == loadedSignature) return@withContext // 바뀐 게 없음
            var cached: Blocklist? = null
            runCatching {
                DataInputStream(BufferedInputStream(cacheFile().inputStream(), 1 shl 16)).use { input ->
                    val saved = input.readUTF()
                    if (saved == sig) {
                        cached = Blocklist.readFrom(input)
                    } else if (!_ready.value && saved.startsWith(CACHE_FORMAT)) {
                        // 앱 업데이트 직후 등: 새 목록이 완성될 때까지 기존 목록으로 바로 막기 시작
                        val old = Blocklist.readFrom(input)
                        Stats.blocklist = old
                        _ruleCount.value = old.size
                        _ready.value = true
                    }
                }
            }
            val list = cached ?: compile().also { bl ->
                runCatching {
                    val tmp = File(appCtx.filesDir, "compiled.tmp")
                    FileOutputStream(tmp).use { file ->
                        val out = DataOutputStream(BufferedOutputStream(file, 1 shl 16))
                        out.writeUTF(sig)
                        bl.writeTo(out)
                        out.flush()
                        file.fd.sync()
                    }
                    tmp.renameTo(cacheFile())
                }
            }
            Stats.blocklist = list
            _ruleCount.value = list.size
            _ready.value = true
            loadedSignature = sig
        }
    }

    private fun compile(): Blocklist {
        val builder = Blocklist.Builder()
        for (s in _subs.value.filter { it.enabled }) {
            try {
                val input = if (s.url?.startsWith("asset:") == true) {
                    appCtx.assets.open(s.url.removePrefix("asset:"))
                } else {
                    fileFor(s).takeIf { it.exists() }?.inputStream()
                }
                val n = input?.use { Blocklist.parse(it, builder, s.category) } ?: continue
                if (s.ruleCount != n) update(s.id) { it.copy(ruleCount = n) }
            } catch (e: Exception) {
                Log.w(TAG, "load failed: ${s.id}", e)
            }
        }
        UserRules.activeLines(Prefs.userRules).forEach { Blocklist.parseLine(it, builder, Blocklist.USER) }
        return builder.build()
    }
}
