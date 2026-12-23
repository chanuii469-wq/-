package com.adlull.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adlull.android.Prefs
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.mutableIntStateOf
import com.adlull.android.filter.Blocklist
import com.adlull.android.filter.FilterManager
import com.adlull.android.filter.UserRules
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val DOWNLOAD_FAILED = "목록을 받지 못했어요. 주소나 인터넷 연결을 확인해 주세요"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FiltersScreen(modifier: Modifier) {
    val ctx = LocalContext.current
    val subs by FilterManager.subs.collectAsStateWithLifecycle()
    val busy by FilterManager.busy.collectAsStateWithLifecycle()
    val rules by FilterManager.ruleCount.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf(false) }
    var showRules by remember { mutableStateOf(false) }
    val prefsVersion by Prefs.version.collectAsStateWithLifecycle()

    if (showRules) {
        RulesScreen(modifier, onBack = { showRules = false })
        return
    }
    val fmt = remember { SimpleDateFormat("yyyy.MM.dd HH:mm", Locale.KOREA) }

    Column(modifier.fillMaxSize()) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.height(4.dp))
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text("필터", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "차단 규칙 %,d개 사용 중".format(rules),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 글자를 크게 쓰면 버튼이 다음 줄로 내려감
                FlowRow(
                    Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Button(enabled = !busy, onClick = {
                        runToEnd(ctx) {
                            val failed = FilterManager.updateAll()
                            if (failed.isEmpty()) "필터를 업데이트했어요" else "실패: ${failed.joinToString()}"
                        }
                    }) {
                        Icon(Icons.Filled.Refresh, null); Text(" 모두 업데이트")
                    }
                    OutlinedButton(onClick = { adding = true }) { Icon(Icons.Filled.Add, null); Text(" 목록 추가") }
                }
            }
            items(subs, key = { it.id }) { s ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(s.name, Modifier.align(Alignment.CenterVertically), fontWeight = FontWeight.Bold)
                                CategoryBadge(s.category, Modifier.align(Alignment.CenterVertically))
                            }
                            if (s.description.isNotEmpty()) Text(
                                s.description, Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodySmall,
                            )
                            val info = buildList {
                                if (s.ruleCount > 0) add("규칙 %,d개".format(s.ruleCount))
                                if (s.remote) add(if (s.lastUpdated > 0) "업데이트 ${fmt.format(Date(s.lastUpdated))}" else "아직 다운로드 안 됨")
                            }.joinToString(" · ")
                            if (info.isNotEmpty()) Text(
                                info, Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (s.custom) IconButton(onClick = { applyChange(ctx) { FilterManager.remove(s.id); null } }) {
                            Icon(Icons.Filled.Delete, "삭제")
                        }
                        Switch(checked = s.enabled, enabled = !busy, onCheckedChange = { v ->
                            applyChange(ctx) { if (FilterManager.setEnabled(s.id, v)) null else DOWNLOAD_FAILED }
                        })
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth().clickable { showRules = true }) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("사용자 규칙", fontWeight = FontWeight.Bold)
                            val rulesList = remember(prefsVersion) { UserRules.parse(Prefs.userRules) }
                            Text(
                                "도메인별 차단/허용 ${rulesList.size}개 · 적용 중 ${rulesList.count { it.enabled }}개",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                    }
                }
            }
        }
    }

    if (adding) {
        var name by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("https://") }
        var category by remember { mutableIntStateOf(Blocklist.ADS) }
        AlertDialog(
            onDismissRequest = { adding = false },
            title = { Text("필터 목록 추가") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "hosts 형식이나 필터 규칙 형식(||domain^) 목록의 https:// 주소를 입력하세요.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(name, { name = it }, label = { Text("이름") }, singleLine = true)
                    OutlinedTextField(url, { url = it }, label = { Text("URL") }, singleLine = true)
                    Text("분류 (앱별 설정에서 따로 켜고 끌 수 있어요)", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(category == Blocklist.ADS, { category = Blocklist.ADS }, label = { Text("광고") })
                        FilterChip(category == Blocklist.TRACKERS, { category = Blocklist.TRACKERS }, label = { Text("추적기") })
                    }
                }
            },
            confirmButton = {
                // http:// 주소는 안드로이드가 막아서 받을 수 없음
                TextButton(enabled = url.trim().let { it.startsWith("https://") && it.length > 10 }, onClick = {
                    adding = false
                    applyChange(ctx) {
                        if (FilterManager.addCustom(name.trim(), url.trim(), category)) "목록을 추가했어요" else DOWNLOAD_FAILED
                    }
                }) { Text("추가") }
            },
            dismissButton = { TextButton(onClick = { adding = false }) { Text("취소") } },
        )
    }
}

@Composable
private fun CategoryBadge(category: Int, modifier: Modifier) {
    val (text, color) = when (category) {
        Blocklist.TRACKERS -> "추적기" to MaterialTheme.colorScheme.tertiary
        Blocklist.NONE -> "허용" to MaterialTheme.colorScheme.onSurfaceVariant
        Blocklist.USER -> "사용자" to MaterialTheme.colorScheme.secondary
        else -> "광고" to MaterialTheme.colorScheme.primary
    }
    Text(
        text,
        color = color,
        style = MaterialTheme.typography.labelSmall,
        modifier = modifier
            .border(1.dp, color, RoundedCornerShape(50))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}
