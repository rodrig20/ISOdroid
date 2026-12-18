package com.rodrig20.isodroid.network

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * One SMB share. A folder share exports a directory as is; an image share
 * loop-mounts a disk image / ISO and exports the mounted filesystem.
 */
@Serializable
data class SmbShare(
    val name: String,
    val path: String,
    val type: String = TYPE_FOLDER,
    val readOnly: Boolean = true
) {
    companion object {
        const val TYPE_FOLDER = "folder"
        const val TYPE_IMAGE = "image"
        const val NAME_MAX_LEN = 32

        /** Share names are limited to characters that are safe in smb.conf and as a mount dir. */
        fun sanitizeName(value: String): String =
            value.filter { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' || it == ' ' }
                .trim()
                .take(NAME_MAX_LEN)
    }
}

/** Everything needed to start the server. An empty password means guest access. */
data class SmbConfig(
    val port: Int = DEFAULT_PORT,
    val username: String = DEFAULT_USER,
    val password: String = "",
    val shares: List<SmbShare> = emptyList(),
    /** Announce the phone in the Windows "Network" folder (WS-Discovery). */
    val discoveryEnabled: Boolean = true,
    /** Computer name shown in that folder. */
    val deviceName: String = defaultDeviceName()
) {
    val isGuest: Boolean get() = password.isEmpty()

    companion object {
        const val DEFAULT_PORT = 445
        const val DEFAULT_USER = "isodroid"

        fun defaultDeviceName(): String = WsDiscovery.sanitizeHostName(android.os.Build.MODEL ?: "")
    }
}

private val Context.smbDataStore: DataStore<Preferences> by preferencesDataStore(name = "smb_settings")

/** Persists the SMB configuration in its own DataStore file, apart from the USB settings. */
class SmbSettingsRepository(private val context: Context) {

    private companion object {
        val SHARES_KEY = stringPreferencesKey("shares_json")
        val USER_KEY = stringPreferencesKey("username")
        val PASSWORD_KEY = stringPreferencesKey("password")
        val PORT_KEY = intPreferencesKey("port")
        val DISCOVERY_KEY = booleanPreferencesKey("discovery_enabled")
        val DEVICE_NAME_KEY = stringPreferencesKey("device_name")
        val json = Json { ignoreUnknownKeys = true }
    }

    val configFlow: Flow<SmbConfig> = context.smbDataStore.data.map { prefs ->
        val shares = prefs[SHARES_KEY]?.let {
            try {
                json.decodeFromString<List<SmbShare>>(it)
            } catch (_: Exception) {
                emptyList()
            }
        } ?: emptyList()
        SmbConfig(
            port = prefs[PORT_KEY] ?: SmbConfig.DEFAULT_PORT,
            username = prefs[USER_KEY] ?: SmbConfig.DEFAULT_USER,
            password = prefs[PASSWORD_KEY] ?: "",
            shares = shares,
            discoveryEnabled = prefs[DISCOVERY_KEY] ?: true,
            deviceName = prefs[DEVICE_NAME_KEY]?.takeIf { it.isNotBlank() } ?: SmbConfig.defaultDeviceName()
        )
    }

    suspend fun setDiscovery(enabled: Boolean, deviceName: String) {
        context.smbDataStore.edit {
            it[DISCOVERY_KEY] = enabled
            it[DEVICE_NAME_KEY] = WsDiscovery.sanitizeHostName(deviceName)
        }
    }

    suspend fun setShares(shares: List<SmbShare>) {
        context.smbDataStore.edit { it[SHARES_KEY] = json.encodeToString(shares) }
    }

    /**
     * First run only: gives the server a real password. The bundled SMB server
     * accepts guest logons solely under the literal user name "Guest" and refuses
     * them when the client demands signing (Windows 11 does), so a password-less
     * setup cannot be reached from Windows. Someone who later saves an empty
     * password on purpose keeps guest mode: the key then exists and is not touched.
     */
    suspend fun ensureCredentials() {
        context.smbDataStore.edit { prefs ->
            if (prefs[PASSWORD_KEY] == null) {
                val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
                val rnd = java.security.SecureRandom()
                prefs[PASSWORD_KEY] = (1..8).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
                if (prefs[USER_KEY] == null) prefs[USER_KEY] = SmbConfig.DEFAULT_USER
            }
        }
    }

    /** Username is reduced to a safe token; password may not contain line breaks. */
    suspend fun setCredentials(username: String, password: String) {
        val safeUser = username.filter { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' }
            .take(32).ifEmpty { SmbConfig.DEFAULT_USER }
        val safePass = password.filter { it >= ' ' }.take(128)
        context.smbDataStore.edit {
            it[USER_KEY] = safeUser
            it[PASSWORD_KEY] = safePass
        }
    }
}
