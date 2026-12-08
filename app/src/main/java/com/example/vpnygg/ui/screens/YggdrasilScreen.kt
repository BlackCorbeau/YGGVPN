package com.example.vpnygg.ui.screens

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.vpnygg.data.AppMode
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.ComponentState
import com.example.vpnygg.data.ManualForward
import com.example.vpnygg.data.Peer
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.components.ComponentStatusRow
import com.example.vpnygg.ui.components.ConfirmDialog
import com.example.vpnygg.ui.components.EmptyState
import com.example.vpnygg.ui.components.FormDialog
import com.example.vpnygg.ui.components.InfoBanner
import com.example.vpnygg.ui.components.KeyValueRow
import com.example.vpnygg.ui.components.LabeledField
import com.example.vpnygg.ui.components.SectionCard
import com.example.vpnygg.ui.components.StatusPill
import com.example.vpnygg.util.Validation
import kotlinx.coroutines.launch

@Composable
fun YggdrasilScreen(viewModel: AppViewModel, state: AppState, busy: Boolean) {
    val runtime = state.runtime
    val running = runtime.startedAt != 0L
    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()
    var showAddPeer by remember { mutableStateOf(false) }
    var editPeer by remember { mutableStateOf<Peer?>(null) }
    var deletePeer by remember { mutableStateOf<Peer?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var showAddForward by remember { mutableStateOf(false) }
    var confirmRegenerate by remember { mutableStateOf(false) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Yggdrasil / Yggstack",
                subtitle = "Overlay-сеть без второго VPN-интерфейса",
                trailing = {
                    StatusPill(
                        if (runtime.yggState == ComponentState.RUNNING) "Активен" else "Остановлен",
                        if (runtime.yggState == ComponentState.RUNNING) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
            ) {
                ComponentStatusRow("Yggstack", runtime.yggState)
                ComponentStatusRow("Mihomo", runtime.mihomoState)
                if (runtime.yggState == ComponentState.RUNNING) {
                    val ping = if (runtime.yggPeerLatencyMs > 0) "${runtime.yggPeerLatencyMs} мс" else "—"
                    KeyValueRow("Пинг (лучший пир)", ping)
                }
                if (runtime.yggError.isNotBlank()) {
                    InfoBanner(runtime.yggError, isError = true)
                }
                if (!viewModel.yggstackAvailable) {
                    InfoBanner(viewModel.yggstackAvailabilityError)
                }
                if (state.settings.mode != AppMode.YGGDRASIL) {
                    InfoBanner(
                        "Сейчас выбран режим «${com.example.vpnygg.ui.components.modeLabel(state.settings.mode)}». " +
                            "Кнопка ниже переключит приложение на режим «Yggdrasil» и запустит только Yggstack.",
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                            onClick = { viewModel.startYggdrasilOnly() },
                            enabled = !busy && viewModel.yggstackAvailable,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Text("  Запустить Yggstack")
                        }
                    }
                }
            }
        }

        item {
            SectionCard(
                title = "Ключ и адрес",
                subtitle = "Приватный ключ зашифрован Android Keystore",
                trailing = {
                    IconButton(onClick = { confirmRegenerate = true }, enabled = !running) {
                        Icon(Icons.Filled.Key, contentDescription = "Новый ключ")
                    }
                },
            ) {
                KeyValueRow("Yggdrasil IPv6", state.yggConfig.address, mono = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KeyValueRow(
                        "Публичный ключ",
                        state.yggConfig.publicKey,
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
                            Icon(Icons.Filled.ContentCopy, contentDescription = "Скопировать")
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
                title = "Пиры",
                subtitle = "Включено: ${state.yggConfig.peers.count { it.enabled }} из ${state.yggConfig.peers.size}",
                trailing = {
                    IconButton(onClick = { showAddPeer = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Добавить пира")
                    }
                },
            ) {
                if (state.yggConfig.peers.isEmpty()) {
                    EmptyState(
                        "Пиры не настроены",
                        hint = "Добавьте хотя бы один публичный Yggdrasil-пир, например tls://host:port.",
                    )
                } else {
                    state.yggConfig.peers.forEachIndexed { index, peer ->
                        if (index > 0) HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    peer.label.ifBlank { "Пир ${index + 1}" },
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    peer.uri,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                )
                            }
                            Switch(
                                checked = peer.enabled,
                                onCheckedChange = { viewModel.togglePeer(peer.id) },
                            )
                            IconButton(onClick = { editPeer = peer }) {
                                Icon(Icons.Filled.Edit, contentDescription = "Изменить")
                            }
                            IconButton(onClick = { deletePeer = peer }) {
                                Icon(Icons.Filled.Delete, contentDescription = "Удалить")
                            }
                        }
                    }
                }
            }
        }

        item {
            SectionCard(
                title = "SOCKS5 и DNS",
                subtitle = "Локальный SOCKS5-прокси Yggstack",
                trailing = {
                    TextButton(onClick = { showSettings = true }) { Text("Изменить") }
                },
            ) {
                KeyValueRow(
                    "SOCKS5",
                    if (state.yggConfig.socksEnabled) "127.0.0.1:${state.yggConfig.socksPort}" else "выключен",
                    mono = true,
                )
                KeyValueRow(
                    "HTTP-прокси",
                    if (state.yggConfig.httpEnabled) "127.0.0.1:${state.yggConfig.httpPort}" else "выключен",
                    mono = true,
                )
                KeyValueRow("DNS", state.yggConfig.dnsServer.ifBlank { "не задан" })
            }
        }

        item {
            SectionCard(
                title = "Ручные пробросы",
                subtitle = "TCP 127.0.0.1:<локальный порт> → удалённый адрес",
                trailing = {
                    IconButton(onClick = { showAddForward = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Добавить проброс")
                    }
                },
            ) {
                if (state.manualForwards.isEmpty()) {
                    EmptyState(
                        "Ручных пробросов нет",
                        hint = "Создайте проброс на Yggdrasil IPv6 и порт сервиса, например Xray inbound.",
                    )
                } else {
                    state.manualForwards.forEachIndexed { index, forward ->
                        if (index > 0) HorizontalDivider()
                        ManualForwardRow(
                            forward = forward,
                            yggRunning = runtime.yggState == ComponentState.RUNNING,
                            onStart = { viewModel.startManualForward(forward.id) },
                            onStop = { viewModel.stopManualForward(forward.id) },
                            onDelete = { viewModel.deleteManualForward(forward.id) },
                        )
                    }
                }
            }
        }
    }

    if (showAddPeer) {
        PeerDialog(
            peer = null,
            onDismiss = { showAddPeer = false },
            onConfirm = { uri, label ->
                showAddPeer = false
                viewModel.addPeer(uri, label)
            },
        )
    }
    editPeer?.let { peer ->
        PeerDialog(
            peer = peer,
            onDismiss = { editPeer = null },
            onConfirm = { uri, label ->
                editPeer = null
                viewModel.updatePeer(peer.id, uri, label)
            },
        )
    }
    deletePeer?.let { peer ->
        ConfirmDialog(
            title = "Удалить пира?",
            text = peer.label.ifBlank { peer.uri },
            confirmLabel = "Удалить",
            destructive = true,
            onConfirm = { viewModel.deletePeer(peer.id) },
            onDismiss = { deletePeer = null },
        )
    }
    if (showSettings) {
        YggSettingsDialog(
            state = state,
            onDismiss = { showSettings = false },
            onConfirm = { dns, socksEnabled, socksPort, httpEnabled, httpPort ->
                showSettings = false
                viewModel.updateYggSettings(dns, socksEnabled, socksPort, httpEnabled, httpPort)
            },
        )
    }
    if (showAddForward) {
        ManualForwardDialog(
            onDismiss = { showAddForward = false },
            onConfirm = { name, localPort, remoteAddress, remotePort ->
                showAddForward = false
                viewModel.addManualForward(name, localPort, remoteAddress, remotePort)
            },
        )
    }
    if (confirmRegenerate) {
        ConfirmDialog(
            title = "Создать новый ключ?",
            text = "Адрес Yggdrasil изменится. Пиры сохранятся.",
            confirmLabel = "Создать",
            destructive = true,
            onConfirm = { viewModel.regenerateIdentity() },
            onDismiss = { confirmRegenerate = false },
        )
    }
}

@Composable
private fun ManualForwardRow(
    forward: ManualForward,
    yggRunning: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(forward.name, fontWeight = FontWeight.Medium)
                Text(
                    "→ [${forward.remoteAddress}]:${forward.remotePort} (${forward.transport})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (forward.enabled && forward.localPort > 0) {
                        "127.0.0.1:${forward.localPort}"
                    } else if (forward.localPort > 0) {
                        "запрошен порт ${forward.localPort} (авто при запуске)"
                    } else {
                        "локальный порт: авто"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(onClick = if (forward.enabled) onStop else onStart) {
                Text(if (forward.enabled) "Стоп" else "Пуск")
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "Удалить")
            }
        }
        val isYgg = Validation.isYggdrasilIpv6(forward.remoteAddress)
        if (isYgg && !yggRunning && !forward.enabled) {
            Text(
                "Для Yggdrasil-адреса сначала запустите Yggstack.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}

@Composable
private fun PeerDialog(
    peer: Peer?,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var label by remember { mutableStateOf(peer?.label.orEmpty()) }
    var uri by remember { mutableStateOf(peer?.uri.orEmpty()) }
    FormDialog(
        title = if (peer == null) "Новый пир" else "Изменить пира",
        confirmLabel = "Сохранить",
        onConfirm = { onConfirm(uri, label) },
        onDismiss = onDismiss,
        confirmEnabled = uri.isNotBlank(),
    ) {
        LabeledField(value = label, onValueChange = { label = it }, label = "Название (необязательно)")
        LabeledField(
            value = uri,
            onValueChange = { uri = it },
            label = "Адрес пира",
            placeholder = "tls://ygg.example.org:65535",
            keyboardType = KeyboardType.Uri,
            supportingText = "Поддерживаются tcp://, tls://, quic://, ws://, wss:// или host:port.",
        )
    }
}

@Composable
private fun YggSettingsDialog(
    state: AppState,
    onDismiss: () -> Unit,
    onConfirm: (String, Boolean, String, Boolean, String) -> Unit,
) {
    var dns by remember { mutableStateOf(state.yggConfig.dnsServer) }
    var socksEnabled by remember { mutableStateOf(state.yggConfig.socksEnabled) }
    var socksPort by remember { mutableStateOf(state.yggConfig.socksPort.toString()) }
    var httpEnabled by remember { mutableStateOf(state.yggConfig.httpEnabled) }
    var httpPort by remember { mutableStateOf(state.yggConfig.httpPort.toString()) }
    FormDialog(
        title = "SOCKS5, HTTP и DNS",
        confirmLabel = "Сохранить",
        onConfirm = { onConfirm(dns, socksEnabled, socksPort, httpEnabled, httpPort) },
        onDismiss = onDismiss,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("SOCKS5-прокси", modifier = Modifier.weight(1f))
            Switch(checked = socksEnabled, onCheckedChange = { socksEnabled = it })
        }
        LabeledField(
            value = socksPort,
            onValueChange = { socksPort = it.filter(Char::isDigit) },
            label = "Порт SOCKS5",
            keyboardType = KeyboardType.Number,
            enabled = socksEnabled,
            supportingText = "Слушатель привязывается только к 127.0.0.1.",
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("HTTP-прокси", modifier = Modifier.weight(1f))
            Switch(checked = httpEnabled, onCheckedChange = { httpEnabled = it })
        }
        LabeledField(
            value = httpPort,
            onValueChange = { httpPort = it.filter(Char::isDigit) },
            label = "Порт HTTP",
            keyboardType = KeyboardType.Number,
            enabled = httpEnabled,
        )
        LabeledField(
            value = dns,
            onValueChange = { dns = it },
            label = "DNS-сервер",
            placeholder = "dns.r3v.dev:53",
            supportingText = "Оставьте пустым, чтобы не задавать DNS для SOCKS5.",
        )
    }
}

@Composable
private fun ManualForwardDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String, String, String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var localPort by remember { mutableStateOf("") }
    var remoteAddress by remember { mutableStateOf("") }
    var remotePort by remember { mutableStateOf("") }
    FormDialog(
        title = "Новый TCP-проброс",
        confirmLabel = "Создать",
        onConfirm = { onConfirm(name, localPort, remoteAddress, remotePort) },
        onDismiss = onDismiss,
        confirmEnabled = remoteAddress.isNotBlank() && remotePort.isNotBlank(),
    ) {
        LabeledField(value = name, onValueChange = { name = it }, label = "Имя проброса")
        LabeledField(
            value = remoteAddress,
            onValueChange = { remoteAddress = it },
            label = "Удалённый адрес",
            placeholder = "200:1234:… или service.example",
            supportingText = "Yggdrasil IPv6 удалённого сервера или обычное имя хоста.",
        )
        LabeledField(
            value = remotePort,
            onValueChange = { remotePort = it.filter(Char::isDigit) },
            label = "Удалённый порт",
            keyboardType = KeyboardType.Number,
        )
        LabeledField(
            value = localPort,
            onValueChange = { localPort = it.filter(Char::isDigit) },
            label = "Локальный порт (необязательно)",
            keyboardType = KeyboardType.Number,
            supportingText = "Пусто — выбрать свободный порт автоматически из 20000–29999.",
        )
    }
}
