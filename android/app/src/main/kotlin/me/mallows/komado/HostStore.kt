package me.mallows.komado

import android.content.Context
import me.mallows.komado.security.DeviceSigningKey
import org.json.JSONArray
import org.json.JSONException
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
                         val pairing: Pairing, val lastConnectedAt: Long? = null,
                         val lastConnectedEndpoint: HostEndpoint? = null) {
    val endpoint get() = HostEndpoint(address, port)
    val displayAddress get() = (lastConnectedEndpoint ?: endpoint).displayAddress
    val registrationCode get() = pairing.deviceID.take(8).uppercase()
}

internal class HostStore(context: Context, preferenceName: String = "hosts") {
    private val preferences = context.applicationContext.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)

    class Snapshot internal constructor(
        val hosts: List<Host>,
        internal val invalid: List<Any>,
        val damagedFile: Boolean = false,
        val pending: Host? = null,
    ) {
        val hasInvalidEntries get() = damagedFile || invalid.isNotEmpty()
    }

    fun load() = snapshot().hosts

    fun snapshot(): Snapshot = synchronized(lock) {
        val stored = preferences.getString("entries", null) ?: return Snapshot(emptyList(), emptyList())
        val array = try { JSONArray(stored) } catch (_: JSONException) {
            return Snapshot(emptyList(), emptyList(), damagedFile = true)
        }
        val pendingIndex = (0 until array.length()).filter { array.optJSONObject(it)?.has("pending") == true }.singleOrNull()
        val pending = pendingIndex?.let { index ->
            val item = array.getJSONObject(index)
            if (item.opt("pending") == true) runCatching { decode(item) }.getOrNull() else null
        }
        val decoded = List(array.length()) { index ->
            val item = array.optJSONObject(index) ?: return@List null
            if (item.has("pending")) null else runCatching { decode(item) }.getOrNull()
        }
        val valid = decoded.filterNotNull()
        val ids = valid.groupingBy { it.id }.eachCount()
        val keys = valid.groupingBy { it.pairing.keyAlias }.eachCount()
        val fingerprints = valid.groupingBy { it.pairing.fingerprint }.eachCount()
        val hosts = mutableListOf<Host>()
        val invalid = mutableListOf<Any>()
        decoded.forEachIndexed { index, host ->
            if (pending != null && index == pendingIndex) return@forEachIndexed
            if (host == null || ids[host.id] != 1 || keys[host.pairing.keyAlias] != 1 || fingerprints[host.pairing.fingerprint] != 1) {
                invalid.add(array.opt(index) ?: JSONObject.NULL)
            } else hosts.add(host)
        }
        Snapshot(hosts, invalid, pending = pending)
    }

    fun stageRegistration(host: Host, replacing: Host?): Boolean = synchronized(lock) {
        val current = snapshot()
        if (current.pending != null || !host.valid()) return false
        val original = current.hosts.firstOrNull { it.id == host.id }
        if (replacing == null && original != null || replacing != null && original?.hasSameRegistration(replacing) != true) return false
        if (current.hosts.any { it.pairing.keyAlias == host.pairing.keyAlias ||
                it.id != host.id && it.pairing.fingerprint == host.pairing.fingerprint }) return false
        write(current, current.hosts, pending = host)
    }

    fun finishRegistration(host: Host, accepted: Boolean): Boolean = synchronized(lock) {
        val current = snapshot()
        if (current.pending != host) return false
        val hosts = when {
            !accepted -> current.hosts
            current.hosts.none { it.id == host.id } -> current.hosts + host
            else -> current.hosts.map { if (it.id == host.id) host else it }
        }
        write(current, hosts, pending = null)
    }

    fun recordConnection(expected: Host, endpoint: HostEndpoint, at: Long): Boolean = synchronized(lock) {
        val current = snapshot()
        val host = current.hosts.firstOrNull { it.hasSameRegistration(expected) } ?: return false
        val connected = host.copy(lastConnectedAt = at, lastConnectedEndpoint = endpoint.takeUnless { it == host.endpoint })
        write(current, current.hosts.map { if (it.id == host.id) connected else it })
    }

    fun remove(expected: Host): Boolean = synchronized(lock) {
        val current = snapshot()
        if (current.pending?.id == expected.id || current.hosts.none { it.hasSameRegistration(expected) }) return false
        write(current, current.hosts.filterNot { it.id == expected.id })
    }

    fun removeInvalidEntries(damagedFile: Boolean): Boolean = synchronized(lock) {
        val current = snapshot()
        if (!current.hasInvalidEntries || current.damagedFile != damagedFile) return false
        write(current, current.hosts, removeInvalid = true)
    }

    private fun Host.hasSameRegistration(expected: Host) = this == expected.copy(
        lastConnectedAt = lastConnectedAt, lastConnectedEndpoint = lastConnectedEndpoint)

    private fun decode(item: JSONObject): Host {
        val pairing = item.getJSONObject("pairing")
        val last = if (item.has("lastConnectedAt")) {
            val value = item.get("lastConnectedAt")
            require(value is Long || value is Int)
            (value as Number).toLong()
        } else null
        val endpoint = if (item.has("lastConnectedEndpoint")) {
            val saved = item.getJSONObject("lastConnectedEndpoint")
            HostEndpoint(saved.get("address") as String, saved.get("port") as Int)
        } else null
        val host = Host(item.get("id") as String, item.get("name") as String, item.get("address") as String, item.get("port") as Int,
            Pairing(pairing.get("deviceID") as String, pairing.get("fingerprint") as String, pairing.get("keyAlias") as String),
            last, endpoint)
        require(host.valid())
        return host
    }

    private fun Host.valid(): Boolean =
        canonicalUUID(id) && validName(name) && validEndpoint(endpoint) &&
            canonicalUUID(pairing.deviceID) && validHex(pairing.fingerprint) && validAlias(pairing.keyAlias) &&
            (lastConnectedAt == null || lastConnectedAt in 1..MAX_TIMESTAMP) &&
            (lastConnectedEndpoint == null || lastConnectedAt != null && validEndpoint(lastConnectedEndpoint))

    private fun encode(host: Host): JSONObject {
        val item = JSONObject().put("id", host.id).put("name", host.name).put("address", host.address).put("port", host.port)
        host.lastConnectedAt?.let { item.put("lastConnectedAt", it) }
        host.lastConnectedEndpoint?.let {
            item.put("lastConnectedEndpoint", JSONObject().put("address", it.address).put("port", it.port))
        }
        return item.put("pairing", JSONObject().put("deviceID", host.pairing.deviceID)
            .put("fingerprint", host.pairing.fingerprint).put("keyAlias", host.pairing.keyAlias))
    }

    private fun write(current: Snapshot, hosts: List<Host>, pending: Host? = current.pending, removeInvalid: Boolean = false): Boolean {
        if (current.damagedFile && !removeInvalid) return false
        if (hosts.any { !it.valid() } || hosts.distinctBy { it.id }.size != hosts.size ||
            hosts.distinctBy { it.pairing.keyAlias }.size != hosts.size ||
            hosts.distinctBy { it.pairing.fingerprint }.size != hosts.size) return false
        val array = JSONArray()
        hosts.forEach { array.put(encode(it)) }
        if (pending != null) array.put(encode(pending).put("pending", true))
        if (!removeInvalid) current.invalid.forEach { array.put(it) }
        val previous = preferences.getString("entries", null)
        val before = pendingKeys()
        val previousKeys = (current.hosts + listOfNotNull(current.pending)).map { it.pairing.keyAlias }
        val retained = (hosts + listOfNotNull(pending)).mapTo(mutableSetOf()) { it.pairing.keyAlias }
        val unused = (before + previousKeys) - retained
        if (preferences.edit().putString("entries", array.toString()).putStringSet(UNUSED_KEYS, unused).commit()) return true
        // commitが失敗してもメモリ上の値は変わるため、登録と削除予定を一緒に戻す。
        preferences.edit().putString("entries", previous).putStringSet(UNUSED_KEYS, before).commit()
        return false
    }

    private fun pendingKeys() = preferences.getStringSet(UNUSED_KEYS, emptySet()).orEmpty()

    fun reserveSigningKey(): String = synchronized(lock) {
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        check(preferences.edit().putStringSet(UNUSED_KEYS, pendingKeys() + alias).commit())
        alias
    }

    fun deleteUnusedKeys(): Boolean = synchronized(lock) {
        val pending = pendingKeys()
        if (pending.isEmpty()) return true
        val current = snapshot()
        if (current.hasInvalidEntries) return false
        val used = (current.hosts + listOfNotNull(current.pending)).mapTo(mutableSetOf()) { it.pairing.keyAlias }
        val failed = (pending - used).filterTo(mutableSetOf()) { alias ->
            validAlias(alias) && runCatching { DeviceSigningKey(alias).delete() }.isFailure
        }
        preferences.edit().putStringSet(UNUSED_KEYS, failed).commit() && failed.isEmpty()
    }

    companion object {
        private val lock = Any()
        private const val UNUSED_KEYS = "unusedSigningKeys"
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
