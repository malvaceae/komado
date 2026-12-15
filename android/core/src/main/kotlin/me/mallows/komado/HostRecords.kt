package me.mallows.komado

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

class HostRecords private constructor(
    val hosts: List<Host>,
    val pending: Host?,
    private val invalid: List<JsonElement>,
    val damagedFile: Boolean = false,
) {
    val hasInvalidEntries get() = damagedFile || invalid.isNotEmpty()
    val signingKeys: Set<String>
        get() = buildSet {
            hosts.forEach { add(it.pairing.keyAlias) }
            pending?.let { add(it.pairing.keyAlias) }
            invalid.forEach { entry ->
                val alias = runCatching { entry.asJsonObject.getAsJsonObject("pairing").string("keyAlias") }.getOrNull()
                if (alias != null && Pairing.validAlias(alias)) add(alias)
            }
        }

    fun stageRegistration(host: Host, replacing: Host?): HostRecords? {
        if (damagedFile || pending != null || !host.valid() || !canStage(host, hosts)) return null
        val original = hosts.firstOrNull { it.id == host.id }
        if (replacing == null && original != null || replacing != null && original?.sameRegistration(replacing) != true) return null
        return HostRecords(hosts, host, invalid)
    }

    fun finishRegistration(host: Host, accepted: Boolean): HostRecords? {
        if (pending != host) return null
        val updated = when {
            !accepted -> hosts
            hosts.none { it.id == host.id } -> hosts + host
            else -> hosts.map { if (it.id == host.id) host else it }
        }
        return HostRecords(updated, null, invalid)
    }

    fun recordConnection(expected: Host, endpoint: HostEndpoint, at: Long): HostRecords? {
        val host = hosts.firstOrNull { it.sameRegistration(expected) } ?: return null
        val connected = host.copy(lastConnectedAt = at, lastConnectedEndpoint = endpoint.takeUnless { it == host.endpoint })
        if (!connected.valid()) return null
        return HostRecords(hosts.map { if (it.id == host.id) connected else it }, pending, invalid)
    }

    fun remove(expected: Host): HostRecords? {
        if (pending?.id == expected.id || hosts.none { it.sameRegistration(expected) }) return null
        return HostRecords(hosts.filterNot { it.id == expected.id }, pending, invalid)
    }

    fun removeInvalidEntries(damagedFile: Boolean): HostRecords? {
        if (!hasInvalidEntries || this.damagedFile != damagedFile) return null
        return HostRecords(hosts, pending, emptyList())
    }

    fun encode(): String {
        check(!damagedFile)
        return JsonArray().apply {
            hosts.forEach { add(it.encode()) }
            pending?.let { add(it.encode().apply { addProperty("pending", true) }) }
            // 重複した登録が別の登録の削除後に復活するのを防ぐ。
            invalid.forEach { add(JsonObject().apply { add("invalid", it) }) }
        }.toString()
    }

    private fun Host.encode() = JsonObject().apply {
        addProperty("id", id)
        addProperty("name", name)
        addProperty("address", address)
        addProperty("port", port)
        lastConnectedAt?.let { addProperty("lastConnectedAt", it) }
        lastConnectedEndpoint?.let {
            add("lastConnectedEndpoint", JsonObject().apply {
                addProperty("address", it.address)
                addProperty("port", it.port)
            })
        }
        add("pairing", JsonObject().apply {
            addProperty("deviceID", pairing.deviceID)
            addProperty("fingerprint", pairing.fingerprint)
            addProperty("keyAlias", pairing.keyAlias)
        })
    }

    companion object {
        fun decode(value: String): HostRecords {
            val array = try {
                JsonReader(StringReader(value)).use { reader ->
                    reader.strictness = Strictness.STRICT
                    val rows = JsonParser.parseReader(reader).asJsonArray
                    require(reader.peek() == JsonToken.END_DOCUMENT)
                    rows
                }
            } catch (_: Exception) {
                return HostRecords(emptyList(), null, emptyList(), damagedFile = true)
            }

            val invalid = mutableListOf<JsonElement>()
            val registrations = mutableListOf<Pair<JsonElement, Host>>()
            val candidates = mutableListOf<Pair<JsonElement, Host>>()
            for (value in array) {
                if (value.isJsonObject && value.asJsonObject.size() == 1 && value.asJsonObject.has("invalid")) {
                    invalid.add(value.asJsonObject.get("invalid"))
                    continue
                }
                try {
                    val row = value.asJsonObject
                    val host = row.host()
                    if (row.has("pending")) {
                        val marker = row.getAsJsonPrimitive("pending")
                        require(marker.isBoolean && marker.asBoolean)
                        candidates.add(row to host)
                    } else registrations.add(row to host)
                } catch (_: Exception) {
                    invalid.add(value)
                }
            }
            val ids = registrations.groupingBy { it.second.id }.eachCount()
            val keys = registrations.groupingBy { it.second.pairing.keyAlias }.eachCount()
            val fingerprints = registrations.groupingBy { it.second.pairing.fingerprint }.eachCount()
            val hosts = registrations.mapNotNull { (row, host) ->
                if (ids[host.id] == 1 && keys[host.pairing.keyAlias] == 1 && fingerprints[host.pairing.fingerprint] == 1) {
                    host
                } else {
                    invalid.add(row)
                    null
                }
            }
            val pending = candidates.singleOrNull()?.second?.takeIf { canStage(it, hosts) }
            if (pending == null) candidates.forEach { invalid.add(it.first) }
            return HostRecords(hosts, pending, invalid)
        }

        private fun canStage(host: Host, hosts: List<Host>) = hosts.none {
            it.pairing.keyAlias == host.pairing.keyAlias ||
                it.id != host.id && it.pairing.fingerprint == host.pairing.fingerprint
        }

        private fun JsonObject.string(name: String) = getAsJsonPrimitive(name).also { require(it.isString) }.asString
        private fun JsonObject.number(name: String) = getAsJsonPrimitive(name).also { require(it.isNumber) }.asString
        private fun JsonObject.endpoint() = HostEndpoint(string("address"), number("port").toInt())

        private fun JsonObject.host(): Host {
            val pairing = getAsJsonObject("pairing")
            val endpoint = endpoint()
            return Host(string("id"), string("name"), endpoint.address, endpoint.port,
                Pairing(pairing.string("deviceID"), pairing.string("fingerprint"), pairing.string("keyAlias")),
                if (has("lastConnectedAt")) number("lastConnectedAt").toLong() else null,
                if (has("lastConnectedEndpoint")) getAsJsonObject("lastConnectedEndpoint").endpoint() else null
            ).also { require(it.valid()) }
        }
    }
}
