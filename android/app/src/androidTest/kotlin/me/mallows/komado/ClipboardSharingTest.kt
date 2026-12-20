package me.mallows.komado

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.TestHost
import me.mallows.komado.protocol.ClipboardOperation
import me.mallows.komado.protocol.ClipboardRequest
import me.mallows.komado.protocol.ClipboardResponse
import me.mallows.komado.protocol.ClipboardResult
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private typealias ClipboardStep = (ActivityScenario<VideoActivity>, DataChannel, LinkedBlockingQueue<ClipboardRequest>) -> Unit

class ClipboardSharingTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun manualCopyRequiresContinuousFocus() = withSharing { scenario, channel, requests ->
        scenario.onActivity { it.copy("Android original") }
        selectClipboardAction(R.string.clipboard_receive)
        waitForFocus(scenario, focused = true)
        val read = requests.next(ClipboardOperation.Get)
        lateinit var dialog: Dialog
        scenario.onActivity { activity -> dialog = Dialog(activity).apply { show() } }
        waitForFocus(scenario, focused = false)
        scenario.onActivity { dialog.dismiss() }
        waitForFocus(scenario, focused = true)
        channel.reply(read, ClipboardResult.Text("Stale Mac copy"))
        selectClipboardAction(R.string.clipboard_receive)
        waitForFocus(scenario, focused = true)
        val newRead = requests.next(ClipboardOperation.Get)
        scenario.onActivity { assertEquals("Android original", it.clipboardText()) }
        channel.reply(newRead, ClipboardResult.Text("Fresh Mac copy"))
        compose.waitUntil(5_000) {
            var received = false
            scenario.onActivity { received = it.clipboardText() == "Fresh Mac copy" }
            received
        }

