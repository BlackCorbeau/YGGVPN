package com.example.vpnygg.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.ProxyInfo
import com.example.vpnygg.data.Transport
import com.example.vpnygg.data.YggEndpoint
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.components.ConfirmDialog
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

@Composable
fun RoutesScreen(viewModel: AppViewModel, state: AppState) {
    var showAddEndpoint by remember { mutableStateOf(false) }
    var editEndpoint by remember { mutableStateOf<YggEndpoint?>(null) }
    var deleteEndpoint by remember { mutableStateOf<YggEndpoint?>(null) }
    var showAddBinding by remember { mutableStateOf(false) }
    var showMassBind by remember { mutableStateOf(false) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Маршруты через Yggdrasil",
                subtitle = "Прокси подписки → Yggdrasil-хост → локальный порт",
            ) {
                Text(
                    "В совместном режиме приложение берёт Ygg-IPv6 сервера (endpoint) и порт " +
                        "каждого прокси из подписки (как в IPv4), создаёт локальный проброс " +
                        "127.0.0.1:<порт> → [Ygg IPv6]:<порт прокси> и переписывает в конфиге " +
                        "только server/port. TLS/REALITY/SNI/auth не меняются.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(
                title = "Yggdrasil endpoints",
                subtitle = "Ygg-хосты удалённых серверов (порт берётся из подписки)",
                trailing = {
                    IconButton(onClick = { showAddEndpoint = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Добавить endpoint")
                    }
                },
            ) {
                if (state.endpoints.isEmpty()) {
                    EmptyState(
                        "Endpoints не созданы",
                        hint = "Укажите имя и Yggdrasil IPv6 удалённого сервера. " +
                            "Порт будет взят из прокси подписки автоматически.",
                    )
                } else {
                    state.endpoints.forEachIndexed { index, endpoint ->
                        if (index > 0) HorizontalDivider()
                        val activePort = state.bindings
                            .firstOrNull { it.endpointId == endpoint.id }
                            ?.let { state.runtime.activeForwardPorts[it.id] }
                            ?: state.runtime.activeForwardPorts[endpoint.id]
                            ?: endpoint.localPort
                        EndpointRow(
                            endpoint = endpoint,
                            activePort = activePort,
                            onToggle = { viewModel.toggleEndpoint(endpoint.id) },
                            onTest = { viewModel.testEndpoint(endpoint.id) },
                            onEdit = { editEndpoint = endpoint },
                            onDelete = { deleteEndpoint = endpoint },
                        )
                    }
                }
            }
        }

        item {
            SectionCard(
                title = "Привязки прокси",
                subtitle = "Один прокси можно привязать только к одному endpoint",
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = { showMassBind = true },
                            enabled = state.profiles.isNotEmpty() && state.endpoints.any { it.enabled },
                        ) { Text("Все") }
                        IconButton(
                            onClick = { showAddBinding = true },
                            enabled = state.profiles.isNotEmpty() && state.endpoints.any { it.enabled },
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = "Добавить привязку")
                        }
                    }
                },
            ) {
                if (state.profiles.isEmpty()) {
                    EmptyState("Сначала добавьте Clash-подписку", hint = "Раздел «Профили» → «+».")
                } else if (state.endpoints.isEmpty()) {
                    EmptyState("Сначала создайте endpoint", hint = "Хотя бы один включённый endpoint.")
                } else if (state.bindings.isEmpty()) {
                    EmptyState(
                        "Привязок нет",
                        hint = "Выберите прокси и endpoint. Привязку можно создать здесь или в карточке профиля.",
                    )
                } else {
                    state.bindings.forEachIndexed { index, binding ->
                        if (index > 0) HorizontalDivider()
                        val profile = state.profiles.firstOrNull { it.id == binding.profileId }
                        val endpoint = state.endpoints.firstOrNull { it.id == binding.endpointId }
                        Column(
                            Modifier.padding(vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(binding.proxyName, fontWeight = FontWeight.Medium)
                                    Text(
                                        "Профиль: ${profile?.name ?: "удалён"}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                StatusPill(
                                    mappingStatusLabel(binding.mappingStatus),
                                    mappingStatusColor(binding.mappingStatus),
                                )
                                Switch(
                                    checked = binding.enabled,
                                    onCheckedChange = { viewModel.toggleBinding(binding.id) },
                                )
                                IconButton(onClick = { viewModel.deleteBinding(binding.id) }) {
                                    Icon(Icons.Filled.Delete, contentDescription = "Удалить привязку")
                                }
                            }
                            Text(
                                endpoint?.let { "→ ${it.name}: [${it.yggIpv6}]:${it.remotePort}" }
                                    ?: "→ endpoint удалён",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (binding.note.isNotBlank()) {
                                InfoBanner(
                                    binding.note,
                                    isError = binding.mappingStatus != com.example.vpnygg.data.MappingStatus.OK,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddEndpoint) {
        EndpointDialog(
            endpoint = null,
            onDismiss = { showAddEndpoint = false },
            onConfirm = { name, ipv6, port, transport ->
                showAddEndpoint = false
                viewModel.addEndpoint(name, ipv6, port, transport)
            },
        )
    }
    editEndpoint?.let { endpoint ->
        EndpointDialog(
            endpoint = endpoint,
            onDismiss = { editEndpoint = null },
            onConfirm = { name, ipv6, port, _ ->
                editEndpoint = null
                viewModel.updateEndpoint(endpoint.id, name, ipv6, port)
            },
        )
    }
    deleteEndpoint?.let { endpoint ->
        ConfirmDialog(
            title = "Удалить endpoint?",
            text = "Привязки к «${endpoint.name}» будут помечены как «Endpoint удалён».",
            confirmLabel = "Удалить",
            destructive = true,
            onConfirm = { viewModel.deleteEndpoint(endpoint.id) },
            onDismiss = { deleteEndpoint = null },
        )
    }
    if (showAddBinding) {
        AddBindingDialog(
            state = state,
            onDismiss = { showAddBinding = false },
            onConfirm = { profileId, proxy, endpointId ->
                showAddBinding = false
                viewModel.addBinding(profileId, proxy, endpointId)
            },
        )
    }
    if (showMassBind) {
        MassBindDialog(
            state = state,
            onDismiss = { showMassBind = false },
            onConfirm = { profileId, endpointId, rebindExisting ->
                showMassBind = false
                viewModel.bindAllProxies(profileId, endpointId, rebindExisting)
            },
        )
    }
}

@Composable
private fun EndpointRow(
    endpoint: YggEndpoint,
    activePort: Int,
    onToggle: () -> Unit,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(endpoint.name, fontWeight = FontWeight.Medium)
                val portLabel = if (endpoint.remotePort > 0) ":${endpoint.remotePort}" else " · порт из подписки"
                Text(
                    "[${endpoint.yggIpv6}]$portLabel · ${endpoint.transport}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (activePort > 0) "локальный порт (legacy): 127.0.0.1:$activePort" else "локальный порт назначается при запуске",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = endpoint.enabled, onCheckedChange = { onToggle() })
            IconButton(onClick = onTest) {
                Icon(Icons.Filled.NetworkCheck, contentDescription = "Проверить", modifier = Modifier.padding(2.dp))
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Filled.Edit, contentDescription = "Изменить")
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "Удалить")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onTest) { Text("Проверить TCP") }
            if (endpoint.transport == Transport.UDP) {
                StatusPill("UDP: после проверки совместимости", MaterialTheme.colorScheme.tertiary)
            }
        }
    }
}

@Composable
private fun EndpointDialog(
    endpoint: YggEndpoint?,
    onDismiss: () -> Unit,
    onConfirm: (String, String, String, Transport) -> Unit,
) {
    var name by remember { mutableStateOf(endpoint?.name.orEmpty()) }
    var ipv6 by remember { mutableStateOf(endpoint?.yggIpv6.orEmpty()) }
    var transport by remember { mutableStateOf(endpoint?.transport ?: Transport.TCP) }
    FormDialog(
        title = if (endpoint == null) "Новый Yggdrasil endpoint" else "Изменить endpoint",
        confirmLabel = "Сохранить",
        onConfirm = { onConfirm(name, ipv6, "", transport) },
        onDismiss = onDismiss,
        confirmEnabled = name.isNotBlank() && ipv6.isNotBlank(),
    ) {
        LabeledField(
            value = name,
            onValueChange = { name = it },
            label = "Имя endpoint",
            placeholder = "Например, Remnawave Node",
        )
        LabeledField(
            value = ipv6,
            onValueChange = { ipv6 = it },
            label = "Yggdrasil IPv6 сервера",
            placeholder = "200:xxxx:xxxx:…",
            supportingText = "Ygg-адрес сервера (200::/7). Порт берётся автоматически из каждого прокси подписки (как в IPv4).",
        )
        SelectorField(
            label = "Транспорт",
            options = listOf(
                Transport.TCP to "TCP (поддерживается в MVP)",
                Transport.UDP to "UDP (после проверки совместимости)",
            ),
            selected = transport,
            onSelected = { transport = it },
        )
    }
}

@Composable
private fun AddBindingDialog(
    state: AppState,
    onDismiss: () -> Unit,
    onConfirm: (String, ProxyInfo, String) -> Unit,
) {
    val endpoints = state.endpoints.filter { it.enabled }
    var profileId by remember {
        mutableStateOf(
            state.settings.selectedProfileId.takeIf { id -> state.profiles.any { it.id == id } }
                ?: state.profiles.firstOrNull()?.id.orEmpty(),
        )
    }
    val profile = state.profiles.firstOrNull { it.id == profileId }
    var proxyKey by remember { mutableStateOf(profile?.proxies?.firstOrNull()?.stableKey.orEmpty()) }
    var endpointId by remember {
        mutableStateOf(
            state.settings.selectedEndpointId.takeIf { id -> endpoints.any { it.id == id } }
                ?: endpoints.firstOrNull()?.id.orEmpty(),
        )
    }
    LaunchedEffect(profileId) {
        proxyKey = state.profiles.firstOrNull { it.id == profileId }?.proxies?.firstOrNull()?.stableKey.orEmpty()
    }
    val proxy = profile?.proxies?.firstOrNull { it.stableKey == proxyKey }
    val alreadyBound = state.bindings.any {
        it.profileId == profileId && it.proxyStableKey == proxyKey
    }
    FormDialog(
        title = "Новая привязка",
        confirmLabel = "Привязать",
        onConfirm = {
            if (proxy != null) onConfirm(profileId, proxy, endpointId)
        },
        onDismiss = onDismiss,
        confirmEnabled = profile != null && proxy != null && endpointId.isNotBlank() && !alreadyBound,
    ) {
        SelectorField(
            label = "Clash-профиль",
            options = state.profiles.map { it.id to it.name },
            selected = profileId,
            onSelected = { profileId = it },
        )
        SelectorField(
            label = "Прокси",
            options = profile?.proxies?.map {
                it.stableKey to "${it.name} · ${it.type} · ${it.server}:${it.port}"
            }.orEmpty(),
            selected = proxyKey,
            onSelected = { proxyKey = it },
        )
        SelectorField(
            label = "Yggdrasil endpoint",
            options = endpoints.map {
                val port = if (it.remotePort > 0) ":${it.remotePort}" else ""
                it.id to "${it.name} · [${it.yggIpv6}]$port"
            },
            selected = endpointId,
            onSelected = { endpointId = it },
        )
        if (alreadyBound) {
            InfoBanner("Этот прокси уже привязан. Откройте карточку профиля, чтобы изменить привязку.")
        }
        if (proxy != null) {
            KeyValueRow("Исходный адрес прокси", "${proxy.server}:${proxy.port}", mono = true)
        }
        Text(
            "Остальные параметры (TLS, REALITY, SNI, UUID, flow, transport) сохраняются без изменений.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MassBindDialog(
    state: AppState,
    onDismiss: () -> Unit,
    onConfirm: (String, String, Boolean) -> Unit,
) {
    val endpoints = state.endpoints.filter { it.enabled }
    var profileId by remember {
        mutableStateOf(
            state.settings.selectedProfileId.takeIf { id -> state.profiles.any { it.id == id } }
                ?: state.profiles.firstOrNull()?.id.orEmpty(),
        )
    }
    var endpointId by remember {
        mutableStateOf(
            state.settings.selectedEndpointId.takeIf { id -> endpoints.any { it.id == id } }
                ?: endpoints.firstOrNull()?.id.orEmpty(),
        )
    }
    var rebindExisting by remember { mutableStateOf(false) }
    val profile = state.profiles.firstOrNull { it.id == profileId }
    val proxies = profile?.proxies.orEmpty()
    val existing = state.bindings.filter { it.profileId == profileId }
    val existingByKey = existing.associateBy { it.proxyStableKey }
    val alreadySame = proxies.count { existingByKey[it.stableKey]?.endpointId == endpointId }
    val alreadyOther = proxies.count {
        val b = existingByKey[it.stableKey]
        b != null && b.endpointId != endpointId
    }
    val unbound = proxies.count { existingByKey[it.stableKey] == null }

    FormDialog(
        title = "Привязать все прокси",
        confirmLabel = "Привязать",
        onConfirm = { onConfirm(profileId, endpointId, rebindExisting) },
        onDismiss = onDismiss,
        confirmEnabled = profile != null && endpointId.isNotBlank() && proxies.isNotEmpty(),
    ) {
        SelectorField(
            label = "Clash-профиль",
            options = state.profiles.map { it.id to "${it.name} · ${it.proxies.size} прокси" },
            selected = profileId,
            onSelected = { profileId = it },
        )
        SelectorField(
            label = "Yggdrasil endpoint",
            options = endpoints.map {
                val port = if (it.remotePort > 0) ":${it.remotePort}" else ""
                it.id to "${it.name} · [${it.yggIpv6}]$port"
            },
            selected = endpointId,
            onSelected = { endpointId = it },
        )
        Text(
            "Будет привязано к одному endpoint: для каждого прокси возьмётся свой порт из подписки " +
                "(как при IPv4). Параметры TLS/REALITY/SNI/auth не меняются.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (profile != null) {
            InfoBanner(
                "Прокси в профиле: ${proxies.size} · новых: $unbound" +
                    (if (alreadySame > 0) " · уже на этом endpoint: $alreadySame" else "") +
                    (if (alreadyOther > 0) " · на другом endpoint: $alreadyOther" else ""),
            )
        }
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
