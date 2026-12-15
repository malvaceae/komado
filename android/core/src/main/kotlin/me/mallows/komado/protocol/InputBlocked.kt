package me.mallows.komado.protocol

enum class InputBlocked(private val command: String) {
    POINTER_CLICK("pointer.click.blocked"),
    KEYBOARD_KEY("keyboard.key.blocked");

    companion object {
        fun decode(data: ByteArray): InputBlocked? {
            val fields = MessageFields.decode(data, null, 2..2, 128) ?: return null
            return entries.firstOrNull { it.command == fields[1] }
        }
    }
}
