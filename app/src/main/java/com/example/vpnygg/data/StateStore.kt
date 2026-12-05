package com.example.vpnygg.data

import android.content.Context
import kotlinx.serialization.json.Json
import java.io.File

class StateStore(context: Context) {
    private val stateFile = File(context.filesDir, "vpnygg-state.json")
    private val backupFile = File(context.filesDir, "vpnygg-state.backup.json")

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
        allowStructuredMapKeys = true
    }

    fun load(): AppState {
        if (!stateFile.exists()) return AppState()
        return try {
            val text = stateFile.readText()
            json.decodeFromString(AppState.serializer(), text)
        } catch (_: Exception) {
            try {
                if (backupFile.exists()) {
                    json.decodeFromString(AppState.serializer(), backupFile.readText())
                } else {
                    AppState()
                }
            } catch (_: Exception) {
                AppState()
            }
        }
    }

    fun save(state: AppState) {
        val text = json.encodeToString(AppState.serializer(), state)
        val temp = File(stateFile.parentFile, "${stateFile.name}.tmp")
        temp.writeText(text)
        if (stateFile.exists()) {
            stateFile.copyTo(backupFile, overwrite = true)
        }
        if (!temp.renameTo(stateFile)) {
            stateFile.writeText(text)
            temp.delete()
        }
    }

    fun deleteAll() {
        stateFile.delete()
        backupFile.delete()
    }
}
