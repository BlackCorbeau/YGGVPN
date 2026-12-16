package com.example.vpnygg.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Settings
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
import android.content.ClipData
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.vpnygg.data.AppState
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.Routes
import com.example.vpnygg.ui.components.ConfirmDialog
import com.example.vpnygg.ui.components.KeyValueRow
import com.example.vpnygg.ui.components.SectionCard
import com.example.vpnygg.util.TextFormat
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    viewModel: AppViewModel,
    state: AppState,
    busy: Boolean,
    onNavigate: (String) -> Unit,
) {
    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()
    var confirmRegenerate by remember { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = "Разделы") {
                SettingsLink("Clash / подписки", Routes.PROFILES, Icons.AutoMirrored.Filled.List, onNavigate)
                SettingsLink("Yggdrasil: пиры и ключ", Routes.YGG_PEERS, Icons.Filled.Key, onNavigate)
                SettingsLink("Маршруты и endpoints", Routes.ROUTES, Icons.Filled.Route, onNavigate)
                SettingsLink("Диагностика и журнал", Routes.DIAGNOSTICS, Icons.Filled.BugReport, onNavigate)
                SettingsLink(
                    "Разрешения и энергопотребление",
                    Routes.PERMISSIONS,
                    Icons.Filled.Settings,
                    onNavigate,
                )
            }
        }

        item {
            SectionCard(
                title = "Yggdrasil-идентификация",
                subtitle = "Приватный ключ в Android Keystore",
                trailing = {
                    IconButton(onClick = { confirmRegenerate = true }, enabled = state.runtime.startedAt == 0L) {
                        Icon(Icons.Filled.Key, contentDescription = "Новый ключ")
                    }
                },
            ) {
                KeyValueRow("Ваш IPv6", state.yggConfig.address, mono = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KeyValueRow(
                        "Публичный ключ",
                        TextFormat.shortAddress(state.yggConfig.publicKey, 16),
                        mono = true,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = {
                        clipboardScope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Yggdrasil public key", state.yggConfig.publicKey)))
                        }
                    }) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Скопировать ключ")
                    }
                }
            }
        }

        item {
            SectionCard(title = "Общее") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Уведомления", Modifier.weight(1f))
                    Switch(
                        checked = state.settings.notificationsEnabled,
                        onCheckedChange = { viewModel.setNotificationsEnabled(it) },
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Автоподключение", Modifier.weight(1f))
                    Switch(
                        checked = state.settings.autoReconnect,
                        onCheckedChange = {
                            // Persist through the same typed settings path.
                            viewModel.setAutoReconnect(it)
                        },
                    )
                }
                TextButton(onClick = { viewModel.runDiagnostics() }, enabled = !busy) {
                    Text("Запустить диагностику")
                }
            }
        }

        item {
            SectionCard(title = "Данные") {
                TextButton(onClick = {
                    val report = viewModel.buildReport()
                    clipboardScope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("VPNYGG report", report)))
                    }
                }) {
                    Text("Скопировать диагностический отчёт")
                }
                TextButton(onClick = { confirmWipe = true }, enabled = !busy) {
                    Icon(Icons.Filled.Delete, contentDescription = null)
                    Text("  Удалить все данные")
                }
            }
        }
    }

    if (confirmRegenerate) {
        ConfirmDialog(
            title = "Создать новый ключ?",
            text = "Текущий Yggdrasil-адрес перестанет действовать. Пиры сохранятся.",
            confirmLabel = "Создать ключ",
            destructive = true,
            onConfirm = { viewModel.regenerateIdentity() },
            onDismiss = { confirmRegenerate = false },
        )
    }
    if (confirmWipe) {
        ConfirmDialog(
            title = "Удалить все данные?",
            text = "Подписки, пиры, маршруты и ключ будут удалены. Это действие нельзя отменить.",
            confirmLabel = "Удалить",
            destructive = true,
            onConfirm = { viewModel.wipeAll() },
            onDismiss = { confirmWipe = false },
        )
    }
}

@Composable
private fun SettingsLink(
    title: String,
    destination: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onNavigate: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onNavigate(destination) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        }
        Icon(
            Icons.AutoMirrored.Filled.ArrowForward,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
