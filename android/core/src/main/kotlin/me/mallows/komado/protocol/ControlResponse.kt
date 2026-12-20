package me.mallows.komado.protocol

data class CaptureReady(val revision: Long) : ControlResponse

data class PointerLayout(val revision: Long, val width: Int, val height: Int) : ControlResponse

data class PointerDragAck(val sequence: Long) : ControlResponse

data class KeyboardTextResult(val sequence: Long, val posted: Boolean) : ControlResponse

enum class InputBlocked : ControlResponse { POINTER_CLICK, KEYBOARD_KEY }

enum class KeyboardField : ControlResponse { TEXT, PASSWORD }

data class KeyboardFocus(val sequence: Long, val field: KeyboardField?) : ControlResponse

sealed interface ControlResponse {
    companion object {
        fun decode(data: ByteArray): ControlResponse? {
            val fields = MessageFields.decode(data, null, 2..6, ClipboardCodec.MAX_MESSAGE_BYTES) ?: return null
            val command = fields[1]
            if (fields.size == 2 && data.size <= 128) {
                return when (command) {
                    "pointer.click.blocked" -> InputBlocked.POINTER_CLICK
                    "keyboard.key.blocked" -> InputBlocked.KEYBOARD_KEY
                    else -> null
                }
            }
            if (fields.size < 3) return null
            if (command == "keyboard.field" && fields.size == 3 && data.size <= 128) {
                return when (fields[2]) {
                    "text" -> KeyboardField.TEXT
                    "password" -> KeyboardField.PASSWORD
                    else -> null
                }
            }
            val sequence = MessageFields.sequence(fields[2]) ?: return null
            if (command == "clipboard.result") return ClipboardCodec.response(sequence, fields)
            if (data.size > 256) return null
            if (command == "capture.ready" && fields.size == 3) return CaptureReady(sequence)
            if (command == "pointer.drag.ack" && fields.size == 3) return PointerDragAck(sequence)
            if (command == "pointer.layout" && fields.size == 5) {
                val width = MessageFields.integer(fields[3], 1..65_535L) ?: return null
                val height = MessageFields.integer(fields[4], 1..65_535L) ?: return null
                return PointerLayout(sequence, width.toInt(), height.toInt())
            }
            if (command == "keyboard.preview" && fields.size == 6) {
                val composition = MessageFields.sequence(fields[4])?.takeIf { it <= sequence } ?: return null
                val focus = MessageFields.integer(fields[5], 0 until composition) ?: return null
                return KeyboardPreview(sequence, MessageFields.sequence(fields[3]) ?: return null, composition, focus.takeIf { it != 0L })
            }
            if (fields.size != 4) return null
            return when (command) {
                "keyboard.focus" -> when (fields[3]) {
                    "text" -> KeyboardFocus(sequence, KeyboardField.TEXT)
                    "password" -> KeyboardFocus(sequence, KeyboardField.PASSWORD)
                    "rejected" -> KeyboardFocus(sequence, null)
                    else -> null
                }
                "keyboard.text.result" -> when (fields[3]) {
                    "posted" -> KeyboardTextResult(sequence, posted = true)
                    "rejected" -> KeyboardTextResult(sequence, posted = false)
                    else -> null
                }
                else -> null
            }
        }
    }
}
