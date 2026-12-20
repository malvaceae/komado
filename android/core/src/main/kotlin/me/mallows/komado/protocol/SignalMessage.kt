package me.mallows.komado.protocol

import java.util.Base64
import java.util.UUID

data class DisplayInfo(val id: Long, val width: Int, val height: Int, val name: String)
data class ApplicationInfo(val id: Long, val name: String)
data class WindowInfo(val id: Long, val width: Int, val height: Int, val application: String, val title: String, val onScreen: Boolean, val applicationId: Long)
data class WindowSize(val width: Int, val height: Int)
enum class WindowAction { MINIMIZE, RESTORE, CLOSE }

enum class HostPermission(val wireName: String) {
    SCREEN_RECORDING("screenRecording"), ACCESSIBILITY("accessibility")
}

enum class HostSessionEndReason(val wireName: String) {
    HOST_STOPPED("hostStopped"), CAPTURE_FAILED("captureFailed"), DISPLAY_SLEEP("displaySleep")
}

sealed interface SignalMessage {
    data class Pair(val name: String, val invitation: ByteArray, val publicKeyDER: ByteArray) : SignalMessage
    data class Authenticate(val deviceID: UUID, val sharingID: UUID) : SignalMessage
    data class PairingChallenge(val deviceID: UUID, val value: ByteArray) : SignalMessage
    data class Challenge(val value: ByteArray) : SignalMessage
    data class Proof(val signatureDER: ByteArray) : SignalMessage
    data class Accepted(val deviceID: UUID) : SignalMessage
    data object Rejected : SignalMessage
    data object StartMedia : SignalMessage
    data object StartControl : SignalMessage
    data class StartDisplay(val id: Long) : SignalMessage
    data class StartDisplayControl(val id: Long) : SignalMessage
    data object ListDisplays : SignalMessage
    data class Displays(val values: List<DisplayInfo>) : SignalMessage
    data class ListWindows(val offset: Int) : SignalMessage
    data class Windows(val next: Int, val values: List<WindowInfo>) : SignalMessage
    data object WatchWindows : SignalMessage
    data object WindowsWatching : SignalMessage
    data object WindowPing : SignalMessage
    data object WindowPong : SignalMessage
    data object WindowsChanged : SignalMessage
    data object StopWatchingWindows : SignalMessage
    data object WindowsWatchStopped : SignalMessage
    data class ListApplications(val offset: Int) : SignalMessage
    data class Applications(val next: Int, val values: List<ApplicationInfo>) : SignalMessage
    data class ApplicationIcon(val id: Long) : SignalMessage
    data class ApplicationIconResult(val id: Long, val data: ByteArray) : SignalMessage
    data class ListLaunchableApplications(val offset: Int) : SignalMessage
    data class LaunchableApplications(val next: Int, val values: List<ApplicationInfo>) : SignalMessage
    data class LaunchableApplicationIcon(val id: Long) : SignalMessage
    data class LaunchableApplicationIconResult(val id: Long, val data: ByteArray) : SignalMessage
    data class LaunchApplication(val id: Long) : SignalMessage
    data class LaunchApplicationResult(val id: Long, val success: Boolean) : SignalMessage
    data class StartApplication(val id: Long) : SignalMessage
    data class StartApplicationControl(val id: Long) : SignalMessage
    data class StartWindow(val id: Long) : SignalMessage
    data class StartWindowControl(val id: Long, val size: WindowSize? = null) : SignalMessage
    data class WindowActionRequest(val id: Long, val action: WindowAction) : SignalMessage
    data class WindowActionResult(val id: Long, val success: Boolean) : SignalMessage
    data class WindowTitle(val id: Long, val title: String) : SignalMessage
    data object StopMedia : SignalMessage
    data object RefreshWindow : SignalMessage
    data class PermissionRequired(val permission: HostPermission) : SignalMessage
    data object SessionInactive : SignalMessage
    data class SessionEnded(val reason: HostSessionEndReason) : SignalMessage
    data object TargetUnavailable : SignalMessage
    data object CatalogUnavailable : SignalMessage
    data object MediaStopped : SignalMessage
    data object CaptureChanged : SignalMessage
    data object CaptureFailed : SignalMessage
    data object ResumeCheck : SignalMessage
    data object ResumeAllowed : SignalMessage
    data object ResumeDenied : SignalMessage
    data class Offer(val sdp: String) : SignalMessage
    data class Answer(val sdp: String) : SignalMessage
    data class ProtocolUnsupported(val version: Int) : SignalMessage

