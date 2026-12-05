package com.example.vpnygg.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.CheckResult
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.components.ConfirmDialog
import com.example.vpnygg.ui.components.EmptyState
import com.example.vpnygg.ui.components.InfoBanner
import com.example.vpnygg.ui.components.KeyValueRow
import com.example.vpnygg.ui.components.SectionCard
import com.example.vpnygg.ui.components.StatusPill
import com.example.vpnygg.ui.components.checkStateColor
import com.example.vpnygg.ui.components.checkStateLabel
import com.example.vpnygg.ui.components.logLevelColor
import com.example.vpnygg.ui.components.logLevelLabel
import com.example.vpnygg.ui.components.modeLabel
import com.example.vpnygg.util.TextFormat

@Composable
fun DiagnosticsScreen(viewModel: AppViewModel, state: AppState, busy: Boolean) {
    val context = LocalContext.current
    val diagnostics = state.diagnostics
    var confirmWipe by remember { mutableStateOf(false) }
    val checks = listOf(
        "Yggstack запущен" to diagnostics.yggstackRunning,
        "Сеть доступна" to diagnostics.networkAvailable,
        "Yggdrasil IPv6 получен" to diagnostics.yggAddress,
        "Удалённый endpoint доступен" to diagnostics.remoteEndpoint,
        "Локальный проброс создан" to diagnostics.localMapping,
        "Локальный порт слушает" to diagnostics.localPort,
        "Runtime-конфигурация подготовлена" to diagnostics.runtimeConfig,
        "Mihomo запущен" to diagnostics.mihomoRunning,
    )
    val shareReport = {
        val report = viewModel.buildReport()
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "VPNYGG — диагностический отчёт")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        context.startActivity(Intent.createChooser(intent, "Экспорт отчёта"))
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Диагностика",
                subtitle = if (diagnostics.checkedAt > 0L) {
                    "Проверено: ${TextFormat.dateTime(diagnostics.checkedAt)}"
                } else {
                    "Проверка ещё не выполнялась"
                },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { viewModel.runDiagnostics() },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null)
                        Text("  Проверить")
                    }
                    OutlinedButton(onClick = shareReport) {
                        Icon(Icons.Filled.Share, contentDescription = null)
                        Text("  Отчёт")
                    }
                }
                if (state.runtime.mihomoState == com.example.vpnygg.data.ComponentState.ERROR) {
                    InfoBanner(state.runtime.mihomoError.ifBlank { "Mihomo в состоянии ошибки" }, isError = true)
                }
                if (state.runtime.yggState == com.example.vpnygg.data.ComponentState.ERROR) {
                    InfoBanner(state.runtime.yggError.ifBlank { "Yggstack в состоянии ошибки" }, isError = true)
                }
            }
        }

        item {
            SectionCard(title = "Проверки соединения") {
                CheckRows(checks)
                if (diagnostics.checkedAt == 0L) {
                    Text(
                        "Нажмите «Проверить», чтобы выполнить все шаги. " +
                            "Проверки используют ограниченные таймауты и не меняют конфигурацию.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            SectionCard(title = "Текущее состояние") {
                KeyValueRow("Режим", modeLabel(state.settings.mode))
                KeyValueRow("Mihomo", state.runtime.mihomoState.name)
                KeyValueRow("Yggstack", state.runtime.yggState.name)
                KeyValueRow("Yggdrasil IPv6", state.yggConfig.address, mono = true)
                KeyValueRow("Runtime-конфигурация", state.runtime.runtimeConfigPath, mono = true)
                if (state.runtime.activeForwardPorts.isNotEmpty()) {
                    val bindingsById = state.bindings.associateBy { it.id }
                    KeyValueRow(
                        "Активные локальные порты",
                        state.runtime.activeForwardPorts.entries.joinToString(", ") { (key, port) ->
                            val name = bindingsById[key]?.proxyName ?: key.substringAfter(':', key)
                            "$name=$port"
                        },
                        mono = true,
                    )
                }
            }
        }

        item {
            SectionCard(
                title = "Журнал",
                subtitle = "Секреты маскируются: ключи, UUID, токены, query-параметры",
                trailing = {
                    TextButton(onClick = { viewModel.clearLogs() }) { Text("Очистить") }
                },
            ) {
                if (state.logs.isEmpty()) {
                    EmptyState("Журнал пуст")
                }
            }
        }

        val recent = state.logs.takeLast(200).reversed()
        items(recent, key = { it.id }) { entry ->
            Column(Modifier.padding(vertical = 2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(logLevelLabel(entry.level), logLevelColor(entry.level))
                    Text(
                        "  ${TextFormat.time(entry.timestamp)} · ${entry.component}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(entry.message, style = MaterialTheme.typography.bodySmall)
                HorizontalDivider(Modifier.padding(top = 4.dp))
            }
        }

        item {
            SectionCard(title = "Данные и безопасность") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Уведомление о состоянии")
                        Text(
                            "Foreground-уведомление остаётся обязательным во время сессии. " +
                                "Настройка управляет дополнительными сообщениями.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.settings.notificationsEnabled,
                        onCheckedChange = { viewModel.setNotificationsEnabled(it) },
                    )
                }
                HorizontalDivider()
                Text(
                    "Удаление стирает подписки, ключ Yggdrasil, endpoints, привязки и журнал. " +
                        "После этого создаётся новый ключ.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = { confirmWipe = true }) {
                    Icon(Icons.Filled.Delete, contentDescription = null)
                    Text("  Удалить все данные")
                }
            }
        }
    }

    if (confirmWipe) {
        ConfirmDialog(
            title = "Удалить все данные?",
            text = "Подписки, ключ Yggdrasil, endpoints, привязки, ручные пробросы и журнал будут удалены без возможности отмены.",
            confirmLabel = "Удалить всё",
            destructive = true,
            onConfirm = { viewModel.wipeAll() },
            onDismiss = { confirmWipe = false },
        )
    }
}

@Composable
private fun CheckRows(checks: List<Pair<String, CheckResult>>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        checks.forEach { (label, result) ->
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
                    StatusPill(checkStateLabel(result.state), checkStateColor(result.state))
                }
                Text(
                    result.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (result.details.isNotBlank()) {
                    Text(result.details, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
