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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.ClashProfile
import com.example.vpnygg.data.ProxyInfo
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.Routes
import com.example.vpnygg.ui.components.EmptyState
import com.example.vpnygg.ui.components.FormDialog
import com.example.vpnygg.ui.components.InfoBanner
import com.example.vpnygg.ui.components.KeyValueRow
import com.example.vpnygg.ui.components.LabeledField
import com.example.vpnygg.ui.components.SectionCard
import com.example.vpnygg.ui.components.SelectorField
import com.example.vpnygg.ui.components.StatusPill
import com.example.vpnygg.ui.components.mappingStatusColor
import com.example.vpnygg.ui.components.mappingStatusLabel
import com.example.vpnygg.util.TextFormat

@Composable
fun ProfileDetailScreen(
    viewModel: AppViewModel,
    state: AppState,
    profileId: String,
    onNavigate: (String) -> Unit,
) {
    val profile = state.profiles.firstOrNull { it.id == profileId }
    if (profile == null) {
        EmptyState("Профиль не найден", hint = "Вернитесь к списку подписок.", modifier = Modifier.padding(24.dp))
        return
    }
    var filter by remember { mutableStateOf("") }
    var bindTarget by remember { mutableStateOf<ProxyInfo?>(null) }
    var showMassBind by remember { mutableStateOf(false) }
    val visibleProxies = remember(profile.proxies, filter) {
        val query = filter.trim().lowercase()
        if (query.isEmpty()) {
            profile.proxies
        } else {
            profile.proxies.filter {
                it.name.lowercase().contains(query) ||
                    it.server.lowercase().contains(query) ||
                    it.type.lowercase().contains(query)
            }
        }
    }
    val bindingsByKey = remember(state.bindings, profile.id) {
        state.bindings.filter { it.profileId == profile.id }.associateBy { it.proxyStableKey }
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = profile.name,
                subtitle = "Clash/Mihomo YAML · прокси: ${profile.proxies.size}",
                trailing = {
                    IconButton(onClick = { viewModel.refreshSubscription(profile.id) }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Обновить подписку")
                    }
                },
            ) {
                KeyValueRow("Последнее обновление", TextFormat.dateTime(profile.lastUpdate))
                KeyValueRow(
                    "Привязок к Yggdrasil",
                    bindingsByKey.size.toString(),
                )
                if (profile.lastError.isNotBlank()) {
                    InfoBanner(profile.lastError, isError = true)
                }
                profile.warnings.forEach { InfoBanner(it) }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { viewModel.selectProfile(profile.id) }) {
                        Text("Сделать активным")
                    }
                    TextButton(onClick = { onNavigate(Routes.ROUTES) }) {
                        Text("Маршруты и endpoints")
                    }
                }
                TextButton(
                    onClick = { showMassBind = true },
                    enabled = state.endpoints.any { it.enabled } && profile.proxies.isNotEmpty(),
                ) {
                    Text("Привязать все прокси к endpoint")
                }
            }
        }

        item {
            LabeledField(
                value = filter,
                onValueChange = { filter = it },
                label = "Поиск по имени, типу или серверу",
                placeholder = "Введите часть названия прокси",
            )
        }

        if (visibleProxies.isEmpty()) {
            item {
                EmptyState(
                    if (profile.proxies.isEmpty()) "В профиле нет прокси" else "Ничего не найдено",
                    hint = "Проверьте подписку или измените запрос.",
                )
            }
        }

        items(visibleProxies, key = { it.stableKey }) { proxy ->
            val binding = bindingsByKey[proxy.stableKey]
            val endpoint = binding?.let { state.endpoints.firstOrNull { ep -> ep.id == it.endpointId } }
            SectionCard(
                title = proxy.name,
                subtitle = "${proxy.type} · ${proxy.network.ifBlank { "tcp" }}",
                trailing = {
                    binding?.let {
                        StatusPill(mappingStatusLabel(it.mappingStatus), mappingStatusColor(it.mappingStatus))
                    }
                },
            ) {
                KeyValueRow("Сервер", "${proxy.server}:${proxy.port}", mono = true)
                if (proxy.tls || proxy.sni.isNotBlank()) {
                    KeyValueRow(
                        "TLS / SNI",
                        buildString {
                            append(if (proxy.tls) "TLS" else "без TLS")
                            if (proxy.sni.isNotBlank()) append(" · ${proxy.sni}")
                        },
                    )
                }
                if (proxy.udp) {
                    Text(
                        "UDP включён в исходной конфигурации",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (binding != null) {
                    HorizontalDivider()
                    KeyValueRow(
                        "Yggdrasil endpoint",
                        endpoint?.let {
                            val port = if (it.remotePort > 0) ":${it.remotePort}" else " (порт из подписки)"
                            "${it.name} · [${it.yggIpv6}]$port"
                        } ?: "Endpoint удалён",
                    )
                    if (binding.note.isNotBlank()) {
                        InfoBanner(binding.note, isError = binding.mappingStatus != com.example.vpnygg.data.MappingStatus.OK)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { viewModel.deleteBinding(binding.id) }) {
                            Text("Отвязать")
                        }
                        TextButton(onClick = { onNavigate(Routes.ROUTES) }) {
                            Text("К маршрутам")
                        }
                    }
                } else {
                    TextButton(onClick = { bindTarget = proxy }) {
                        Text("Привязать к Yggdrasil endpoint")
                    }
                }
            }
        }
    }

    bindTarget?.let { proxy ->
        BindingForProxyDialog(
            proxy = proxy,
            state = state,
            onDismiss = { bindTarget = null },
            onConfirm = { endpointId ->
                bindTarget = null
                viewModel.addBinding(profile.id, proxy, endpointId)
            },
            onOpenRoutes = {
                bindTarget = null
                onNavigate(Routes.ROUTES)
            },
        )
    }
    if (showMassBind) {
        MassBindProfileDialog(
            profile = profile,
            state = state,
            onDismiss = { showMassBind = false },
            onConfirm = { endpointId, rebindExisting ->
                showMassBind = false
                viewModel.bindAllProxies(profile.id, endpointId, rebindExisting)
            },
            onOpenRoutes = {
                showMassBind = false
                onNavigate(Routes.ROUTES)
            },
        )
    }
}