    companion object {
        const val PROTOCOL_VERSION = 1
    }
}

object SignalMessageCodec {
    class MessageException : Exception("Invalid signaling message")
    // 版の異なる相手から届いた、または相手が新しい版で追加した値を含むメッセージ。
    class UnsupportedMessageException : Exception("Unsupported signaling message")

    fun decode(payload: ByteArray): SignalMessage {
        val fields = MessageFields.decode(payload, null, 2..258, SignalFrame.MAXIMUM_PAYLOAD) ?: run {
            val version = MessageFields.version(payload, SignalFrame.MAXIMUM_PAYLOAD)
            if (version != null && version != "1" && parseVersion(version) != null) throw UnsupportedMessageException()
            throw MessageException()
        }
        try {
            return when (fields[1]) {
                "pair" -> {
                    if (fields.size != 5 || !validName(fields[2])) throw MessageException()
                    SignalMessage.Pair(fields[2], decodeBase64(fields[3], 32..32), decodeBase64(fields[4], 1..128))
                }
                "auth" -> {
                    if (fields.size != 4) throw MessageException()
                    SignalMessage.Authenticate(parseUUID(fields[2]), parseUUID(fields[3]))
                }
                "pair.challenge" -> {
                    if (fields.size != 4) throw MessageException()
                    SignalMessage.PairingChallenge(parseUUID(fields[2]), decodeBase64(fields[3], 32..32))
                }
                "challenge" -> {
                    if (fields.size != 3) throw MessageException()
                    SignalMessage.Challenge(decodeBase64(fields[2], 32..32))
                }
                "proof" -> {
                    if (fields.size != 3) throw MessageException()
                    SignalMessage.Proof(decodeBase64(fields[2], 1..72))
                }
                "accepted" -> {
                    if (fields.size != 3) throw MessageException()
                    SignalMessage.Accepted(parseUUID(fields[2]))
                }
                "rejected" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.Rejected
                }
                "start" -> {
                    if (fields.size == 2) SignalMessage.StartMedia
                    else if (fields.size == 3) SignalMessage.StartDisplay(positiveInteger(fields[2], 4_294_967_295L))
                    else throw MessageException()
                }
                "display.control" -> {
                    if (fields.size != 3) throw MessageException()
                    SignalMessage.StartDisplayControl(positiveInteger(fields[2], 4_294_967_295L))
                }
                "control.start" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.StartControl
                }
                "display.list" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.ListDisplays
                }
                "display.listed" -> {
                    if (fields.size > 258 || (fields.size - 2) % 4 != 0) throw MessageException()
                    val values = (2 until fields.size step 4).map { i ->
                        if (!validCatalogLabel(fields[i + 3])) throw MessageException()
                        DisplayInfo(positiveInteger(fields[i], 4_294_967_295L),
                            positiveInteger(fields[i + 1], 65_535).toInt(), positiveInteger(fields[i + 2], 65_535).toInt(), fields[i + 3])
                    }
                    if (values.map { it.id }.toSet().size != values.size) throw MessageException()
                    SignalMessage.Displays(values)
                }
                "window.list" -> {
                    if (fields.size != 3) throw MessageException()
                    SignalMessage.ListWindows(nonnegativeInteger(fields[2], 65_535).toInt())
                }
                "window.watch", "window.watching", "window.ping", "window.pong", "window.changed", "window.watch.stop", "window.watch.stopped" -> {
                    if (fields.size != 2) throw MessageException()
                    when (fields[1]) {
                        "window.watch" -> SignalMessage.WatchWindows
                        "window.watching" -> SignalMessage.WindowsWatching
                        "window.ping" -> SignalMessage.WindowPing
                        "window.pong" -> SignalMessage.WindowPong
                        "window.changed" -> SignalMessage.WindowsChanged
                        "window.watch.stop" -> SignalMessage.StopWatchingWindows
                        else -> SignalMessage.WindowsWatchStopped
                    }
                }
                "window.listed" -> {
                    if (fields.size !in 3..227 || (fields.size - 3) % 7 != 0) throw MessageException()
                    val next = nonnegativeInteger(fields[2], 65_535).toInt()
                    val values = (3 until fields.size step 7).map { i ->
                        if (!validCatalogLabel(fields[i + 3]) || !validCatalogLabel(fields[i + 4]) || fields[i + 5] !in listOf("0", "1")) throw MessageException()
                        WindowInfo(positiveInteger(fields[i], 4_294_967_295L),
                            positiveInteger(fields[i + 1], 65_535).toInt(), positiveInteger(fields[i + 2], 65_535).toInt(),
                            fields[i + 3], fields[i + 4], fields[i + 5] == "1", positiveInteger(fields[i + 6], Int.MAX_VALUE.toLong()))
                    }
                    if ((values.isEmpty() && next != 0) || values.map { it.id }.toSet().size != values.size) throw MessageException()
                    SignalMessage.Windows(next, values)
                }
                "application.list", "launch.list" -> {
                    if (fields.size != 3) throw MessageException()
                    val offset = nonnegativeInteger(fields[2], 65_535).toInt()
                    if (fields[1] == "application.list") SignalMessage.ListApplications(offset) else SignalMessage.ListLaunchableApplications(offset)
                }
                "application.listed", "launch.listed" -> {
                    if (fields.size !in 3..67 || (fields.size - 3) % 2 != 0) throw MessageException()
                    val next = nonnegativeInteger(fields[2], 65_535).toInt()
                    val values = (3 until fields.size step 2).map { i ->
                        if (!validCatalogLabel(fields[i + 1])) throw MessageException()
                        ApplicationInfo(positiveInteger(fields[i], Int.MAX_VALUE.toLong()), fields[i + 1])
                    }
                    if ((values.isEmpty() && next != 0) || values.map { it.id }.toSet().size != values.size) throw MessageException()
                    if (fields[1] == "application.listed") SignalMessage.Applications(next, values) else SignalMessage.LaunchableApplications(next, values)
                }
                "application.icon", "launch.icon" -> {
                    if (fields.size != 3) throw MessageException()
                    val id = positiveInteger(fields[2], Int.MAX_VALUE.toLong())
                    if (fields[1] == "application.icon") SignalMessage.ApplicationIcon(id) else SignalMessage.LaunchableApplicationIcon(id)
                }
                "application.iconed", "launch.iconed" -> {
                    if (fields.size != 4) throw MessageException()
                    val id = positiveInteger(fields[2], Int.MAX_VALUE.toLong())
                    val data = decodeBase64(fields[3], 0..8192)
                    if (fields[1] == "application.iconed") SignalMessage.ApplicationIconResult(id, data) else SignalMessage.LaunchableApplicationIconResult(id, data)
                }
                "launch.start" -> {
                    if (fields.size != 3) throw MessageException()
                    SignalMessage.LaunchApplication(positiveInteger(fields[2], Int.MAX_VALUE.toLong()))
                }
                "launch.result" -> {
                    if (fields.size != 4 || fields[3] !in listOf("0", "1")) throw MessageException()
                    SignalMessage.LaunchApplicationResult(positiveInteger(fields[2], Int.MAX_VALUE.toLong()), fields[3] == "1")
                }
                "application.start", "application.control" -> {
                    if (fields.size != 3) throw MessageException()
                    val id = positiveInteger(fields[2], Int.MAX_VALUE.toLong())
                    if (fields[1] == "application.start") SignalMessage.StartApplication(id) else SignalMessage.StartApplicationControl(id)
                }
                "window.control" -> {
                    if (fields.size != 3 && fields.size != 5) throw MessageException()
                    val size = if (fields.size == 5) WindowSize(positiveInteger(fields[3], 65_535).toInt(),
                        positiveInteger(fields[4], 65_535).toInt()) else null
                    SignalMessage.StartWindowControl(positiveInteger(fields[2], 4_294_967_295L), size)
                }
                "window.start" -> {
                    if (fields.size != 3) throw MessageException()
                    SignalMessage.StartWindow(positiveInteger(fields[2], 4_294_967_295L))
                }
                "window.action" -> {
                    if (fields.size != 4) throw MessageException()
                    val id = positiveInteger(fields[2], 4_294_967_295L)
                    val action = WindowAction.entries.firstOrNull { it.name.lowercase() == fields[3] } ?: throw MessageException()
                    SignalMessage.WindowActionRequest(id, action)
                }
                "window.title" -> {
                    if (fields.size != 4 || !validCatalogLabel(fields[3])) throw MessageException()
                    SignalMessage.WindowTitle(positiveInteger(fields[2], 4_294_967_295L), fields[3])
                }
                "window.action.result" -> {
                    if (fields.size != 4 || fields[3] !in listOf("0", "1")) throw MessageException()
                    SignalMessage.WindowActionResult(positiveInteger(fields[2], 4_294_967_295L), fields[3] == "1")
                }
                "window.refresh" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.RefreshWindow
                }
                "media.stop" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.StopMedia
                }
                "permission.required" -> {
                    if (fields.size != 3) throw MessageException()
                    val permission = HostPermission.entries.firstOrNull { it.wireName == fields[2] } ?: throw MessageException()
                    SignalMessage.PermissionRequired(permission)
                }
                "session.inactive" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.SessionInactive
                }
                "session.ended" -> {
                    if (fields.size != 3) throw MessageException()
                    val reason = HostSessionEndReason.entries.firstOrNull { it.wireName == fields[2] } ?: throw UnsupportedMessageException()
                    SignalMessage.SessionEnded(reason)
                }
                "protocol.unsupported" -> {
                    if (fields.size != 3) throw MessageException()
                    SignalMessage.ProtocolUnsupported(parseVersion(fields[2]) ?: throw MessageException())
                }
                "target.unavailable" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.TargetUnavailable
                }
                "catalog.unavailable" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.CatalogUnavailable
                }
                "media.stopped" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.MediaStopped
                }
                "capture.changed" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.CaptureChanged
                }
                "capture.failed" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.CaptureFailed
                }
                "resume.check" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.ResumeCheck
                }
                "resume.allowed" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.ResumeAllowed
                }
                "resume.denied" -> {
                    if (fields.size != 2) throw MessageException()
                    SignalMessage.ResumeDenied
                }
                "offer" -> {
                    if (fields.size != 3 || !validSDP(fields[2])) throw MessageException()
                    SignalMessage.Offer(fields[2])
                }
                "answer" -> {
                    if (fields.size != 3 || !validSDP(fields[2])) throw MessageException()
                    SignalMessage.Answer(fields[2])
                }
                else -> throw UnsupportedMessageException()
            }
        } catch (error: UnsupportedMessageException) {
            throw error
        } catch (_: Exception) {
            throw MessageException()
        }
    }

    private fun parseVersion(value: String): Int? =
        MessageFields.integer(value, 1L..999L)?.toInt()

    fun encode(message: SignalMessage): ByteArray {
        fun b64(data: ByteArray) = Base64.getEncoder().encodeToString(data)
        val fields = when (message) {
            is SignalMessage.Pair -> {
                if (!validName(message.name) || message.invitation.size != 32 || message.publicKeyDER.size !in 1..128) throw MessageException()
                listOf("1", "pair", message.name, b64(message.invitation), b64(message.publicKeyDER))
            }
            is SignalMessage.Authenticate -> listOf("1", "auth", message.deviceID.toString(), message.sharingID.toString())
            is SignalMessage.PairingChallenge -> {
                if (message.value.size != 32) throw MessageException()
                listOf("1", "pair.challenge", message.deviceID.toString(), b64(message.value))
            }
            is SignalMessage.Challenge -> {
                if (message.value.size != 32) throw MessageException()
                listOf("1", "challenge", b64(message.value))
            }
            is SignalMessage.Proof -> {
                if (message.signatureDER.size !in 1..72) throw MessageException()
                listOf("1", "proof", b64(message.signatureDER))
            }
            is SignalMessage.Accepted -> listOf("1", "accepted", message.deviceID.toString())
            SignalMessage.Rejected -> listOf("1", "rejected")
            SignalMessage.StartMedia -> listOf("1", "start")
            SignalMessage.StartControl -> listOf("1", "control.start")
            is SignalMessage.StartDisplay -> listOf("1", "start", message.id.toString())
            is SignalMessage.StartDisplayControl -> listOf("1", "display.control", message.id.toString())
            SignalMessage.ListDisplays -> listOf("1", "display.list")
            is SignalMessage.Displays -> {
                if (message.values.size > 64) throw MessageException()
                listOf("1", "display.listed") + message.values.flatMap { listOf(it.id.toString(), it.width.toString(), it.height.toString(), it.name) }
            }
            is SignalMessage.ListWindows -> listOf("1", "window.list", message.offset.toString())
            SignalMessage.WatchWindows -> listOf("1", "window.watch")
            SignalMessage.WindowsWatching -> listOf("1", "window.watching")
            SignalMessage.WindowPing -> listOf("1", "window.ping")
            SignalMessage.WindowPong -> listOf("1", "window.pong")
            SignalMessage.WindowsChanged -> listOf("1", "window.changed")
            SignalMessage.StopWatchingWindows -> listOf("1", "window.watch.stop")
            SignalMessage.WindowsWatchStopped -> listOf("1", "window.watch.stopped")
            is SignalMessage.Windows -> {
                if (message.values.size > 32 || message.values.any { !validCatalogLabel(it.application) || !validCatalogLabel(it.title) }) throw MessageException()
                listOf("1", "window.listed", message.next.toString()) + message.values.flatMap {
                    listOf(it.id.toString(), it.width.toString(), it.height.toString(), it.application, it.title, if (it.onScreen) "1" else "0", it.applicationId.toString())
                }
            }
            is SignalMessage.ListApplications -> listOf("1", "application.list", message.offset.toString())
            is SignalMessage.Applications -> listOf("1", "application.listed", message.next.toString()) +
                message.values.flatMap { listOf(it.id.toString(), it.name) }
            is SignalMessage.ApplicationIcon -> listOf("1", "application.icon", message.id.toString())
            is SignalMessage.ApplicationIconResult -> listOf("1", "application.iconed", message.id.toString(), b64(message.data))
            is SignalMessage.ListLaunchableApplications -> listOf("1", "launch.list", message.offset.toString())
            is SignalMessage.LaunchableApplications -> listOf("1", "launch.listed", message.next.toString()) +
                message.values.flatMap { listOf(it.id.toString(), it.name) }
            is SignalMessage.LaunchableApplicationIcon -> listOf("1", "launch.icon", message.id.toString())
            is SignalMessage.LaunchableApplicationIconResult -> listOf("1", "launch.iconed", message.id.toString(), b64(message.data))
            is SignalMessage.LaunchApplication -> listOf("1", "launch.start", message.id.toString())
            is SignalMessage.LaunchApplicationResult -> listOf("1", "launch.result", message.id.toString(), if (message.success) "1" else "0")
            is SignalMessage.StartApplication -> listOf("1", "application.start", message.id.toString())
            is SignalMessage.StartApplicationControl -> listOf("1", "application.control", message.id.toString())
            is SignalMessage.StartWindow -> listOf("1", "window.start", message.id.toString())
            is SignalMessage.StartWindowControl -> listOf("1", "window.control", message.id.toString()) +
                (message.size?.let { listOf(it.width.toString(), it.height.toString()) } ?: emptyList())
            is SignalMessage.WindowActionRequest -> listOf("1", "window.action", message.id.toString(), message.action.name.lowercase())
            is SignalMessage.WindowActionResult -> listOf("1", "window.action.result", message.id.toString(), if (message.success) "1" else "0")
            is SignalMessage.WindowTitle -> listOf("1", "window.title", message.id.toString(), message.title)
            SignalMessage.StopMedia -> listOf("1", "media.stop")
            SignalMessage.RefreshWindow -> listOf("1", "window.refresh")
            is SignalMessage.PermissionRequired -> listOf("1", "permission.required", message.permission.wireName)
            SignalMessage.SessionInactive -> listOf("1", "session.inactive")
            is SignalMessage.SessionEnded -> listOf("1", "session.ended", message.reason.wireName)
            SignalMessage.TargetUnavailable -> listOf("1", "target.unavailable")
            SignalMessage.CatalogUnavailable -> listOf("1", "catalog.unavailable")
            SignalMessage.MediaStopped -> listOf("1", "media.stopped")
            SignalMessage.CaptureChanged -> listOf("1", "capture.changed")
            SignalMessage.CaptureFailed -> listOf("1", "capture.failed")
            SignalMessage.ResumeCheck -> listOf("1", "resume.check")
            SignalMessage.ResumeAllowed -> listOf("1", "resume.allowed")
            SignalMessage.ResumeDenied -> listOf("1", "resume.denied")
            is SignalMessage.Offer -> {
                if (!validSDP(message.sdp)) throw MessageException()
                listOf("1", "offer", message.sdp)
            }
            is SignalMessage.Answer -> {
                if (!validSDP(message.sdp)) throw MessageException()
                listOf("1", "answer", message.sdp)
            }
            is SignalMessage.ProtocolUnsupported -> {
                if (message.version !in 1..999) throw MessageException()
                listOf("1", "protocol.unsupported", message.version.toString())
            }
        }
        return MessageFields.encode(fields).also { decode(it) }
    }

    private fun validName(name: String): Boolean {
        if (name.length > 256) return false
        val bytes = name.toByteArray(Charsets.UTF_8)
        return name.trim(' ').isNotEmpty() && bytes.size <= 256 &&
            String(bytes, Charsets.UTF_8) == name && name.none { it.isISOControl() }
    }

    private fun positiveInteger(value: String, maximum: Long): Long =
        MessageFields.integer(value, 1L..maximum) ?: throw MessageException()

    private fun nonnegativeInteger(value: String, maximum: Long): Long =
        MessageFields.integer(value, 0L..maximum) ?: throw MessageException()

    private fun validCatalogLabel(value: String): Boolean {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return bytes.size in 1..96 && String(bytes, Charsets.UTF_8) == value && value.none { it.isISOControl() }
    }

    private fun validSDP(sdp: String): Boolean {
        if (sdp.length > SessionDescriptionLimit.MAX_BYTES || !sdp.startsWith("v=0\r\n")) return false
        val bytes = sdp.toByteArray(Charsets.UTF_8)
        return bytes.size <= SessionDescriptionLimit.MAX_BYTES && String(bytes, Charsets.UTF_8) == sdp &&
            sdp.none { it.isISOControl() && it != '\t' && it != '\n' && it != '\r' }
    }

    private fun parseUUID(value: String): UUID {
        val uuid = UUID.fromString(value)
        if (uuid.toString() != value) throw MessageException()
        return uuid
    }

    private fun decodeBase64(value: String, size: IntRange): ByteArray {
        if (value.length > ((size.last + 2) / 3) * 4) throw MessageException()
        val decoded = Base64.getDecoder().decode(value)
        if (decoded.size !in size || Base64.getEncoder().encodeToString(decoded) != value) throw MessageException()
        return decoded
    }
}
