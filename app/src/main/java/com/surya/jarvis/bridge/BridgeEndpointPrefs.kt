package com.surya.jarvis.bridge

import android.content.Context
import android.content.SharedPreferences
import com.surya.jarvis.security.KeystoreCrypto
import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.util.UUID

/**
 * Encrypted local pairing endpoint configuration for the POCO Brain server on Redmi 7A.
 */
class BridgeEndpointPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("jarvis_bridge_endpoint", Context.MODE_PRIVATE)

    data class Endpoint(
        val ip: String,
        val port: Int,
        val serverId: String,
        val serverName: String,
        val authToken: String,
        val clientId: String
    ) {
        val isPaired: Boolean
            get() = ip.isNotBlank() && port in 1..65535 && authToken.isNotBlank()
    }

    var clientId: String
        get() {
            val existing = prefs.getString(KEY_CLIENT_ID, null).orEmpty()
            if (existing.isNotBlank()) return existing
            val created = "redmi-${UUID.randomUUID()}"
            prefs.edit().putString(KEY_CLIENT_ID, created).apply()
            return created
        }
        set(value) {
            prefs.edit().putString(KEY_CLIENT_ID, value.trim()).apply()
        }

    var pairedIp: String
        get() = prefs.getString(KEY_SERVER_IP, "").orEmpty().trim()
        set(value) = prefs.edit().putString(KEY_SERVER_IP, value.trim()).apply()

    var pairedPort: Int
        get() = prefs.getInt(KEY_SERVER_PORT, ProtocolConstants.DEFAULT_BRIDGE_PORT)
            .coerceIn(1, 65535)
        set(value) = prefs.edit().putInt(KEY_SERVER_PORT, value.coerceIn(1, 65535)).apply()

    var serverId: String
        get() = prefs.getString(KEY_SERVER_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SERVER_ID, value.trim()).apply()

    var serverName: String
        get() = prefs.getString(KEY_SERVER_NAME, "POCO Brain").orEmpty().ifBlank { "POCO Brain" }
        set(value) = prefs.edit().putString(KEY_SERVER_NAME, value.trim()).apply()

    var authToken: String
        get() = KeystoreCrypto.decryptBase64(prefs.getString(KEY_AUTH_TOKEN_ENC, null)).orEmpty()
        set(value) {
            if (value.isBlank()) {
                prefs.edit().remove(KEY_AUTH_TOKEN_ENC).apply()
            } else {
                prefs.edit().putString(KEY_AUTH_TOKEN_ENC, KeystoreCrypto.encryptBase64(value.trim())).apply()
            }
        }

    val isPaired: Boolean
        get() = currentEndpoint().isPaired

    fun currentEndpoint(): Endpoint = Endpoint(
        ip = pairedIp,
        port = pairedPort,
        serverId = serverId,
        serverName = serverName,
        authToken = authToken,
        clientId = clientId
    )

    fun savePairing(
        ip: String,
        port: Int,
        serverId: String,
        serverName: String,
        authToken: String
    ) {
        pairedIp = ip
        pairedPort = port
        this.serverId = serverId
        this.serverName = serverName
        this.authToken = authToken
    }

    fun updateCachedAddress(ip: String, port: Int) {
        if (ip.isBlank()) return
        pairedIp = ip
        if (port in 1..65535) pairedPort = port
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_SERVER_IP)
            .remove(KEY_SERVER_PORT)
            .remove(KEY_SERVER_ID)
            .remove(KEY_SERVER_NAME)
            .remove(KEY_AUTH_TOKEN_ENC)
            .apply()
    }

    companion object {
        private const val KEY_CLIENT_ID = "bridge_client_id"
        private const val KEY_SERVER_IP = "bridge_server_ip"
        private const val KEY_SERVER_PORT = "bridge_server_port"
        private const val KEY_SERVER_ID = "bridge_server_id"
        private const val KEY_SERVER_NAME = "bridge_server_name"
        private const val KEY_AUTH_TOKEN_ENC = "bridge_auth_token_enc"
    }
}
