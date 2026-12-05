package com.example.vpnygg.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.ClashProfile
import com.example.vpnygg.ui.AppViewModel
import com.example.vpnygg.ui.Routes
import com.example.vpnygg.ui.components.ConfirmDialog
import com.example.vpnygg.ui.components.EmptyState
import com.example.vpnygg.ui.components.FormDialog
import com.example.vpnygg.ui.components.InfoBanner
import com.example.vpnygg.ui.components.KeyValueRow
import com.example.vpnygg.ui.components.LabeledField
import com.example.vpnygg.ui.components.SectionCard
import com.example.vpnygg.ui.components.StatusPill
import com.example.vpnygg.util.TextFormat

@Composable
fun ProfilesScreen(
    viewModel: AppViewModel,
    state: AppState,
    onNavigate: (String) -> Unit,
) {
    var showAdd by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ClashProfile?>(null) }
    var deleteTarget by remember { mutableStateOf<ClashProfile?>(null) }
    val running = state.runtime.startedAt != 0L

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Clash / Подписки",
                subtitle = "HTTP(S)-подписки с явным списком proxies",
                trailing = {
                    IconButton(onClick = { showAdd = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Добавить подписку")
                    }
                },
            ) {
                Text(
                    "Оригинальный YAML хранится отдельно. Для режима через Yggdrasil " +
                        "формируется рабочая копия, адреса исходной подписки не изменяются.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.profiles.isEmpty()) {
                    EmptyState(
                        "Подписок пока нет",
                        hint = "Нажмите «+», укажите имя и ссылку. Поддерживается Clash/Mihomo YAML.",
                    )
                }
            }
        }

        items(state.profiles, key = { it.id }) { profile ->
            val selected = profile.id == state.settings.selectedProfileId
            val bindings = state.bindings.count { it.profileId == profile.id }
            SectionCard(
                title = profile.name,
                subtitle = "Прокси: ${profile.proxies.size} · привязок: $bindings",
                trailing = {
                    if (selected) StatusPill("Активен", MaterialTheme.colorScheme.primary)
                },
            ) {
                KeyValueRow("Последнее обновление", TextFormat.dateTime(profile.lastUpdate))
                KeyValueRow("Формат", profile.format)
                if (profile.lastError.isNotBlank()) {
                    InfoBanner("Ошибка обновления: ${profile.lastError}", isError = true)
                } else if (profile.warnings.isNotEmpty()) {
                    InfoBanner(profile.warnings.first())
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    TextButton(onClick = { onNavigate(Routes.profileDetail(profile.id)) }) {
                        Text("Открыть")
                    }
                    IconButton(onClick = { viewModel.refreshSubscription(profile.id) }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Обновить")
                    }
                    IconButton(onClick = { renameTarget = profile }) {
                        Icon(Icons.Filled.Edit, contentDescription = "Переименовать")
                    }
                    IconButton(onClick = { deleteTarget = profile }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Удалить")
                    }
                    Column(Modifier.weight(1f)) {}
                    if (!selected) {
                        TextButton(
                            onClick = { viewModel.selectProfile(profile.id) },
                            enabled = !running,
                        ) {
                            Text("Выбрать")
                        }
                    }
                }
            }
        }
    }

    if (showAdd) {
        AddSubscriptionDialog(
            onDismiss = { showAdd = false },
            onConfirm = { name, url ->
                showAdd = false
                viewModel.addSubscription(name, url)
            },
        )
    }

    renameTarget?.let { profile ->
        RenameProfileDialog(
            profile = profile,
            onDismiss = { renameTarget = null },
            onConfirm = { name ->
                renameTarget = null
                viewModel.renameSubscription(profile.id, name)
            },
        )
    }

    deleteTarget?.let { profile ->
        ConfirmDialog(
            title = "Удалить профиль?",
            text = "Профиль «${profile.name}» и связанные с ним привязки будут удалены.",
            confirmLabel = "Удалить",
            destructive = true,
            onConfirm = { viewModel.deleteSubscription(profile.id) },
            onDismiss = { deleteTarget = null },
        )
    }
}

@Composable
private fun AddSubscriptionDialog(onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    FormDialog(
        title = "Новая подписка",
        confirmLabel = "Загрузить",
        onConfirm = { onConfirm(name, url) },
        onDismiss = onDismiss,
        confirmEnabled = url.isNotBlank(),
    ) {
        LabeledField(
            value = name,
            onValueChange = { name = it },
            label = "Имя профиля",
            placeholder = "Например, Remnawave",
        )
        LabeledField(
            value = url,
            onValueChange = { url = it },
            label = "Ссылка подписки",
            placeholder = "https://example.com/subscription",
            keyboardType = KeyboardType.Uri,
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (visible) "Скрыть" else "Показать",
                    )
                }
            },
            supportingText = "Токен ссылки хранится зашифрованным и маскируется в журнале.",
        )
    }
}

@Composable
private fun RenameProfileDialog(
    profile: ClashProfile,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf(profile.name) }
    FormDialog(
        title = "Переименовать профиль",
        confirmLabel = "Сохранить",
        onConfirm = { onConfirm(name) },
        onDismiss = onDismiss,
        confirmEnabled = name.isNotBlank(),
    ) {
        LabeledField(value = name, onValueChange = { name = it }, label = "Имя профиля")
    }
}
