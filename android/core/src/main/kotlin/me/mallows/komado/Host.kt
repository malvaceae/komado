package me.mallows.komado

import java.util.UUID

data class Pairing(val deviceID: String, val fingerprint: String, val keyAlias: String) {
    companion object {
        private const val PREFIX = "me.mallows.komado.pair."
        fun newKeyAlias() = "$PREFIX${UUID.randomUUID()}"
        fun validAlias(value: String) = value.startsWith(PREFIX) && canonicalUUID(value.removePrefix(PREFIX))
    }
}

data class HostEndpoint(val address: String, val port: Int) {
    val displayAddress: String
        get() {
            val host = address.removeSurrounding("[", "]")
            return if (':' in host) "[$host]:$port" else "$host:$port"
        }

    internal fun valid() = address.isNotBlank() && address.length <= 253 &&
        address.none { it.isWhitespace() || it.isISOControl() } && port in 1..65535
}

data class Host(
    val id: String,
    val name: String,
    val address: String,
    val port: Int = 48365,
    val pairing: Pairing,
    val lastConnectedAt: Long? = null,
    val lastConnectedEndpoint: HostEndpoint? = null,
) {
    val endpoint get() = HostEndpoint(address, port)
    val displayAddress get() = (lastConnectedEndpoint ?: endpoint).displayAddress
    val registrationCode get() = pairing.deviceID.take(8).uppercase()

    internal fun valid() = canonicalUUID(id) && validName(name) && endpoint.valid() &&
        canonicalUUID(pairing.deviceID) && Pairing.validAlias(pairing.keyAlias) &&
        pairing.fingerprint.length == 64 && pairing.fingerprint.all { it in '0'..'9' || it in 'A'..'F' } &&
        (lastConnectedAt == null || lastConnectedAt in 1..253_402_300_799_999L) &&
        (lastConnectedEndpoint == null || lastConnectedAt != null && lastConnectedEndpoint.valid())

    internal fun sameRegistration(other: Host) = this == other.copy(
        lastConnectedAt = lastConnectedAt, lastConnectedEndpoint = lastConnectedEndpoint)

    companion object {
        // Macの `DisplayName` と `protocol/schemas/` の定義と同じ規則にする。
        fun validName(value: String): Boolean {
            if (value.length > 256 || value.all { it.isWhitespace() || it == '\uFEFF' } || value.any { it.isISOControl() }) return false
            val bytes = value.encodeToByteArray()
            return bytes.size <= 256 && bytes.decodeToString() == value
        }
    }
}

private fun canonicalUUID(value: String) =
    value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