        selectClipboardAction(R.string.clipboard_send)
        waitForFocus(scenario, focused = true)
        channel.reply(requests.next(ClipboardOperation.Prepare), ClipboardResult.Ready)
        channel.reply(requests.next(ClipboardOperation.Set("Fresh Mac copy")), ClipboardResult.Changed)
        selectClipboardAction(R.string.clipboard_send)
        waitForFocus(scenario, focused = true)
        channel.reply(requests.next(ClipboardOperation.Prepare), ClipboardResult.Ready)
        channel.reply(requests.next(ClipboardOperation.Set("Fresh Mac copy")), ClipboardResult.Ok)
    }

    @Test fun automaticConflictsPreserveLocalCopiesAndSyncTheNextChange() = withSharing { scenario, channel, requests ->
        scenario.onActivity { it.copy("Android original") }
        selectClipboardAction(R.string.clipboard_automatic)
        dismissClipboardMenu()
        waitForFocus(scenario, focused = true)
        channel.reply(requests.next(ClipboardOperation.AutoStart), ClipboardResult.Started)

        val firstPoll = requests.next(ClipboardOperation.AutoPoll)
        scenario.onActivity { it.copy("Android during poll") }
        channel.reply(firstPoll, ClipboardResult.Text("Mac during poll"))
        val nextPoll = requests.next(ClipboardOperation.AutoPoll)
        scenario.onActivity { assertEquals("Android during poll", it.clipboardText()) }
        channel.reply(nextPoll, ClipboardResult.Unchanged)

        scenario.onActivity { it.copy("Android before conflict") }
        channel.reply(requests.next(ClipboardOperation.AutoPrepare), ClipboardResult.Ready)
        channel.reply(requests.next(ClipboardOperation.AutoSet("Android before conflict")), ClipboardResult.Changed)
        channel.reply(requests.next(ClipboardOperation.AutoPoll), ClipboardResult.Unchanged)

        scenario.onActivity { it.copy("Android after conflict") }
        channel.reply(requests.next(ClipboardOperation.AutoPrepare), ClipboardResult.Ready)
        channel.reply(requests.next(ClipboardOperation.AutoSet("Android after conflict")), ClipboardResult.Ok)

        val pollBeforeDisabling = requests.next(ClipboardOperation.AutoPoll)
        selectClipboardAction(R.string.clipboard_automatic)
        dismissClipboardMenu()
        waitForFocus(scenario, focused = true)
        channel.reply(pollBeforeDisabling, ClipboardResult.Text("Mac after disabling"))
        selectClipboardAction(R.string.clipboard_send)
        waitForFocus(scenario, focused = true)
        val manual = requests.next(ClipboardOperation.Prepare)
        scenario.onActivity { assertEquals("Android after conflict", it.clipboardText()) }
        channel.reply(manual, ClipboardResult.Unavailable)
    }

    @Test fun automaticSyncResumesWithoutSendingCopiesMadeWhileAway() = withSharing(beforeResume = { scenario, channel, requests ->
        selectClipboardAction(R.string.clipboard_automatic)
        dismissClipboardMenu()
        waitForFocus(scenario, focused = true)
        channel.reply(requests.next(ClipboardOperation.AutoStart), ClipboardResult.Started)
        requests.next(ClipboardOperation.AutoPoll)
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.onActivity { it.copy("While away") }
        scenario.moveToState(Lifecycle.State.RESUMED)
    }) { scenario, channel, requests ->
        channel.reply(requests.next(ClipboardOperation.AutoStart), ClipboardResult.Started)
        channel.reply(requests.next(ClipboardOperation.AutoPoll), ClipboardResult.Unchanged)
        scenario.onActivity {
            assertEquals("While away", it.clipboardText())
            it.copy("After resume")
        }
        channel.reply(requests.next(ClipboardOperation.AutoPrepare), ClipboardResult.Ready)
        channel.reply(requests.next(ClipboardOperation.AutoSet("After resume")), ClipboardResult.Ok)
    }

    private fun selectClipboardAction(label: Int) {
        compose.onNodeWithText(context.getString(R.string.more)).performClick()
        val text = hasText(context.getString(label))
        compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(text)
        val action = if (label == R.string.clipboard_automatic) text and isToggleable() else text
        compose.waitUntil(5_000) { compose.onAllNodes(action and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(action and isEnabled()).performClick()
        compose.waitForIdle()
    }

    private fun dismissClipboardMenu() {
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and hasAnyAncestor(isDialog()))
            .performSemanticsAction(SemanticsActions.Dismiss)
    }

    private fun withSharing(beforeResume: ClipboardStep? = null, test: ClipboardStep) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            val channels = LinkedBlockingQueue<DataChannel>()
            val finished = CountDownLatch(1)
            val requests = LinkedBlockingQueue<ClipboardRequest>()
            try {
                val stream = executor.submit {
                    fun serve(resuming: Boolean) = server.acceptAuthenticated(device).use { socket ->
                        if (resuming) {
                            assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.ResumeAllowed)
                        }
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            channel.registerObserver(object : DataChannel.Observer {
                                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                                override fun onStateChange() = Unit
                                override fun onMessage(buffer: DataChannel.Buffer) {
                                    val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                                    requests.add(TestHost.read<ClipboardRequest>(bytes))
                                }
                            })
                            channels.add(channel)
                            if (!resuming && beforeResume != null) assertEquals(-1, socket.inputStream.read())
                            else assertTrue(finished.await(45, TimeUnit.SECONDS))
                        }
                    }
                    serve(resuming = false)
                    if (beforeResume != null) serve(resuming = true)
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    fun runStep(step: ClipboardStep) {
                        compose.waitUntil(30_000) {
                            if (stream.isDone) stream.get()
                            channels.isNotEmpty() && compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty()
                        }
                        step(scenario, channels.remove(), requests)
                    }
                    if (beforeResume != null) runStep(beforeResume)
                    runStep(test)
                }
                finished.countDown()
                stream.get(5, TimeUnit.SECONDS)
            } finally {
                finished.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun waitForFocus(scenario: ActivityScenario<VideoActivity>, focused: Boolean) = compose.waitUntil(5_000) {
        var matches = false
        scenario.onActivity { matches = it.hasWindowFocus() == focused }
        matches
    }

    private fun VideoActivity.copy(text: String) = getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText("Test", text))

    private fun VideoActivity.clipboardText() = getSystemService(ClipboardManager::class.java)
        .primaryClip?.getItemAt(0)?.text?.toString()

    private fun LinkedBlockingQueue<ClipboardRequest>.next(operation: ClipboardOperation): ClipboardRequest {
        val request = poll(5, TimeUnit.SECONDS)
        assertEquals(operation, request?.operation)
        return requireNotNull(request)
    }

    private fun DataChannel.reply(request: ClipboardRequest, result: ClipboardResult) {
        val encoded = TestHost.reply(ClipboardResponse(request.sequence, result))
        assertTrue(send(DataChannel.Buffer(ByteBuffer.wrap(encoded), false)))
    }
}
