package me.mallows.komado.network

import me.mallows.komado.protocol.HostPermission
import me.mallows.komado.protocol.HostSessionEndReason
import me.mallows.komado.protocol.SignalFrame
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SignalMessageCodec
import me.mallows.komado.protocol.DisplayInfo
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.protocol.WindowSize
import me.mallows.komado.protocol.WindowAction
import me.mallows.komado.security.DeviceSigningKey
import me.mallows.komado.security.HostCertificateTrustManager
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager

class DeviceAuthenticationRejected : SecurityException("The host rejected device authentication")
class PairingConnectionUnavailable(cause: IOException) : IOException("Could not connect to the host for pairing", cause)

class HostSessionInactiveException : IOException("Host user session is inactive")
class HostPermissionException(val permission: HostPermission) : IOException("Permission required on host")
class HostSessionEndedException(val reason: HostSessionEndReason) : IOException("Host ended the session")
class HostCatalogUnavailableException : IOException("The host could not retrieve capture sources")
class HostProtocolMismatchException(val macNeedsUpdate: Boolean) : IOException("The host uses another protocol version")

class AuthenticatedHostConnection private constructor(
    private val socket: SSLSocket,
    val deviceID: UUID,
) : Closeable {
    private enum class MediaState {
        IDLE, EXPECTING_OFFER, CANCELLING_OFFER, OFFER_RECEIVED, ANSWER_SENT, STOP_REQUESTED, REFRESH_REQUESTED;

        val stopping get() = this == STOP_REQUESTED || this == REFRESH_REQUESTED
        val stopMessage get() = if (this == REFRESH_REQUESTED) SignalMessage.RefreshWindow else SignalMessage.StopMedia
    }
    private class ApplicationPages {
        val values = mutableListOf<ApplicationInfo>()
        private val ids = mutableSetOf<Long>()

        fun append(page: List<ApplicationInfo>, next: Int) {
            if (page.any { !ids.add(it.id) }) throw IOException("Duplicate application")
            values.addAll(page)
            if (values.size > 65_535) throw IOException("Application list too large")
            if (next != 0 && (page.size != 32 || next != values.size || next >= 65_535)) {
                throw IOException("Invalid application pagination")
            }
        }
    }

    private sealed class StreamingRequest(val message: SignalMessage) {
        class Displays(val onResult: (List<DisplayInfo>?) -> Unit) : StreamingRequest(SignalMessage.ListDisplays)
        class Applications(val onResult: (List<ApplicationInfo>?) -> Unit) : StreamingRequest(SignalMessage.ListApplications(0)) {
            val pages = ApplicationPages()
        }
        class Icon(val id: Long) : StreamingRequest(SignalMessage.ApplicationIcon(id))
    }

    private val mediaLock = Any()
    private var mediaState = MediaState.IDLE
    private var readingOffer = false
    private val streamingRequests = ArrayDeque<StreamingRequest>()
    private var listedWindows: List<WindowInfo>? = null
    private var applicationsRequested = false
    private var launchableApplicationsRequested = false
    private var resumeChecked = false
    private var responseTimeout: ScheduledFuture<*>? = null
    @Volatile private var closed = false

    private fun requireIdleSignaling() {
        if (closed) throw EOFException("Signaling connection closed")
        if (mediaState != MediaState.IDLE) throw IOException("Unexpected signaling state")
    }

    fun canResume(): Boolean = synchronized(mediaLock) {
        if (closed || mediaState != MediaState.IDLE || resumeChecked) throw IOException("Unexpected signaling state")
        resumeChecked = true
        try {
            send(socket, SignalMessage.ResumeCheck)
            when (receive(socket)) {
                SignalMessage.ResumeAllowed -> true
                SignalMessage.ResumeDenied -> false
                else -> throw IOException("Unexpected resume response")
            }
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        }
    }

    fun requestMedia(displayId: Long? = null, windowId: Long? = null, control: Boolean = false,
                     windowSize: WindowSize? = null, applicationId: Long? = null) = synchronized(mediaLock) {
        requireIdleSignaling()
        try {
            if (listOf(displayId, windowId, applicationId).count { it != null } > 1 ||
                (windowSize != null && (!control || windowId == null))) {
                throw IOException("Conflicting capture targets")
            }
            val request = when {
                control && windowId != null -> SignalMessage.StartWindowControl(windowId, windowSize)
                control && applicationId != null -> SignalMessage.StartApplicationControl(applicationId)
                control && displayId != null -> SignalMessage.StartDisplayControl(displayId)
                control -> SignalMessage.StartControl
                displayId != null -> SignalMessage.StartDisplay(displayId)
                windowId != null -> SignalMessage.StartWindow(windowId)
                applicationId != null -> SignalMessage.StartApplication(applicationId)
                else -> SignalMessage.StartMedia
            }
            send(socket, request)
            mediaState = MediaState.EXPECTING_OFFER
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        }
    }

    fun listApplications(): List<ApplicationInfo> = synchronized(mediaLock) {
        requireIdleSignaling()
        applicationsRequested = false
        val timeout = timeouts.schedule({ runCatching { close() } }, HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        try {
            val applications = ApplicationPages()
            var offset = 0
            do {
                send(socket, SignalMessage.ListApplications(offset))
                val response = receive(socket)
                if (response == SignalMessage.CatalogUnavailable) throw HostCatalogUnavailableException()
                val page = response as? SignalMessage.Applications ?: throw IOException("Expected application list")
                applications.append(page.values, page.next)
                offset = page.next
            } while (offset != 0)
            applicationsRequested = true
            applications.values
        } catch (error: Exception) {
            if (error !is HostCatalogUnavailableException) runCatching { close() }
            throw error
        } finally { timeout.cancel(false) }
    }

    fun applicationIcon(id: Long): ByteArray = synchronized(mediaLock) {
        requireIdleSignaling()
        if (!applicationsRequested) throw IOException("Unexpected signaling state")
        val timeout = timeouts.schedule({ runCatching { close() } }, HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        try {
            send(socket, SignalMessage.ApplicationIcon(id))
            val response = receive(socket) as? SignalMessage.ApplicationIconResult ?: throw IOException("Expected application icon")
            if (response.id != id) throw IOException("Unexpected application icon")
            response.data
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        } finally { timeout.cancel(false) }
    }

    fun listLaunchableApplications(): List<ApplicationInfo> = synchronized(mediaLock) {
        requireIdleSignaling()
        launchableApplicationsRequested = false
        val timeout = timeouts.schedule({ runCatching { close() } }, HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        try {
            val applications = ApplicationPages()
            var offset = 0
            do {
                send(socket, SignalMessage.ListLaunchableApplications(offset))
                val response = receive(socket)
                if (response == SignalMessage.CatalogUnavailable) throw HostCatalogUnavailableException()
                val page = response as? SignalMessage.LaunchableApplications ?: throw IOException("Expected launchable applications")
                applications.append(page.values, page.next)
                offset = page.next
            } while (offset != 0)
            launchableApplicationsRequested = true
            applications.values
        } catch (error: Exception) {
            if (error !is HostCatalogUnavailableException) runCatching { close() }
            throw error
        } finally { timeout.cancel(false) }
    }

    fun launchableApplicationIcon(id: Long): ByteArray = synchronized(mediaLock) {
        requireIdleSignaling()
        if (!launchableApplicationsRequested) throw IOException("Unexpected signaling state")
        val timeout = timeouts.schedule({ runCatching { close() } }, HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        try {
            send(socket, SignalMessage.LaunchableApplicationIcon(id))
            val result = receive(socket) as? SignalMessage.LaunchableApplicationIconResult ?: throw IOException("Expected application icon")
            if (result.id != id) throw IOException("Unexpected application icon")
            result.data
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        } finally { timeout.cancel(false) }
    }

    fun launchApplication(id: Long): Boolean = synchronized(mediaLock) {
        requireIdleSignaling()
        if (!launchableApplicationsRequested) throw IOException("Unexpected signaling state")
        val timeout = timeouts.schedule({ runCatching { close() } }, HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        try {
            send(socket, SignalMessage.LaunchApplication(id))
            val result = receive(socket) as? SignalMessage.LaunchApplicationResult ?: throw IOException("Expected application launch result")
            if (result.id != id) throw IOException("Unexpected application launch result")
            launchableApplicationsRequested = false
            applicationsRequested = false
            result.success
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        } finally { timeout.cancel(false) }
    }

    fun listWindows(): List<WindowInfo> = synchronized(mediaLock) {
        readWindows { receive(socket) }
    }

    private fun readWindows(receivePage: () -> SignalMessage): List<WindowInfo> {
        requireIdleSignaling()
        listedWindows = null
        val timeout = timeouts.schedule({ runCatching { close() } }, HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        try {
            val windows = mutableListOf<WindowInfo>()
            val ids = mutableSetOf<Long>()
            var offset = 0
            do {
                send(socket, SignalMessage.ListWindows(offset))
                val response = receivePage()
                if (response == SignalMessage.CatalogUnavailable) throw HostCatalogUnavailableException()
                val page = response as? SignalMessage.Windows ?: throw IOException("Expected window list")
                if (page.values.any { !ids.add(it.id) }) throw IOException("Duplicate window")
                windows.addAll(page.values)
                if (windows.size > 65_535) throw IOException("Window list too large")
                if (page.next != 0 && (page.values.size != 32 || page.next != windows.size || page.next >= 65_535)) {
                    throw IOException("Invalid window pagination")
                }
                offset = page.next
            } while (offset != 0)
            listedWindows = windows
            return windows
        } catch (error: Exception) {
            if (error !is HostCatalogUnavailableException) runCatching { close() }
            throw error
        } finally { timeout.cancel(false) }
    }

    // 監視とほかの要求は同じ接続を使うため、次の要求を送る前に監視を止める。
    fun watchWindows(onWindows: (List<WindowInfo>) -> Unit, onIcon: (Long, ByteArray) -> Unit, onFailure: (Exception) -> Unit): WindowWatch {
        val watch = WindowWatch(onWindows, onIcon, onFailure)
        Thread({ watch.run() }, "komado-window-watch").apply { isDaemon = true; start() }
        return watch
    }

    inner class WindowWatch internal constructor(
        private val onWindows: (List<WindowInfo>) -> Unit,
        private val onIcon: (Long, ByteArray) -> Unit,
        private val onFailure: (Exception) -> Unit,
    ) {
        private val lock = Any()
        private var stopped = false
        private var started = false
        private var busy = false
        private val watchWriter = Any()
        private var stopSent = false
        private var stopDeadline: ScheduledFuture<*>? = null

        fun stop() = synchronized(lock) {
            stopped = true
            if (started) {
                if (stopDeadline == null) stopDeadline = timeouts.schedule({ runCatching { close() } }, 10, TimeUnit.SECONDS)
                if (!busy) sendStop()
            }
        }

        private fun sendStop() {
            if (stopSent) return
            stopSent = true
            Thread({
                try { synchronized(watchWriter) { send(socket, SignalMessage.StopWatchingWindows) } }
                catch (_: Exception) { runCatching { close() } }
            }, "komado-window-watch-stop").apply { isDaemon = true; start() }
        }

        private fun receiveWatchMessage(): SignalMessage {
            while (true) {
                val message = receive(socket)
                when (message) {
                    SignalMessage.WindowPing -> synchronized(watchWriter) {
                        if (!synchronized(lock) { stopped }) send(socket, SignalMessage.WindowPong)
                    }
                    is SignalMessage.ApplicationIconResult -> if (!synchronized(lock) { stopped }) onIcon(message.id, message.data)
                    else -> return message
                }
            }
        }

        internal fun run() {
            try {
                synchronized(mediaLock) {
                    if (synchronized(lock) { stopped }) return
                    if (closed || mediaState != MediaState.IDLE || listedWindows == null) throw IOException("Unexpected signaling state")
                    val oldTimeout = socket.soTimeout
                    try {
                        socket.soTimeout = HANDSHAKE_TIMEOUT_SECONDS.toInt() * 1000
                        synchronized(lock) {
                            if (stopped) return
                            send(socket, SignalMessage.WatchWindows)
                            started = true
                            busy = true
                        }
                        val startDeadline = timeouts.schedule({ runCatching { close() } }, HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        try {
                            if (receive(socket) != SignalMessage.WindowsWatching) throw IOException("Expected window watch response")
                        } finally { startDeadline.cancel(false) }
                        synchronized(lock) { busy = false; if (stopped) sendStop() }
                        var dirty = false
                        while (true) {
                            val message = if (dirty) SignalMessage.WindowsChanged else receiveWatchMessage()
                            dirty = false
                            when (message) {
                                SignalMessage.WindowsChanged -> {
                                    val refresh = synchronized(lock) {
                                        if (stopped) { sendStop(); false } else { busy = true; true }
                                    }
                                    if (!refresh) continue
                                    expectResponse(HANDSHAKE_TIMEOUT_SECONDS)
                                    val windows = try {
                                        readWindows {
                                            var response = receiveWatchMessage()
                                            while (response == SignalMessage.WindowsChanged) {
                                                dirty = true
                                                response = receiveWatchMessage()
                                            }
                                            response
                                        }
                                    } catch (_: HostCatalogUnavailableException) { null }
                                    finally { receivedResponse() }
                                    synchronized(lock) { busy = false; if (stopped) sendStop() }
                                    if (windows != null && !synchronized(lock) { stopped }) onWindows(windows)
                                }
                                SignalMessage.WindowsWatchStopped -> {
                                    if (!synchronized(lock) { stopSent }) throw IOException("Unexpected window watch stop")
                                    return
                                }
                                else -> throw IOException("Unexpected window watch message")
                            }
                        }
                    } finally {
                        synchronized(lock) { stopDeadline?.cancel(false); stopDeadline = null }
                        if (!socket.isClosed) socket.soTimeout = oldTimeout
                    }
                }
            } catch (error: Exception) {
                runCatching { close() }
                if (!synchronized(lock) { stopped }) onFailure(error)
            }
        }
    }

    fun performWindowAction(window: WindowInfo, action: WindowAction): Boolean = synchronized(mediaLock) {
        requireIdleSignaling()
        val snapshot = listedWindows ?: return false
        if (snapshot.none { it.id == window.id && it.applicationId == window.applicationId && it.title == window.title }) return false
        val id = window.id
        val timeout = timeouts.schedule({ runCatching { close() } }, HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        try {
            send(socket, SignalMessage.WindowActionRequest(id, action))
            val response = receive(socket) as? SignalMessage.WindowActionResult ?: throw IOException("Expected window action result")
            if (response.id != id) throw IOException("Unexpected window action result")
            listedWindows = null
            response.success
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        } finally { timeout.cancel(false) }
    }

    fun listDisplays(): List<DisplayInfo> = synchronized(mediaLock) {
        if (closed || mediaState != MediaState.IDLE) throw IOException("Unexpected signaling state")
        try {
            send(socket, SignalMessage.ListDisplays)
            when (val response = receive(socket)) {
                is SignalMessage.Displays -> response.values
                SignalMessage.CatalogUnavailable -> throw HostCatalogUnavailableException()
                else -> throw IOException("Expected display list")
            }
        } catch (error: Exception) {
            if (error !is HostCatalogUnavailableException) runCatching { close() }
            throw error
        }
    }

    fun receiveOffer(): String? {
        synchronized(mediaLock) {
            if (closed || readingOffer || mediaState !in setOf(MediaState.EXPECTING_OFFER, MediaState.CANCELLING_OFFER)) {
                throw IOException("Unexpected signaling state")
            }
            readingOffer = true
        }
        try {
            while (true) {
                val response = receive(socket)
                synchronized(mediaLock) {
                    if (mediaState == MediaState.CANCELLING_OFFER) {
                        when (response) {
                            SignalMessage.MediaStopped -> { finishMediaStop(); return null }
                            is SignalMessage.Offer, SignalMessage.TargetUnavailable, SignalMessage.CatalogUnavailable -> Unit
                            else -> throw IOException("Expected media stop response")
                        }
                    } else when (response) {
                        is SignalMessage.Offer -> { mediaState = MediaState.OFFER_RECEIVED; return response.sdp }
                        SignalMessage.TargetUnavailable -> { mediaState = MediaState.IDLE; return null }
                        SignalMessage.CatalogUnavailable -> {
                            mediaState = MediaState.IDLE
                            throw HostCatalogUnavailableException()
                        }
                        else -> throw IOException("Expected SDP offer")
                    }
                }
            }
        } catch (error: Exception) {
            // 取消しの送信中に閉じると、送信エラーでMacから届いた終了理由が失われる。
            if (error !is HostCatalogUnavailableException) synchronized(mediaLock) { runCatching { close() } }
            throw error
        } finally {
            synchronized(mediaLock) { readingOffer = false }
        }
    }

    fun sendAnswer(sdp: String) = synchronized(mediaLock) {
        if (closed || mediaState != MediaState.OFFER_RECEIVED) throw IOException("Unexpected signaling state")
        try {
            send(socket, SignalMessage.Answer(sdp))
            mediaState = MediaState.ANSWER_SENT
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        }
    }

    fun requestStreamingDisplays(onResult: (List<DisplayInfo>?) -> Unit) =
        requestStreamingCatalog(StreamingRequest.Displays(onResult))

    fun requestStreamingApplications(onResult: (List<ApplicationInfo>?) -> Unit) =
        requestStreamingCatalog(StreamingRequest.Applications(onResult))

    fun requestStreamingApplicationIcon(id: Long) = requestStreamingCatalog(StreamingRequest.Icon(id))

    private fun requestStreamingCatalog(request: StreamingRequest) = synchronized(mediaLock) {
        if (closed || mediaState != MediaState.ANSWER_SENT) throw IOException("Media is not streaming")
        if (request is StreamingRequest.Icon && streamingRequests.any { it.message == request.message }) return@synchronized
        streamingRequests.addLast(request)
        if (streamingRequests.size == 1) sendStreamingRequest(request.message)
    }

    private fun sendStreamingRequest(message: SignalMessage) {
        expectResponse(HANDSHAKE_TIMEOUT_SECONDS)
        send(socket, message)
    }

    @Synchronized private fun expectResponse(seconds: Long) {
        if (closed) throw EOFException("Signaling connection closed")
        responseTimeout?.cancel(false)
        lateinit var timer: ScheduledFuture<*>
        timer = timeouts.schedule({
            synchronized(this) {
                if (responseTimeout === timer) runCatching { close() }
            }
        }, seconds, TimeUnit.SECONDS)
        responseTimeout = timer
    }

    @Synchronized private fun receivedResponse() {
        responseTimeout?.cancel(false)
        responseTimeout = null
    }

    fun discardQueuedStreamingApplicationRequests() =
        discardQueuedStreamingRequests { it is StreamingRequest.Applications || it is StreamingRequest.Icon }

    fun discardQueuedStreamingDisplayRequests() = discardQueuedStreamingRequests { it is StreamingRequest.Displays }

    private fun discardQueuedStreamingRequests(matches: (StreamingRequest) -> Boolean) = synchronized(mediaLock) {
        val inFlight = streamingRequests.removeFirstOrNull() ?: return@synchronized
        streamingRequests.removeAll(matches)
        streamingRequests.addFirst(inFlight)
    }

    fun cancelPendingOffer(shouldCancel: () -> Boolean) = synchronized(mediaLock) {
        if (!closed && mediaState == MediaState.EXPECTING_OFFER && shouldCancel()) {
            requestMediaStop(MediaState.CANCELLING_OFFER)
        }
    }

    fun requestMediaStop(refreshWindow: Boolean = false) = synchronized(mediaLock) {
        if (closed || mediaState != MediaState.ANSWER_SENT) throw IOException("Unexpected signaling state")
        requestMediaStop(if (refreshWindow) MediaState.REFRESH_REQUESTED else MediaState.STOP_REQUESTED)
    }

    private fun requestMediaStop(nextState: MediaState) {
        try {
            expectResponse(20)
            while (streamingRequests.size > 1) streamingRequests.removeLast()
            if (streamingRequests.isEmpty()) send(socket, nextState.stopMessage)
            mediaState = nextState
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        }
    }

    fun awaitClosure(onCaptureChanged: () -> Unit, onCaptureUnavailable: (SignalMessage) -> Unit,
                     onWindowTitle: (SignalMessage.WindowTitle) -> Unit = {},
                     onApplicationIcon: (Long, ByteArray) -> Unit = { _, _ -> }): Boolean {
        val previousTimeout = synchronized(mediaLock) {
            if (closed || (mediaState != MediaState.ANSWER_SENT && !mediaState.stopping)) throw IOException("Unexpected signaling state")
            val timeout = socket.soTimeout
            socket.soTimeout = 0
            timeout
        }
        while (true) {
            val first = socket.inputStream.read()
            if (first == -1) return false
            when (val message = receive(socket, first)) {
                is SignalMessage.Displays, is SignalMessage.Applications,
                is SignalMessage.ApplicationIconResult, SignalMessage.CatalogUnavailable -> {
                    val request = synchronized(mediaLock) { receiveStreamingCatalog(message) } ?: continue
                    when (request) {
                        is StreamingRequest.Displays -> request.onResult((message as? SignalMessage.Displays)?.values)
                        is StreamingRequest.Applications -> request.onResult(request.pages.values.takeIf { message is SignalMessage.Applications })
                        is StreamingRequest.Icon -> onApplicationIcon(request.id, (message as SignalMessage.ApplicationIconResult).data)
                    }
                }
                is SignalMessage.WindowTitle -> onWindowTitle(message)
                SignalMessage.CaptureChanged -> onCaptureChanged()
                SignalMessage.TargetUnavailable, SignalMessage.CaptureFailed -> onCaptureUnavailable(message)
                SignalMessage.MediaStopped -> break
                else -> throw IOException("Unexpected signaling data")
            }
        }
        synchronized(mediaLock) {
            if (closed || !mediaState.stopping || streamingRequests.isNotEmpty()) {
                throw IOException("Unexpected signaling data")
            }
            socket.soTimeout = previousTimeout
            finishMediaStop()
        }
        return true
    }

    private fun finishMediaStop() {
        receivedResponse()
        mediaState = if (mediaState == MediaState.REFRESH_REQUESTED) MediaState.EXPECTING_OFFER else MediaState.IDLE
        listedWindows = null
        applicationsRequested = false
        launchableApplicationsRequested = false
    }

    private fun receiveStreamingCatalog(message: SignalMessage): StreamingRequest? {
        val request = streamingRequests.firstOrNull() ?: throw IOException("Unexpected catalog response")
        when (request) {
            is StreamingRequest.Displays -> if (message !is SignalMessage.Displays && message != SignalMessage.CatalogUnavailable) {
                throw IOException("Expected display list")
            }
            is StreamingRequest.Applications -> {
                if (message is SignalMessage.Applications) {
                    request.pages.append(message.values, message.next)
                    if (message.next != 0 && !mediaState.stopping) {
                        sendStreamingRequest(SignalMessage.ListApplications(message.next))
                        return null
                    }
                } else if (message != SignalMessage.CatalogUnavailable) throw IOException("Expected application list")
            }
            is StreamingRequest.Icon -> if (message !is SignalMessage.ApplicationIconResult || message.id != request.id) {
                throw IOException("Unexpected application icon")
            }
        }
        streamingRequests.removeFirst()
        if (mediaState.stopping) {
            send(socket, mediaState.stopMessage)
            return request.takeUnless { message is SignalMessage.Applications && message.next != 0 }
        }
        receivedResponse()
        streamingRequests.firstOrNull()?.let { sendStreamingRequest(it.message) }
        return request
    }

    override fun close() {
        closed = true
        receivedResponse()
        socket.close()
    }

    companion object {
        private const val TIMEOUT_MILLIS = 10_000
        private const val HANDSHAKE_TIMEOUT_SECONDS = 30L
        private val timeouts = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "komado-connection-timeouts").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        // 証明書の指紋はMacのQRコードから取得する。登録完了前に失敗した場合は呼び出し側で端末の仮の鍵を削除する。
        fun pair(host: String, port: Int, fingerprint: ByteArray, name: String, invitation: ByteArray,
                 signingKey: DeviceSigningKey, createSocket: () -> Socket = { Socket() },
                 saveRegistration: (UUID) -> Unit): AuthenticatedHostConnection {
            require(invitation.size == 32) { "Invalid invitation" }
            var sendingInvitation = false
            try {
                return connect(host, port, fingerprint, createSocket) { socket ->
                    val publicKey = signingKey.getOrCreatePublicKeyDER()
                    sendingInvitation = true
                    send(socket, SignalMessage.Pair(name, invitation, publicKey))
                    val challenge = receiveAuthentication(socket) as? SignalMessage.PairingChallenge
                        ?: throw IOException("Expected pairing challenge")
                    val proof = signingKey.signChallenge(challenge.value)
                    saveRegistration(challenge.deviceID)
                    sendProof(socket, proof, challenge.deviceID)
                }
            } catch (error: IOException) {
                // 送信を始めた招待は、応答を受け取れなくてもMacで消費済みの場合がある。
                val disconnected = error is EOFException || error is SocketException ||
                    error is SocketTimeoutException || error is UnknownHostException
                if (!sendingInvitation && disconnected) {
                    throw PairingConnectionUnavailable(error)
                }
                throw error
            }
        }

        fun reconnect(host: String, port: Int, fingerprint: ByteArray, deviceID: UUID,
                      signingKey: DeviceSigningKey, sharingID: UUID,
                      createSocket: () -> Socket = { Socket() }): AuthenticatedHostConnection =
            connect(host, port, fingerprint, createSocket) { socket ->
                send(socket, SignalMessage.Authenticate(deviceID, sharingID))
                val challenge = receiveAuthentication(socket) as? SignalMessage.Challenge
                    ?: throw IOException("Expected authentication challenge")
                sendProof(socket, signingKey.signChallenge(challenge.value), deviceID)
            }

        private fun connect(host: String, port: Int, fingerprint: ByteArray,
                            createSocket: () -> Socket,
                            handshake: (SSLSocket) -> UUID): AuthenticatedHostConnection {
            require(host.isNotBlank() && host.length <= 253 && host.none { it.isWhitespace() || it.isISOControl() })
            require(port in 1..65535)
            val trust = HostCertificateTrustManager(fingerprint)
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANDSHAKE_TIMEOUT_SECONDS)
            val transport = connectTransport(InetSocketAddress(host, port), createSocket)
            val delay = (deadline - System.nanoTime()).coerceAtLeast(0)
            val timeout = timeouts.schedule({ runCatching { transport.close() } }, delay, TimeUnit.NANOSECONDS)
            try {
                transport.keepAlive = true
                transport.soTimeout = TIMEOUT_MILLIS
                val socket = context.socketFactory.createSocket(transport, host, port, true) as SSLSocket
                try {
                    socket.soTimeout = TIMEOUT_MILLIS
                    val protocols = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }
                    if (protocols.isEmpty()) throw IOException("TLS 1.2 or later is unavailable")
                    socket.enabledProtocols = protocols.toTypedArray()
                    try {
                        socket.startHandshake()
                    } catch (error: SSLHandshakeException) {
                        if (generateSequence(error.cause) { it.cause }.any { it is CertificateException }) throw error
                        // Android 8.0では、TLSの途中で切断されても原因の例外が付かない。
                        throw SocketException("Could not establish a TLS connection").apply { initCause(error) }
                    }
                    val deviceID = handshake(socket)
                    if (transport.isClosed) throw SocketTimeoutException("Authentication timed out")
                    socket.soTimeout = 30_000
                    return AuthenticatedHostConnection(socket, deviceID)
                } catch (error: Exception) {
                    runCatching { socket.close() }
                    throw error
                }
            } catch (error: Exception) {
                runCatching { transport.close() }
                throw error
            } finally {
                timeout.cancel(false)
            }
        }

        private fun connectTransport(target: InetSocketAddress, createSocket: () -> Socket): Socket {
            val addresses = scopedAddresses(target).ifEmpty { listOf(target) }
            val timeout = (TIMEOUT_MILLIS / addresses.size).coerceAtLeast(1)
            var failure: IOException? = null
            for (address in addresses) {
                val socket = createSocket()
                try {
                    socket.connect(address, timeout)
                    return socket
                } catch (error: Exception) {
                    runCatching { socket.close() }
                    if (error !is IOException) throw error
                    failure = error
                }
            }
            throw checkNotNull(failure)
        }

        private fun scopedAddresses(target: InetSocketAddress): List<InetSocketAddress> {
            val address = target.address as? Inet6Address ?: return emptyList()
            if (!address.isLinkLocalAddress || address.scopeId != 0) return emptyList()
            // リンクローカルアドレスのスコープは接続する端末のインターフェースで決まる。
            return NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().mapNotNull { network ->
                try {
                    if (!network.isUp) return@mapNotNull null
                    InetSocketAddress(Inet6Address.getByAddress(null, address.address, network), target.port)
                } catch (_: IOException) {
                    null
                }
            }
        }

        private fun receiveAuthentication(socket: SSLSocket): SignalMessage =
            receive(socket).also { if (it == SignalMessage.Rejected) throw DeviceAuthenticationRejected() }

        private fun sendProof(socket: SSLSocket, proof: ByteArray, expectedID: UUID): UUID {
            send(socket, SignalMessage.Proof(proof))
            val accepted = receiveAuthentication(socket) as? SignalMessage.Accepted ?: throw IOException("Authentication rejected")
            if (accepted.deviceID != expectedID) throw IOException("Host returned an unexpected device ID")
            return accepted.deviceID
        }

        private fun send(socket: SSLSocket, message: SignalMessage) {
            val frame = SignalFrame.encode(SignalMessageCodec.encode(message))
            val output = socket.outputStream
            output.write(frame)
            output.flush()
        }

        private fun receive(socket: SSLSocket, first: Int = socket.inputStream.read()): SignalMessage {
            // 監視中の待機は無期限でも、途中まで届いたフレームには期限を設ける。
            val idle = socket.soTimeout == 0
            if (idle) socket.soTimeout = HANDSHAKE_TIMEOUT_SECONDS.toInt() * 1000
            val payload = try { SignalFrame.read(socket.inputStream, first) }
            finally { if (idle && !socket.isClosed) socket.soTimeout = 0 }
            val message = try { SignalMessageCodec.decode(payload) } catch (_: SignalMessageCodec.UnsupportedMessageException) {
                throw HostProtocolMismatchException(macNeedsUpdate = false)
            }
            return message.also {
                if (it is SignalMessage.ProtocolUnsupported) {
                    throw HostProtocolMismatchException(macNeedsUpdate = it.version <= SignalMessage.PROTOCOL_VERSION)
                }
                if (it is SignalMessage.PermissionRequired) throw HostPermissionException(it.permission)
                if (it == SignalMessage.SessionInactive) throw HostSessionInactiveException()
                if (it is SignalMessage.SessionEnded) throw HostSessionEndedException(it.reason)
            }
        }
    }
}