@Composable
private fun BindingForProxyDialog(
    proxy: ProxyInfo,
    state: AppState,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    onOpenRoutes: () -> Unit,
) {
    val endpoints = state.endpoints.filter { it.enabled }
    if (endpoints.isEmpty()) {
        FormDialog(
            title = "Нет доступных endpoint",
            confirmLabel = "Создать endpoint",
            onConfirm = onOpenRoutes,
            onDismiss = onDismiss,
        ) {
            Text(
                "Сначала создайте Yggdrasil endpoint: имя и Yggdrasil IPv6 удалённого сервера. " +
                    "Порт будет взят из прокси подписки автоматически.",
            )
        }
        return
    }
    val initial = state.settings.selectedEndpointId.takeIf { id -> endpoints.any { it.id == id } }
        ?: endpoints.first().id
    var selected by remember { mutableStateOf(initial) }
    FormDialog(
        title = "Привязка прокси",
        confirmLabel = "Привязать",
        onConfirm = { onConfirm(selected) },
        onDismiss = onDismiss,
    ) {
        KeyValueRow("Прокси", "${proxy.name} (${proxy.type})")
        KeyValueRow("Исходный адрес", "${proxy.server}:${proxy.port}", mono = true)
        SelectorField(
            label = "Yggdrasil endpoint",
            options = endpoints.map {
                val port = if (it.remotePort > 0) ":${it.remotePort}" else ""
                it.id to "${it.name} · [${it.yggIpv6}]$port"
            },
            selected = selected,
            onSelected = { selected = it },
        )
        Text(
            "Локальный порт будет назначен автоматически при запуске. " +
                "Параметры TLS/REALITY/SNI и авторизации сохраняются.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MassBindProfileDialog(
    profile: ClashProfile,
    state: AppState,
    onDismiss: () -> Unit,
    onConfirm: (String, Boolean) -> Unit,
    onOpenRoutes: () -> Unit,
) {
    val endpoints = state.endpoints.filter { it.enabled }
    if (endpoints.isEmpty()) {
        FormDialog(
            title = "Нет доступных endpoint",
            confirmLabel = "Создать endpoint",
            onConfirm = onOpenRoutes,
            onDismiss = onDismiss,
        ) {
            Text(
                "Сначала создайте Yggdrasil endpoint: имя и Yggdrasil IPv6 удалённого сервера. " +
                    "Порт будет взят из прокси подписки автоматически.",
            )
        }
        return
    }
    val initial = state.settings.selectedEndpointId.takeIf { id -> endpoints.any { it.id == id } }
        ?: endpoints.first().id
    var selected by remember { mutableStateOf(initial) }
    var rebindExisting by remember { mutableStateOf(false) }
    val proxies = profile.proxies
    val existingByKey = state.bindings.filter { it.profileId == profile.id }.associateBy { it.proxyStableKey }
    val alreadySame = proxies.count { existingByKey[it.stableKey]?.endpointId == selected }
    val alreadyOther = proxies.count {
        val b = existingByKey[it.stableKey]
        b != null && b.endpointId != selected
    }
    val unbound = proxies.count { existingByKey[it.stableKey] == null }

    FormDialog(
        title = "Привязать все прокси",
        confirmLabel = "Привязать",
        onConfirm = { onConfirm(selected, rebindExisting) },
        onDismiss = onDismiss,
        confirmEnabled = proxies.isNotEmpty(),
    ) {
        KeyValueRow("Профиль", "${profile.name} · ${proxies.size} прокси")
        SelectorField(
            label = "Yggdrasil endpoint",
            options = endpoints.map {
                val port = if (it.remotePort > 0) ":${it.remotePort}" else ""
                it.id to "${it.name} · [${it.yggIpv6}]$port"
            },
            selected = selected,
            onSelected = { selected = it },
        )
        Text(
            "Для каждого прокси будет использован свой порт из подписки (как в IPv4). " +
                "TLS/REALITY/SNI/auth не меняются.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        InfoBanner(
            "Новых: $unbound" +
                (if (alreadySame > 0) " · уже на этом endpoint: $alreadySame" else "") +
                (if (alreadyOther > 0) " · на другом endpoint: $alreadyOther" else ""),
        )
        if (alreadyOther > 0) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Switch(checked = rebindExisting, onCheckedChange = { rebindExisting = it })
                Text(
                    "Перепривязать прокси, которые уже привязаны к другому endpoint",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
