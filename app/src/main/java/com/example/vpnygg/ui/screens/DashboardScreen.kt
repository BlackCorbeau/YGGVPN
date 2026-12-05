package com.example.vpnygg.ui.screens

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.vpnygg.data.AppMode
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.ComponentState
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.Routes
import com.example.vpnygg.ui.components.ComponentStatusRow
import com.example.vpnygg.ui.components.ConfirmDialog
import com.example.vpnygg.ui.components.EmptyState
import com.example.vpnygg.ui.components.InfoBanner
import com.example.vpnygg.ui.components.KeyValueRow
import com.example.vpnygg.ui.components.SectionCard
import com.example.vpnygg.ui.components.StatusPill
import com.example.vpnygg.ui.components.componentStateColor
import com.example.vpnygg.ui.components.componentStateLabel
import com.example.vpnygg.ui.components.modeDescription
import com.example.vpnygg.ui.components.modeLabel
import com.example.vpnygg.util.TextFormat
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen(
    viewModel: AppViewModel,
    state: AppState,
    busy: Boolean,
    onNavigate: (String) -> Unit,
) {
    val runtime = state.runtime
    val running = runtime.startedAt != 0L
    val selectedProfile = state.profiles.firstOrNull { it.id == state.settings.selectedProfileId }
        ?: state.profiles.firstOrNull()
    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()
    var confirmRegenerate by remember { mutableStateOf(false) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = overallTitle(state),
                subtitle = modeLabel(state.settings.mode),
                trailing = {
                    StatusPill(
                        text = overallLabel(state),
                        color = overallColor(state),
                    )
                },
            ) {
                ComponentStatusRow(
                    label = "Mihomo",
                    state = runtime.mihomoState,
                    hint = if (runtime.mihomoState == ComponentState.RUNNING) "VPN-ядро запущено" else "",
                )
                if (state.settings.mode != AppMode.CLASH) {
                    ComponentStatusRow(
                        label = "Yggstack",
                        state = runtime.yggState,
                        hint = if (runtime.yggState == ComponentState.RUNNING) {
                            "Overlay-соединение активно"
                        } else {
                            ""
                        },
                    )
                }
                if (running) {
                    HorizontalDivider()
                    KeyValueRow("Время сессии", TextFormat.duration(runtime.startedAt))
                    KeyValueRow("Активных пробросов", runtime.activeForwardPorts.size.toString())
                }
                if (runtime.mihomoError.isNotBlank()) {
                    InfoBanner(runtime.mihomoError, isError = true)
                }
                if (runtime.yggError.isNotBlank()) {
                    InfoBanner(runtime.yggError, isError = true)
                }
            }
        }

        if (state.settings.mode != AppMode.CLASH && !viewModel.yggstackAvailable) {
            item {
                InfoBanner(
                    "Ядро Yggstack не встроено в этот APK. " + viewModel.yggstackAvailabilityError,
                    isError = false,
                )
            }
        }
        if (state.settings.mode != AppMode.YGGDRASIL && !viewModel.mihomoCoreAvailable) {
            item {
                InfoBanner(
                    "Ядро Mihomo не встроено в этот APK. " + viewModel.mihomoAvailabilityError,
                    isError = false,
                )
            }
        }

        item {
            SectionCard(
                title = "Режим запуска",
                subtitle = if (running) "Остановите сессию, чтобы сменить режим" else "Выберите сценарий работы",
            ) {
                AppMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = state.settings.mode == mode,
                            onClick = { viewModel.setMode(mode) },
                            enabled = !running,
                        )
                        Column(Modifier.padding(start = 4.dp)) {
                            Text(modeLabel(mode), fontWeight = FontWeight.Medium)
                            Text(
                                modeDescription(mode),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        item {
            SectionCard(title = "Управление сессией") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (running) {
                        Button(
                            onClick = { viewModel.stopSession() },
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                        ) {
                            Icon(Icons.Filled.Stop, contentDescription = null)
                            Text("  Остановить")
                        }
                    } else {
                        Button(
                            onClick = { viewModel.startSession() },
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Text("  Запустить")
                        }
                    }
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.height(24.dp).padding(4.dp))
                    }
                }
                Text(
                    text = startHint(state.settings.mode),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(
                title = "Yggdrasil-идентификация",
                subtitle = if (state.yggConfig.address.isBlank()) {
                    "Ключ ещё не создан"
                } else {
                    "Ed25519, защищён Android Keystore"
                },
                trailing = {
                    IconButton(onClick = { confirmRegenerate = true }, enabled = !running) {
                        Icon(Icons.Filled.Key, contentDescription = "Новый ключ")
                    }
                },
            ) {
                KeyValueRow("Ваш Yggdrasil IPv6", state.yggConfig.address, mono = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KeyValueRow(
                        label = "Публичный ключ",
                        value = state.yggConfig.publicKey,
                        mono = true,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.yggConfig.publicKey.isNotBlank()) {
                        IconButton(onClick = {
                            clipboardScope.launch {
                                clipboard.setClipEntry(
                                    ClipEntry(
                                        ClipData.newPlainText(
                                            "Yggdrasil public key",
                                            state.yggConfig.publicKey,
                                        ),
                                    ),
                                )
                            }
                        }) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = "Скопировать ключ")
                        }
                    }
                }
                if (state.yggConfig.address.isNotBlank()) {
                    TextButton(onClick = {
                        clipboardScope.launch {
                            clipboard.setClipEntry(
                                ClipEntry(
                                    ClipData.newPlainText(
                                        "Yggdrasil IPv6",
                                        state.yggConfig.address,
                                    ),
                                ),
                            )
                        }
                    }) {
                        Text("Скопировать IPv6-адрес")
                    }
                }
            }
        }

        item {
            SectionCard(
                title = "Выбранный профиль Clash",
                trailing = {
                    TextButton(onClick = { onNavigate(Routes.PROFILES) }) { Text("Профили") }
                },
            ) {
                if (selectedProfile == null) {
                    EmptyState(
                        "Подписка не добавлена",
                        hint = "Добавьте Clash/Mihomo-подписку по HTTP(S)-ссылке, чтобы использовать Mihomo.",
                    )
                } else {
                    KeyValueRow("Профиль", selectedProfile.name)
                    KeyValueRow("Прокси в подписке", selectedProfile.proxies.size.toString())
                    KeyValueRow("Обновлён", TextFormat.dateTime(selectedProfile.lastUpdate))
                    if (selectedProfile.lastError.isNotBlank()) {
                        InfoBanner(selectedProfile.lastError, isError = true)
                    }
                }
            }
        }

        item {
            SectionCard(
                title = "Yggdrasil endpoints",
                subtitle = if (state.endpoints.isEmpty()) "Endpoint не создан" else
                    "Активных: ${state.endpoints.count { it.enabled }} из ${state.endpoints.size}",
                trailing = {
                    TextButton(onClick = { onNavigate(Routes.ROUTES) }) { Text("Маршруты") }
                },
            ) {
                if (state.endpoints.isEmpty()) {
                    EmptyState(
                        "Нет Yggdrasil endpoint",
                        hint = "Создайте endpoint с Yggdrasil IPv6 удалённого сервера. Порт будет взят из подписки.",
                    )
                } else {
                    state.endpoints.take(6).forEach { endpoint ->
                        val activeCount = state.bindings.count { b ->
                            b.endpointId == endpoint.id && runtime.activeForwardPorts[b.id] != null
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(endpoint.name, fontWeight = FontWeight.Medium)
                                val portLabel = if (endpoint.remotePort > 0) ":${endpoint.remotePort}" else " · порт из подписки"
                                Text(
                                    "[${endpoint.yggIpv6}]$portLabel",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    if (activeCount > 0) "пробросов: $activeCount" else "нет активных пробросов",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                StatusPill(
                                    if (!endpoint.enabled) "Выключен" else if (activeCount > 0) "Проброс" else "Ожидает",
                                    if (!endpoint.enabled) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else if (activeCount > 0) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.tertiary
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmRegenerate) {
        ConfirmDialog(
            title = "Создать новый ключ?",
            text = "Текущий Yggdrasil-адрес перестанет действовать. Пиры сохранятся, " +
                "но удалённым серверам может потребоваться обновление разрешённых ключей.",
            confirmLabel = "Создать ключ",
            destructive = true,
            onConfirm = { viewModel.regenerateIdentity() },
            onDismiss = { confirmRegenerate = false },
        )
    }
}

@Composable
private fun overallTitle(state: AppState): String {
    val runtime = state.runtime
    return when {
        runtime.mihomoState == ComponentState.ERROR -> "Требуется внимание"
        runtime.yggState == ComponentState.ERROR -> "Требуется внимание"
        runtime.startedAt != 0L && runtime.mihomoState == ComponentState.RUNNING -> "VPN-сессия активна"
        runtime.startedAt != 0L && runtime.yggState == ComponentState.RUNNING -> "Yggdrasil активен"
        runtime.startedAt != 0L -> "Запуск компонентов"
        else -> "Готово к подключению"
    }
}

@Composable
private fun overallLabel(state: AppState): String {
    val runtime = state.runtime
    return when {
        runtime.mihomoState == ComponentState.ERROR || runtime.yggState == ComponentState.ERROR -> "Ошибка"
        runtime.startedAt != 0L -> "Активно"
        else -> "Остановлено"
    }
}

@Composable
private fun overallColor(state: AppState) = when {
    state.runtime.mihomoState == ComponentState.ERROR || state.runtime.yggState == ComponentState.ERROR ->
        MaterialTheme.colorScheme.error
    state.runtime.startedAt != 0L -> componentStateColor(ComponentState.RUNNING)
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun startHint(mode: AppMode): String = when (mode) {
    AppMode.CLASH -> "Будет запущен только Mihomo с выбранной подпиской."
    AppMode.YGGDRASIL -> "Будет запущен только Yggstack: SOCKS5 и ручные TCP-пробросы."
    AppMode.CLASH_VIA_YGG ->
        "Порядок: Yggstack → локальные пробросы → проверка портов → runtime-конфигурация → Mihomo."
}
