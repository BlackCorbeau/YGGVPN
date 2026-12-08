package com.example.vpnygg.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.vpnygg.R
import com.example.vpnygg.data.AppMode
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.ComponentState
import com.example.vpnygg.data.ProxyStatus
import com.example.vpnygg.data.RoutingMode
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.Routes
import com.example.vpnygg.ui.components.InfoBanner
import com.example.vpnygg.ui.components.KeyValueRow
import com.example.vpnygg.ui.components.SectionCard
import com.example.vpnygg.ui.components.StatusPill
import com.example.vpnygg.ui.components.componentStateColor
import com.example.vpnygg.ui.components.componentStateLabel
import com.example.vpnygg.ui.components.modeDescription
import com.example.vpnygg.ui.components.modeLabel
import com.example.vpnygg.util.TextFormat
import kotlinx.coroutines.delay

@Composable
fun ModeScreen(
    mode: AppMode,
    viewModel: AppViewModel,
    state: AppState,
    busy: Boolean,
    onNavigate: (String) -> Unit,
) {
    val runtime = state.runtime
    val isThisMode = runtime.mode == mode
    val running = runtime.startedAt != 0L && isThisMode
    val starting = isThisMode && (runtime.mihomoState == ComponentState.STARTING || runtime.yggState == ComponentState.STARTING)
    val error = isThisMode && (runtime.mihomoState == ComponentState.ERROR || runtime.yggState == ComponentState.ERROR)

    // Live uptime ticker (standard refresh by button is provided too).
    var tick by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(running, runtime.startedAt) {
        while (running) {
            tick = System.currentTimeMillis()
            delay(1000)
        }
    }

    val profile = state.profiles.firstOrNull { it.id == state.settings.selectedProfileId } ?: state.profiles.firstOrNull()
    val endpointCount = state.endpoints.count { it.enabled }
    val bindingCount = profile?.let { p -> state.bindings.count { it.profileId == p.id && it.enabled } } ?: 0
    val proxyStatus = when {
        runtime.selectedProxy.name.isNotBlank() -> runtime.selectedProxy
        profile?.proxies?.firstOrNull() != null -> ProxyStatus(
            name = profile.proxies.first().name,
            type = profile.proxies.first().type,
            source = "profile",
        )
        else -> ProxyStatus()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            Text(
                text = modeLabel(mode),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = modeDescription(mode),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }

        item {
            ConnectButton(
                running = running,
                starting = starting || (busy && isThisMode),
                error = error,
                enabled = !busy || running,
                onClick = {
                    if (running) viewModel.stopSession() else viewModel.startMode(mode)
                },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = when {
                    busy && !running -> "Подключение..."
                    running -> "Нажмите, чтобы отключить"
                    else -> "Нажмите, чтобы подключиться"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        item {
            SectionCard(
                title = "Статус",
                trailing = {
                    StatusPill(
                        text = statusLabel(isThisMode, runtime.mihomoState, runtime.yggState, mode),
                        color = statusColor(isThisMode, runtime.mihomoState, runtime.yggState, mode),
                    )
                },
            ) {
                if (mode != AppMode.YGGDRASIL) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Mihomo", style = MaterialTheme.typography.bodyMedium)
                        StatusPill(componentStateLabel(if (isThisMode) runtime.mihomoState else ComponentState.STOPPED), componentStateColor(if (isThisMode) runtime.mihomoState else ComponentState.STOPPED))
                    }
                }
                if (mode != AppMode.CLASH) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Yggstack", style = MaterialTheme.typography.bodyMedium)
                        StatusPill(componentStateLabel(if (isThisMode) runtime.yggState else ComponentState.STOPPED), componentStateColor(if (isThisMode) runtime.yggState else ComponentState.STOPPED))
                    }
                }

                // tick is read so the label updates every second while running.
                val uptime = if (running) {
                    @Suppress("UNUSED_EXPRESSION") tick
                    TextFormat.duration(runtime.startedAt)
                } else "—"
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Uptime", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(uptime, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    IconButton(onClick = { viewModel.refreshStatus() }, enabled = !busy) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Обновить uptime и статус")
                    }
                }

                if (isThisMode && runtime.mihomoError.isNotBlank()) InfoBanner(runtime.mihomoError, isError = true)
                if (isThisMode && runtime.yggError.isNotBlank()) InfoBanner(runtime.yggError, isError = true)
            }
        }

        if (mode != AppMode.YGGDRASIL) {
            item {
                SectionCard(title = "Режим маршрутизации") {
                    Text(
                        "Определяет, как Clash обрабатывает трафик",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.settings.routingMode == RoutingMode.RULE,
                            onClick = { viewModel.setRoutingMode(RoutingMode.RULE) },
                            label = { Text("По правилам") },
                        )
                        FilterChip(
                            selected = state.settings.routingMode == RoutingMode.GLOBAL,
                            onClick = { viewModel.setRoutingMode(RoutingMode.GLOBAL) },
                            label = { Text("Общий") },
                        )
                    }
                    val hint = when (state.settings.routingMode) {
                        RoutingMode.RULE -> "Трафик идёт по правилам подписки/конфига."
                        RoutingMode.GLOBAL -> "Весь трафик идёт через прокси (глобальный режим)."
                    }
                    Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item {
                SectionCard(
                    title = "Прокси",
                    subtitle = if (profile != null) "Профиль: ${profile.name} · нажмите для списка" else "Текущий узел и задержка · нажмите для списка",
                    onClick = { onNavigate(Routes.PROXIES) },
                ) {
                    if (profile == null) {
                        Text("Подписка не выбрана", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { onNavigate(Routes.PROFILES) }) { Text("Добавить подписку") }
                    } else {
                        KeyValueRow("Активный профиль", profile.name)
                        val shownName = proxyStatus.name.ifBlank { profile.proxies.firstOrNull()?.name.orEmpty() }
                        KeyValueRow("Прокси", shownName.ifBlank { "не определён" })
                        if (proxyStatus.group.isNotBlank() && proxyStatus.group != shownName) {
                            KeyValueRow("Группа", proxyStatus.group)
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Задержка (ping)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    formatDelay(proxyStatus.delayMs),
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = delayColor(proxyStatus.delayMs),
                                )
                            }
                            TextButton(onClick = { viewModel.refreshStatus() }, enabled = !busy) {
                                Icon(Icons.Filled.Refresh, contentDescription = null)
                                Text(" Обновить")
                            }
                        }
                        val checked = proxyStatus.checkedAt
                        if (checked > 0L) {
                            Text(
                                "Проверено: ${TextFormat.dateTime(checked)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (shownName.equals("DIRECT", true)) {
                            Text(
                                "Выбран DIRECT. Нажмите «Обновить» после запуска или выберите прокси в профиле/конфигурации.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                    }
                }
            }
        }

        if (mode != AppMode.CLASH) {
            item {
                SectionCard(title = "Yggdrasil") {
                    val enabledPeers = state.yggConfig.peers.count { it.enabled }
                    KeyValueRow("IPv6", state.yggConfig.address.ifBlank { "ключ не создан" }, mono = true)
                    KeyValueRow("Пиры (настроено)", enabledPeers.toString())
                    if (isThisMode && runtime.yggState == ComponentState.RUNNING) {
                        val total = if (runtime.yggPeersTotal > 0) runtime.yggPeersTotal else enabledPeers
                        KeyValueRow("Пиры (подключено)", "${runtime.yggPeersUp} / $total")
                        val pingText = if (runtime.yggPeerLatencyMs > 0) "${runtime.yggPeerLatencyMs} мс" else "—"
                        KeyValueRow("Пинг (лучший пир)", pingText)
                    }
                    KeyValueRow("SOCKS5", if (state.yggConfig.socksEnabled) "127.0.0.1:${state.yggConfig.socksPort}" else "выключен", mono = true)
                    if (enabledPeers == 0) {
                        Text(
                            "Нет активных пиров. Добавьте публичные/свои Yggdrasil-пиры в Настройках, иначе сеть не подключится.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    } else if (isThisMode && runtime.yggState == ComponentState.RUNNING && runtime.yggPeersUp == 0) {
                        Text(
                            "Пиры настроены, но подключение ещё не установлено. Проверьте доступность пиров и нажмите «Обновить». В режиме только Ygg используется VPN-канал.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    TextButton(onClick = { onNavigate(Routes.YGG_PEERS) }) { Text("Пиры и ключ Yggdrasil") }
                    if (mode == AppMode.CLASH_VIA_YGG) {
                        KeyValueRow("Endpoints / привязки", "$endpointCount / $bindingCount")
                        TextButton(onClick = { onNavigate(Routes.ROUTES) }) { Text("Маршруты") }
                    }
                }
            }
        }

        if (mode == AppMode.CLASH) {
            item {
                SectionCard(title = "Профиль") {
                    if (profile == null) {
                        Text("Нет подписки", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { onNavigate(Routes.PROFILES) }) { Text("Открыть профили") }
                    } else {
                        KeyValueRow("Прокси в подписке", profile.proxies.size.toString())
                        KeyValueRow("Обновлён", TextFormat.dateTime(profile.lastUpdate))
                        TextButton(onClick = { onNavigate(Routes.PROFILES) }) { Text("Профили") }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun ConnectButton(
    running: Boolean,
    starting: Boolean,
    error: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val accent = when {
        error -> MaterialTheme.colorScheme.error
        running -> Color(0xFF35D07F)
        starting -> Color(0xFFF2B94B)
        else -> Color(0xFF5B6B7A)
    }
    val glow = accent.copy(alpha = 0.28f)
    val transition = rememberInfiniteTransition(label = "connect")
    val pulse by transition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Reverse),
        label = "pulse",
    )
    val spin by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(2200, easing = LinearEasing), RepeatMode.Restart),
        label = "spin",
    )
    val haloAlpha by transition.animateFloat(
        initialValue = 0.15f,
        targetValue = 0.45f,
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Reverse),
        label = "halo",
    )
    val scale by animateFloatAsState(if (running) 1f else 0.98f, label = "scale")

    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(240.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(color = glow.copy(alpha = if (running || starting) haloAlpha else 0.10f), radius = r * 0.98f)
            drawCircle(color = glow.copy(alpha = if (running || starting) haloAlpha * 0.7f else 0.08f), radius = r * 0.82f)
            drawCircle(
                brush = Brush.sweepGradient(
                    if (starting) listOf(accent, accent.copy(alpha = 0.1f), accent) else listOf(accent.copy(alpha = 0.6f), accent, accent.copy(alpha = 0.6f))
                ),
                radius = r * 0.72f,
                style = Stroke(width = if (starting) 8f else 5f, cap = StrokeCap.Round),
            )
        }
        // Rotating arc when starting/running gives Hiddify-like motion.
        Canvas(Modifier.size(190.dp).rotate(if (starting || running) spin else -90f)) {
            drawArc(
                color = accent,
                startAngle = -90f,
                sweepAngle = if (starting) 120f else 300f,
                useCenter = false,
                style = Stroke(width = 8f, cap = StrokeCap.Round),
            )
        }
        Surface(
            modifier = Modifier
                .size(168.dp)
                .scale(if (running || starting) pulse else scale)
                .clip(CircleShape)
                .clickable(enabled = enabled, indication = null, interactionSource = remember { MutableInteractionSource() }, onClick = onClick),
            shape = CircleShape,
            color = Color(0xFF081414),
            tonalElevation = 6.dp,
            shadowElevation = 10.dp,
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Image(
                    painter = painterResource(R.drawable.app_icon),
                    contentDescription = if (running) "Отключить" else "Подключить",
                    modifier = Modifier.size(118.dp).clip(CircleShape),
                    contentScale = ContentScale.Crop,
                )
            }
        }
    }
}

private fun statusLabel(isThisMode: Boolean, mihomo: ComponentState, ygg: ComponentState, mode: AppMode): String {
    if (!isThisMode) return "Не активен"
    return when {
        mihomo == ComponentState.ERROR || ygg == ComponentState.ERROR -> "Ошибка"
        mihomo == ComponentState.RUNNING || ygg == ComponentState.RUNNING -> "Подключено"
        mihomo == ComponentState.STARTING || ygg == ComponentState.STARTING -> "Запуск"
        else -> "Отключено"
    }
}

@Composable
private fun statusColor(isThisMode: Boolean, mihomo: ComponentState, ygg: ComponentState, mode: AppMode): Color {
    if (!isThisMode) return MaterialTheme.colorScheme.onSurfaceVariant
    return when {
        mihomo == ComponentState.ERROR || ygg == ComponentState.ERROR -> MaterialTheme.colorScheme.error
        mihomo == ComponentState.RUNNING || ygg == ComponentState.RUNNING -> Color(0xFF35D07F)
        mihomo == ComponentState.STARTING || ygg == ComponentState.STARTING -> Color(0xFFF2B94B)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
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
