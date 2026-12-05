package com.example.vpnygg.subscription

import com.example.vpnygg.data.AppRepository
import com.example.vpnygg.data.ClashProfile
import com.example.vpnygg.data.LogComponent
import com.example.vpnygg.data.LogLevel
import com.example.vpnygg.data.MappingStatus
import com.example.vpnygg.data.ProxyBinding
import com.example.vpnygg.data.SecretCipher
import com.example.vpnygg.util.Ids
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

class SubscriptionManager(
    private val repository: AppRepository,
    private val secretCipher: SecretCipher,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun add(name: String, url: String): Result<ClashProfile> = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        validateUrl(cleanUrl)?.let {
            repository.log(LogComponent.SUBSCRIPTION, LogLevel.ERROR, it)
            return@withContext Result.failure(IllegalArgumentException(it))
        }
        repository.log(LogComponent.SUBSCRIPTION, LogLevel.INFO, "Загрузка подписки «${name.ifBlank { "без имени" }}»")
        try {
            val loaded = load(cleanUrl)
            val text = loaded.text
            val parsed = loaded.parsed
            val profile = ClashProfile(
                id = Ids.newId("profile"),
                name = name.trim().ifBlank { "Подписка ${repository.current().profiles.size + 1}" },
                urlEncrypted = secretCipher.encrypt(cleanUrl),
                originalConfig = text,
                proxies = parsed.proxies,
                warnings = parsed.warnings,
                lastUpdate = System.currentTimeMillis(),
            )
            repository.mutate { state ->
                state.copy(
                    profiles = state.profiles + profile,
                    settings = state.settings.copy(
                        selectedProfileId = state.settings.selectedProfileId.ifBlank { profile.id },
                    ),
                )
            }
            parsed.warnings.forEach {
                repository.log(LogComponent.SUBSCRIPTION, LogLevel.WARN, it)
            }
            repository.log(
                LogComponent.SUBSCRIPTION,
                LogLevel.SUCCESS,
                "Подписка «${profile.name}» загружена: ${profile.proxies.size} прокси",
            )
            Result.success(profile)
        } catch (e: Exception) {
            val message = friendlyError(e)
            repository.log(LogComponent.SUBSCRIPTION, LogLevel.ERROR, "Не удалось добавить подписку: $message")
            Result.failure(e)
        }
    }

    suspend fun refresh(id: String): Result<ClashProfile> = withContext(Dispatchers.IO) {
        val profile = repository.current().profiles.firstOrNull { it.id == id }
            ?: return@withContext Result.failure(IllegalArgumentException("Профиль не найден"))
        val url = secretCipher.decrypt(profile.urlEncrypted)
        if (url.isBlank()) {
            val message = if (profile.urlEncrypted.isBlank()) {
                "У профиля отсутствует ссылка подписки"
            } else {
                "Ссылка подписки недоступна: ключ шифрования изменён"
            }
            markError(profile, message)
            return@withContext Result.failure(IllegalStateException(message))
        }
        validateUrl(url)?.let {
            markError(profile, it)
            return@withContext Result.failure(IllegalArgumentException(it))
        }
        repository.log(LogComponent.SUBSCRIPTION, LogLevel.INFO, "Обновление подписки «${profile.name}»")
        try {
            val loaded = load(url)
            val text = loaded.text
            val parsed = loaded.parsed
            repository.mutate { state ->
                val endpointIds = state.endpoints.map { it.id }.toSet()
                val remapped = state.bindings.map { binding ->
                    if (binding.profileId != id) binding else remap(binding, parsed, endpointIds)
                }
                state.copy(
                    profiles = state.profiles.map {
                        if (it.id == id) {
                            it.copy(
                                originalConfig = text,
                                proxies = parsed.proxies,
                                warnings = parsed.warnings,
                                lastUpdate = System.currentTimeMillis(),
                                lastError = "",
                            )
                        } else {
                            it
                        }
                    },
                    bindings = remapped,
                )
            }
            val updated = repository.current().profiles.first { it.id == id }
            val review = repository.current().bindings.count {
                it.profileId == id && it.mappingStatus != MappingStatus.OK && it.mappingStatus != MappingStatus.DISABLED
            }
            parsed.warnings.forEach {
                repository.log(LogComponent.SUBSCRIPTION, LogLevel.WARN, it)
            }
            repository.log(
                LogComponent.SUBSCRIPTION,
                LogLevel.SUCCESS,
                "Подписка «${updated.name}» обновлена. Прокси: ${updated.proxies.size}. " +
                    if (review > 0) "Привязок требуют проверки: $review" else "Все привязки сохранены.",
            )
            Result.success(updated)
        } catch (e: Exception) {
            val message = friendlyError(e)
            markError(profile, message)
            repository.log(LogComponent.SUBSCRIPTION, LogLevel.ERROR, "Обновление не применено: $message")
            Result.failure(e)
        }
    }

    suspend fun rename(id: String, newName: String): Result<Unit> {
        val clean = newName.trim()
        if (clean.isBlank()) return Result.failure(IllegalArgumentException("Имя не может быть пустым"))
        repository.mutate { state ->
            state.copy(profiles = state.profiles.map { if (it.id == id) it.copy(name = clean) else it })
        }
        return Result.success(Unit)
    }

    suspend fun delete(id: String) {
        repository.mutate { state ->
            val remaining = state.profiles.filterNot { it.id == id }
            state.copy(
                profiles = remaining,
                bindings = state.bindings.filterNot { it.profileId == id },
                settings = state.settings.copy(
                    selectedProfileId = if (state.settings.selectedProfileId == id) {
                        remaining.firstOrNull()?.id.orEmpty()
                    } else {
                        state.settings.selectedProfileId
                    },
                ),
            )
        }
        repository.log(LogComponent.SUBSCRIPTION, LogLevel.INFO, "Профиль удалён")
    }

    fun profileUrl(profile: ClashProfile): String = secretCipher.decrypt(profile.urlEncrypted)

    private suspend fun markError(profile: ClashProfile, message: String) {
        repository.mutate { state ->
            state.copy(
                profiles = state.profiles.map {
                    if (it.id == profile.id) it.copy(lastError = message) else it
                },
            )
        }
    }

    private fun remap(
        binding: ProxyBinding,
        parsed: ParsedSubscription,
        endpointIds: Set<String>,
    ): ProxyBinding {
        if (binding.endpointId !in endpointIds) {
            return binding.copy(
                mappingStatus = MappingStatus.ENDPOINT_MISSING,
                note = "Endpoint удалён",
            )
        }
        val matches = parsed.proxies.filter { it.stableKey == binding.proxyStableKey }
        return when {
            matches.isEmpty() -> binding.copy(
                mappingStatus = MappingStatus.MISSING_PROXY,
                note = "Прокси «${binding.proxyName}» исчез после обновления",
            )
            matches.size > 1 -> binding.copy(
                mappingStatus = MappingStatus.NEEDS_REVIEW,
                note = "Несколько прокси совпадают по имени и типу",
            )
            else -> {
                val proxy = matches.first()
                val changed = binding.originalServer.isNotBlank() &&
                    (binding.originalServer != proxy.server || binding.originalPort != proxy.port)
                binding.copy(
                    proxyName = proxy.name,
                    proxyFingerprint = proxy.fingerprint,
                    mappingStatus = if (changed) MappingStatus.NEEDS_REVIEW else MappingStatus.OK,
                    note = if (changed) {
                        "Адрес или порт прокси изменились после обновления — проверьте привязку"
                    } else {
                        ""
                    },
                )
            }
        }
    }

    /**
     * Downloads and parses a subscription.
     *
     * Panels such as Remnawave select the response format from the
     * `User-Agent`. With the app's own UA they return a Base64 list of
     * `vless://` links instead of Clash YAML. Mihomo is a widely recognized
     * client, so ask with its UA first; if the panel still answers with a
     * non-YAML format, retry once with another common Clash UA.
     */
    private fun load(url: String): LoadedSubscription {
        val primary = download(url, PRIMARY_USER_AGENT)
        val primaryFailure = try {
            return LoadedSubscription(primary, SubscriptionParser.parse(primary))
        } catch (e: SubscriptionParseException) {
            e
        }
        val fallback = try {
            download(url, FALLBACK_USER_AGENT)
        } catch (_: Exception) {
            throw primaryFailure
        }
        return LoadedSubscription(fallback, SubscriptionParser.parse(fallback))
    }

    private fun download(url: String, userAgent: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            // Do not advertise text/plain first: some panels honor Accept and
            // would return the Base64 link list instead of Clash YAML.
            .header("Accept", "application/yaml, text/yaml, */*;q=0.1")
            .get()
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} ${response.message}")
            }
            val body = response.body ?: throw IOException("Пустой ответ сервера")
            val length = body.contentLength()
            if (length > MAX_BYTES) throw IOException("Ответ больше 8 МБ")
            val text = body.string()
            if (text.length > MAX_BYTES) throw IOException("Ответ больше 8 МБ")
            text
        }
    }

    private data class LoadedSubscription(
        val text: String,
        val parsed: ParsedSubscription,
    )

    private fun validateUrl(url: String): String? = try {
        val parsed = java.net.URI(url)
        when {
            parsed.scheme?.lowercase() !in setOf("http", "https") ->
                "Ссылка должна начинаться с http:// или https://"
            parsed.host.isNullOrBlank() -> "В ссылке отсутствует имя сервера"
            else -> null
        }
    } catch (_: Exception) {
        "Некорректная ссылка подписки"
    }

    private fun friendlyError(error: Throwable): String {
        val text = error.message ?: error.javaClass.simpleName
        return text.take(400)
    }

    companion object {
        private const val MAX_BYTES = 8 * 1024 * 1024

        // Remnawave and similar panels key the subscription format off the
        // User-Agent. "mihomo" is the upstream core name and is recognized by
        // nearly all panels that support Clash YAML.
        private const val PRIMARY_USER_AGENT = "mihomo/1.19.0"
        private const val FALLBACK_USER_AGENT = "clash-verge/v1.7.7"
    }
}
