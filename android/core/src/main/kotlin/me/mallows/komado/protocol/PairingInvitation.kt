package me.mallows.komado.protocol

import me.mallows.komado.Host

data class PairingInvitation(val name: String, val host: String, val port: Int, val fingerprint: String, val token: String)

object PairingInvitationCodec {
    class MessageException : Exception("Invalid pairing invitation")

    fun decode(bytes: ByteArray): PairingInvitation {
        val fields = MessageFields.decode(bytes, "pairing", 7..7, 1024) ?: throw MessageException()
        val port = MessageFields.integer(fields[4], 1L..65535L)?.toInt() ?: throw MessageException()
        if (!Host.validName(fields[2]) || !validHost(fields[3]) || !validHex(fields[5]) || !validHex(fields[6])) {
            throw MessageException()
        }
        return PairingInvitation(fields[2], fields[3], port, fields[5], fields[6])
    }

    private fun validHost(value: String) = value.length in 1..253 && value.all { it in '0'..'9' || it in 'A'..'Z' ||
        it in 'a'..'z' || it in "-.:_%" }
    private fun validHex(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'A'..'F' }
}
