package com.example.vpnygg.data

import com.example.vpnygg.util.Ids
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AppRepository(
    private val store: StateStore,
    private val sanitizer: LogSanitizer = LogSanitizer(),
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(store.load())
    val state: StateFlow<AppState> = _state.asStateFlow()

    init {
        // Persist a defaults file immediately so the first run has stable storage.
        if (!store.json.encodeToString(AppState.serializer(), _state.value).isNullOrBlank()) {
            runCatching { store.save(_state.value) }
        }
    }

    fun current(): AppState = _state.value

    suspend fun mutate(transform: (AppState) -> AppState): AppState = mutex.withLock {
        val next = transform(_state.value)
        val capped = if (next.logs.size > MAX_LOGS) {
            next.copy(logs = next.logs.takeLast(MAX_LOGS))
        } else {
            next
        }
        store.save(capped)
        _state.value = capped
        capped
    }

    suspend fun log(
        component: LogComponent,
        level: LogLevel,
        message: String,
    ) {
        val entry = LogEntry(
            id = Ids.newId("log"),
            timestamp = System.currentTimeMillis(),
            component = component,
            level = level,
            message = sanitizer.sanitize(message),
        )
        mutate { state -> state.copy(logs = (state.logs + entry).takeLast(MAX_LOGS)) }
    }

    suspend fun clearLogs() = mutate { it.copy(logs = emptyList()) }

    suspend fun wipe() {
        mutex.withLock {
            store.deleteAll()
            _state.value = AppState()
            store.save(_state.value)
        }
    }

    companion object {
        const val MAX_LOGS = 400
    }
}

class LogSanitizer {
    private val longHex = Regex("\\b[0-9a-fA-F]{32,}\\b")
    private val uuid = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")
    private val urlQuery = Regex("(https?://[^\\s?]+)\\?[^\\s]+")
    private val passwordField = Regex("(?i)(password|passwd|token|secret|private[_\\- ]?key)\\s*[:=]\\s*[^\\s,;]+")

    fun sanitize(message: String): String {
        var result = message
        result = uuid.replace(result, "<uuid>")
        result = longHex.replace(result, "<hex>")
        result = urlQuery.replace(result, "$1?<скрыто>")
        result = passwordField.replace(result, "$1=<скрыто>")
        return result
    }
}

fun nowText(): String =
    SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date())
