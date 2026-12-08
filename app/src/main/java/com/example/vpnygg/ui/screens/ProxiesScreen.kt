package com.example.vpnygg.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.vpnygg.data.ComponentState
import com.example.vpnygg.data.CoreProxy
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.components.EmptyState
import com.example.vpnygg.ui.components.InfoBanner
import com.example.vpnygg.ui.components.SectionCard

@Composable
fun ProxiesScreen(viewModel: AppViewModel) {
    val proxies by viewModel.proxyList.collectAsStateWithLifecycle()
    val loading by viewModel.proxyListLoading.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val coreRunning = state.runtime.startedAt != 0L && state.runtime.mihomoState == ComponentState.RUNNING

    LaunchedEffect(Unit) {
        viewModel.refreshProxyList()
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Прокси",
                subtitle = if (coreRunning) "Список из запущенного Mihomo" else "Список из выбранной подписки",
                trailing = {
                    IconButton(onClick = { viewModel.refreshProxyList() }, enabled = !loading) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Обновить список")
                    }
                },
            ) {
                if (!coreRunning) {
                    InfoBanner(
                        "Mihomo не запущен: показан список из подписки. Пинг можно проверить после запуска режима с Mihomo.",
                        isError = false,
                    )
                }
                if (loading) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        CircularProgressIndicator(modifier = Modifier.padding(8.dp))
                    }
                }
            }
        }

        if (proxies.isEmpty() && !loading) {
            item {
                SectionCard(title = "Нет прокси") {
                    EmptyState(
                        "Прокси не найдены",
                        hint = "Добавьте подписку или запустите Mihomo, чтобы получить список прокси.",
                    )
                }
            }
        } else if (proxies.isNotEmpty()) {
            item {
                SectionCard(title = "Все прокси (${proxies.size})") {
                    proxies.forEachIndexed { index, proxy ->
                        ProxyRow(
                            proxy = proxy,
                            canTest = coreRunning && !busy,
                            onTest = { viewModel.testProxyDelay(proxy.name) },
                        )
                        if (index != proxies.lastIndex) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProxyRow(
    proxy: CoreProxy,
    canTest: Boolean,
    onTest: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(proxy.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            val details = listOfNotNull(
                proxy.type.takeIf { it.isNotBlank() },
                proxy.group.takeIf { it.isNotBlank() }?.let { "группа: $it" },
            ).joinToString(" • ")
            if (details.isNotBlank()) {
                Text(
                    details,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = formatDelay(proxy.delayMs),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = delayColor(proxy.delayMs),
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        IconButton(onClick = onTest, enabled = canTest) {
            Icon(Icons.Filled.Speed, contentDescription = "Проверить пинг")
        }
    }
}

private fun formatDelay(ms: Int): String = when {
    ms > 0 -> "$ms мс"
    ms == 0 -> "0 мс"
    else -> "—"
}

@Composable
private fun delayColor(ms: Int): Color = when {
    ms <= 0 -> MaterialTheme.colorScheme.onSurfaceVariant
    ms < 300 -> Color(0xFF35D07F)
    ms < 800 -> Color(0xFFF2B94B)
    else -> MaterialTheme.colorScheme.error
}
