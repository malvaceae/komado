package me.mallows.komado

import android.content.Context
import me.mallows.komado.security.DeviceSigningKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class Pairing(val deviceID: String, val fingerprint: String, val keyAlias: String)
internal data class HostEndpoint(val address: String, val port: Int) {
    val displayAddress: String
        get() {
            val host = address.removeSurrounding("[", "]")
            return if (':' in host) "[$host]:$port" else "$host:$port"
        }
}
internal data class Host(val id: String, val name: String, val address: String, val port: Int = 48365,
                         val pairing: Pairing? = null, val lastConnectedAt: Long? = null,
                         val lastConnectedEndpoint: HostEndpoint? = null) {
    val endpoint get() = HostEndpoint(address, port)
    val displayAddress get() = (lastConnectedEndpoint ?: endpoint).displayAddress
}

internal class HostStore(context: Context, preferenceName: String = "hosts") {
    private val preferences = context.applicationContext.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)

    fun load(): List<Host> = synchronized(lock) { read() }

    fun add(host: Host): Boolean = synchronized(lock) {
        val pairing = host.pairing ?: return false
        val current = read()
        if (current.any { it.id == host.id || it.pairing?.fingerprint == pairing.fingerprint }) return false
        write(current + host)
    }

    fun replaceRegistration(expected: Host, replacement: Host): Boolean = synchronized(lock) {
        if (replacement.id != expected.id || replacement.pairing == null) return false
        val current = read()
        val host = current.firstOrNull { it.id == expected.id } ?: return false
        if (!host.hasSameRegistration(expected)) return false
        val fingerprint = replacement.pairing.fingerprint
        if (host.pairing?.fingerprint != fingerprint && current.any { it.pairing?.fingerprint == fingerprint }) return false
        write(current.map { if (it.id == host.id) replacement else it })
    }

    fun recordConnection(expected: Host, endpoint: HostEndpoint, at: Long): Boolean = synchronized(lock) {
        if (at !in 1..MAX_TIMESTAMP || expected.pairing == null || !validEndpoint(endpoint)) return false
        val current = read()
        val host = current.firstOrNull { it.id == expected.id } ?: return false
        if (host.endpoint != expected.endpoint || host.pairing != expected.pairing) return false
        val connected = host.copy(lastConnectedAt = at, lastConnectedEndpoint = endpoint.takeUnless { it == host.endpoint })
        write(current.map { if (it.id == host.id) connected else it })
    }

    fun remove(expected: Host): Boolean = synchronized(lock) {
        val current = read()
        val host = current.firstOrNull { it.id == expected.id } ?: return false
        if (!host.hasSameRegistration(expected)) return false
        write(current.filterNot { it.id == host.id })
    }

    private fun Host.hasSameRegistration(expected: Host) = this == expected.copy(
        lastConnectedAt = lastConnectedAt, lastConnectedEndpoint = lastConnectedEndpoint)

    private fun read(): List<Host> {
        val stored = preferences.getString("entries", null) ?: return emptyList()
        val array = JSONArray(stored)
        val ids = mutableSetOf<String>()
        val aliases = mutableSetOf<String>()
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val id = item.getString("id")
            val name = item.getString("name")
            val address = item.getString("address")
            val port = item.getInt("port")
            require(canonicalUUID(id) && ids.add(id) && validName(name) && validAddress(address) && port in 1..65535)
            val pairing = if (item.has("pairing")) {
                val saved = item.getJSONObject("pairing")
                val result = Pairing(saved.getString("deviceID"), saved.getString("fingerprint"), saved.getString("keyAlias"))
                require(canonicalUUID(result.deviceID) && validHex(result.fingerprint) && validAlias(result.keyAlias) && aliases.add(result.keyAlias))
                DeviceSigningKey(result.keyAlias) // 保存済みの鍵がこのアプリの名前空間に属するかを初期化時に検査する。
                result
            } else null
            val lastConnectedAt = if (item.has("lastConnectedAt")) {
                require(item.get("lastConnectedAt") is Long || item.get("lastConnectedAt") is Int)
                item.getLong("lastConnectedAt").also { require(it in 1..MAX_TIMESTAMP && pairing != null) }
            } else null
            val lastConnectedEndpoint = if (item.has("lastConnectedEndpoint")) {
                val saved = item.getJSONObject("lastConnectedEndpoint")
                HostEndpoint(saved.getString("address"), saved.getInt("port")).also {
                    require(lastConnectedAt != null && validEndpoint(it))
                }
            } else null
            Host(id, name, address, port, pairing, lastConnectedAt, lastConnectedEndpoint)
        }
    }

    private fun write(hosts: List<Host>): Boolean {
        val array = JSONArray()
        val ids = mutableSetOf<String>()
        val aliases = mutableSetOf<String>()
        hosts.forEach { host ->
            require(canonicalUUID(host.id) && ids.add(host.id) && validName(host.name) && validAddress(host.address) && host.port in 1..65535)
            require(host.lastConnectedAt == null || (host.lastConnectedAt in 1..MAX_TIMESTAMP && host.pairing != null))
            val item = JSONObject().put("id", host.id).put("name", host.name).put("address", host.address).put("port", host.port)
            host.lastConnectedAt?.let { item.put("lastConnectedAt", it) }
            host.lastConnectedEndpoint?.let {
                require(host.lastConnectedAt != null && validEndpoint(it))
                item.put("lastConnectedEndpoint", JSONObject().put("address", it.address).put("port", it.port))
            }
            host.pairing?.let {
                require(canonicalUUID(it.deviceID) && validHex(it.fingerprint) && validAlias(it.keyAlias) && aliases.add(it.keyAlias))
                DeviceSigningKey(it.keyAlias)
                item.put("pairing", JSONObject().put("deviceID", it.deviceID)
                    .put("fingerprint", it.fingerprint).put("keyAlias", it.keyAlias))
            }
            array.put(item)
        }
        return preferences.edit().putString("entries", array.toString()).commit()
    }

    companion object {
        private val lock = Any()
        private const val MAX_TIMESTAMP = 253_402_300_799_999L
        fun validName(value: String) = value.length <= 256 && value.isNotBlank() && value.toByteArray(Charsets.UTF_8).size <= 256 &&
            value.none { it.isISOControl() } && String(value.toByteArray(Charsets.UTF_8), Charsets.UTF_8) == value
        fun validAddress(value: String) = value.isNotBlank() && value.length <= 253 && value.none { it.isWhitespace() || it.isISOControl() }
        private fun validEndpoint(endpoint: HostEndpoint) = validAddress(endpoint.address) && endpoint.port in 1..65535
        fun validHex(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'A'..'F' }
        private fun validAlias(value: String): Boolean {
            val prefix = "me.mallows.komado.pair."
            return value.startsWith(prefix) && canonicalUUID(value.removePrefix(prefix))
        }
        private fun canonicalUUID(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    }
}
