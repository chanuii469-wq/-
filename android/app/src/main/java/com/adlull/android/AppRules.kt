package com.adlull.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/** 앱별 세부 설정. 기본값은 모두 켜짐. */
data class AppRule(
    val ads: Boolean = true,
    val trackers: Boolean = true,
    val log: Boolean = true,
) {
    val isDefault get() = ads && trackers && log
}

/** DNS 요청마다 하는 판단에 필요한 것만 미리 계산해 둔 앱별 설정 */
class AppRuleSet(private val byPkg: Map<String, AppRule> = emptyMap()) {
    /** 앱마다 차단 여부가 다를 수 있는가 (그럴 때만 답하기 전에 앱을 알아내야 함) */
    val affectsBlocking = byPkg.values.any { !it.ads || !it.trackers }
    private val hidesLog = byPkg.values.any { !it.log }

    /** 여러 패키지가 UID를 함께 쓰면 그중 설정을 바꾼 것을 따름 */
    fun of(pkgs: List<String>?): AppRule = pkgs?.firstNotNullOfOrNull { byPkg[it] } ?: DEFAULT

    /** 기록에 남겨도 되는가. pkgs가 null이면 어느 앱인지 모르는 요청: 기록을 끈 앱일 수도 있으면 남기지 않음 */
    fun logs(pkgs: List<String>?): Boolean = if (pkgs == null) !hidesLog else of(pkgs).log

    private companion object {
        val DEFAULT = AppRule()
    }
}

object AppRules {
    private val _rules = MutableStateFlow<Map<String, AppRule>>(emptyMap())
    val rules: StateFlow<Map<String, AppRule>> = _rules

    @Volatile var active = AppRuleSet()
        private set

    private fun apply(rules: Map<String, AppRule>) {
        _rules.value = rules
        active = AppRuleSet(rules)
    }

    fun load() = apply(
        runCatching {
            val o = JSONObject(Prefs.appRulesJson ?: "{}")
            o.keys().asSequence().associateWith { k ->
                val r = o.getJSONObject(k)
                AppRule(r.optBoolean("ads", true), r.optBoolean("trackers", true), r.optBoolean("log", true))
            }
        }.getOrDefault(emptyMap())
    )

    fun set(pkg: String, rule: AppRule) {
        val m = _rules.value.toMutableMap()
        if (rule.isDefault) m.remove(pkg) else m[pkg] = rule
        apply(m)
        val o = JSONObject()
        m.forEach { (k, r) ->
            o.put(k, JSONObject().put("ads", r.ads).put("trackers", r.trackers).put("log", r.log))
        }
        Prefs.appRulesJson = o.toString()
    }
}
