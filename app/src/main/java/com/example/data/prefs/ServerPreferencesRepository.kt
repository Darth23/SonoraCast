package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.serverPrefsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sonoracast_server_prefs"
)

data class ServerConfig(
    val serverName: String = DEFAULT_SERVER_NAME,
    val httpPort: Int = DEFAULT_HTTP_PORT,
    val deviceUuid: String = ""
) {
    companion object {
        const val DEFAULT_SERVER_NAME = "SonoraCast Música"
        const val DEFAULT_HTTP_PORT = 8200
    }
}

class ServerPreferencesRepository(private val context: Context) {

    private val keyServerName = stringPreferencesKey("server_name")
    private val keyHttpPort = intPreferencesKey("http_port")
    private val keyDeviceUuid = stringPreferencesKey("device_uuid")
    private val keyBootId = intPreferencesKey("boot_id")

    val configFlow: Flow<ServerConfig> = context.serverPrefsDataStore.data.map { prefs ->
        ServerConfig(
            serverName = sanitizeServerName(prefs[keyServerName].orEmpty()),
            httpPort = (prefs[keyHttpPort] ?: ServerConfig.DEFAULT_HTTP_PORT).coerceIn(1024, 65535),
            deviceUuid = prefs[keyDeviceUuid].orEmpty()
        )
    }

    suspend fun ensureAndGetConfig(): ServerConfig {
        val current = configFlow.first()
        if (current.deviceUuid.isNotBlank()) return current
        val candidateUuid = UUID.randomUUID().toString()
        val updated = context.serverPrefsDataStore.edit { prefs ->
            if (prefs[keyDeviceUuid].isNullOrBlank()) {
                prefs[keyDeviceUuid] = candidateUuid
            }
            if (prefs[keyServerName].isNullOrBlank()) {
                prefs[keyServerName] = ServerConfig.DEFAULT_SERVER_NAME
            }
            if (prefs[keyHttpPort] == null) {
                prefs[keyHttpPort] = ServerConfig.DEFAULT_HTTP_PORT
            }
        }
        return ServerConfig(
            serverName = sanitizeServerName(updated[keyServerName].orEmpty()),
            httpPort = (updated[keyHttpPort] ?: ServerConfig.DEFAULT_HTTP_PORT).coerceIn(1024, 65535),
            deviceUuid = updated[keyDeviceUuid].orEmpty()
        )
    }

    suspend fun allocateNextBootId(): Int {
        var assigned = 1
        val nowSeconds = (System.currentTimeMillis() / 1000L).and(0x7FFFFFFF).toInt().coerceAtLeast(1)
        context.serverPrefsDataStore.edit { prefs ->
            val stored = (prefs[keyBootId] ?: 0).coerceAtLeast(0)
            val nextFromStored = if (stored >= 0x7FFFFFFF) 1 else stored + 1
            assigned = if (stored == 0) {
                nowSeconds
            } else if (nowSeconds > stored && nowSeconds < 0x7FFFFFFF) {
                nowSeconds
            } else {
                nextFromStored
            }
            prefs[keyBootId] = assigned
        }
        return assigned
    }

    suspend fun updateServerName(name: String) {
        val sanitized = sanitizeServerName(name)
        context.serverPrefsDataStore.edit { prefs ->
            prefs[keyServerName] = sanitized
        }
    }

    suspend fun updateHttpPort(port: Int) {
        val safePort = port.coerceIn(1024, 65535)
        context.serverPrefsDataStore.edit { prefs ->
            prefs[keyHttpPort] = safePort
        }
    }

    companion object {
        const val MAX_SERVER_NAME_LENGTH = 64

        fun sanitizeServerName(raw: String): String {
            val cleaned = buildString(raw.length.coerceAtMost(MAX_SERVER_NAME_LENGTH)) {
                for (ch in raw) {
                    if (ch >= ' ' && ch != '\u007F') {
                        append(ch)
                    }
                }
            }.trim().take(MAX_SERVER_NAME_LENGTH)
            return cleaned.ifBlank { ServerConfig.DEFAULT_SERVER_NAME }
        }
    }
}
