package com.example.vpnygg.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.components.SectionCard
import com.example.vpnygg.ui.components.StatusPill
import com.example.vpnygg.util.PermissionGuide

@Composable
fun PermissionsScreen(
    viewModel: AppViewModel,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var notification by remember { mutableStateOf(PermissionGuide.notificationStatus(context)) }
    var vpn by remember { mutableStateOf(PermissionGuide.vpnStatus(context)) }
    var battery by remember { mutableStateOf(PermissionGuide.batteryStatus(context)) }
    var backgroundData by remember { mutableStateOf(PermissionGuide.backgroundDataStatus(context)) }

    fun refresh() {
        notification = PermissionGuide.notificationStatus(context)
        vpn = PermissionGuide.vpnStatus(context)
        battery = PermissionGuide.batteryStatus(context)
        backgroundData = PermissionGuide.backgroundDataStatus(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun open(intent: Intent) {
        runCatching { context.startActivity(intent) }
            .onFailure { viewModel.reportMessage("Не удалось открыть настройки: ${it.message.orEmpty()}") }
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Настройка доступа",
                subtitle = "Рекомендуется выполнить перед первым подключением",
            ) {
                Text(
                    "Приложение работает как VPN и держит фоновый сеанс. Разрешения ниже " +
                        "снижают риск обрыва совместного режима из-за экономии батареи, " +
                        "закрытых уведомлений или системных ограничений фонового трафика.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Нажимайте кнопки — система откроет нужный экран. После возврата статусы обновятся.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(title = "Обязательные разрешения") {
                PermissionRow(
                    title = "Уведомления",
                    status = notification,
                    description = "Нужны для постоянного уведомления активного VPN-сеанса.",
                    primaryLabel = "Разрешить",
                    onPrimary = {
                        viewModel.requestNotificationPermission()
                        refresh()
                    },
                    secondaryLabel = "Настройки",
                    onSecondary = { open(PermissionGuide.notificationSettingsIntent(context)) },
                )
                PermissionRow(
                    title = "VPN-подключение",
                    status = vpn,
                    description = "Системный диалог VpnService обязателен для всех режимов приложения.",
                    primaryLabel = "Разрешить",
                    onPrimary = { viewModel.requestVpnPermission() },
                    secondaryLabel = "Сведения",
                    onSecondary = { open(PermissionGuide.appDetailsIntent(context)) },
                )
            }
        }

        item {
            SectionCard(
                title = "Стабильность в фоне",
                subtitle = "Особенно важно для OEM-прошивок",
            ) {
                PermissionRow(
                    title = "Оптимизация батареи",
                    status = battery,
                    description = "Отключите оптимизацию для VPNYGG, чтобы система не замораживала Yggstack и пробросы.",
                    primaryLabel = "Исключить",
                    onPrimary = { open(PermissionGuide.batteryOptimizationIntent(context)) },
                    secondaryLabel = "Список",
                    onSecondary = { open(PermissionGuide.batteryOptimizationListIntent(context)) },
                )
                PermissionRow(
                    title = "Фоновый интернет",
                    status = backgroundData,
                    description = "Если включена экономия трафика, разрешите приложению работу в фоне.",
                    primaryLabel = "Настроить",
                    onPrimary = { open(PermissionGuide.backgroundDataIntent(context)) },
                    secondaryLabel = "Сведения",
                    onSecondary = { open(PermissionGuide.appDetailsIntent(context)) },
                )
                Text(
                    "Если у производителя есть отдельные пункты «Автозапуск», «Работа в фоне» " +
                        "или «Не закрывать приложение», включите их в сведениях о приложении.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { open(PermissionGuide.appDetailsIntent(context)) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Открыть сведения о приложении")
                }
            }
        }

        item {
            SectionCard(title = "Завершение") {
                Button(
                    onClick = { viewModel.completeOnboarding(onDone) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Перейти к приложению")
                }
                Text(
                    "Настройки можно вернуть в разделе «Настройки → Разрешения и энергопотребление».",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    status: PermissionGuide.Status,
    description: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String,
    onSecondary: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            val color = if (status.granted) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.error
            }
            StatusPill(status.label, color)
        }
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onPrimary) { Text(primaryLabel) }
            OutlinedButton(onClick = onSecondary) { Text(secondaryLabel) }
        }
    }
}
