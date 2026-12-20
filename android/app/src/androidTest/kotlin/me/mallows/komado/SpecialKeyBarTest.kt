package me.mallows.komado

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.TestHost
import me.mallows.komado.protocol.KeyboardKey
import me.mallows.komado.protocol.KeyboardText
import me.mallows.komado.protocol.KeyboardTextResult
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SpecialKeyBarTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun shortcutsKeepTheKeyboardAndSelectedModifiers() = verifyShortcuts(landscape = false)

    @Test fun landscapeShortcutsKeepVideoVisibleAndSelectedModifiers() = verifyShortcuts(landscape = true)

    @Test fun physicalKeysAndFallbackTextUseTheSameChannel() = withVideo(landscape = false) { scenario, channel ->
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun pressPhysicalKey(keyCode: Int, modifiers: Int = 0) {
            val downTime = SystemClock.uptimeMillis()
            instrumentation.sendKeySync(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0, modifiers))
            instrumentation.sendKeySync(KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0, 0))
        }
        val physicalShortcut = channel.nextMessage()
        pressPhysicalKey(KeyEvent.KEYCODE_T, KeyEvent.META_CTRL_ON)
        val physicalKey = TestHost.read<KeyboardKey>(physicalShortcut.get(5, TimeUnit.SECONDS))
        assertEquals(SpecialKey.T, physicalKey.key)
        assertEquals(4, physicalKey.modifiers)
        val physicalText = channel.nextMessage()
        // 日本語IMEが変換を始める場合もあるため、未処理のキーが届く経路を直接試す。
        scenario.onActivity { activity ->
            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        }
        val text = TestHost.read<KeyboardText>(physicalText.get(5, TimeUnit.SECONDS))
        assertEquals("a", text.text)
        assertEquals(physicalKey.sequence + 1, text.sequence)
        val ack = TestHost.reply(KeyboardTextResult(text.sequence, posted = true))
        assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(ack), false)))
        val fallbackMessage = channel.nextMessage()
        scenario.onActivity { activity ->
            val focused = activity.window.decorView.findFocus() as RemoteKeyboardView
            assertTrue(BaseInputConnection(focused, false).commitText("日本語😀", 1))
        }
        val fallback = TestHost.read<KeyboardText>(fallbackMessage.get(5, TimeUnit.SECONDS))
        assertEquals("日本語😀", fallback.text)
        assertEquals(text.sequence + 1, fallback.sequence)
        val fallbackAck = TestHost.reply(KeyboardTextResult(fallback.sequence, posted = true))
        assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(fallbackAck), false)))
        val returnMessage = channel.nextMessage()
        pressPhysicalKey(KeyEvent.KEYCODE_ENTER)
        val returnKey = TestHost.read<KeyboardKey>(returnMessage.get(5, TimeUnit.SECONDS))
        assertEquals(SpecialKey.ENTER, returnKey.key)
        assertEquals(fallback.sequence + 1, returnKey.sequence)
        val keypadMessage = channel.nextMessage()
        pressPhysicalKey(KeyEvent.KEYCODE_NUMPAD_ENTER)
        val keypadKey = TestHost.read<KeyboardKey>(keypadMessage.get(5, TimeUnit.SECONDS))
        assertEquals(SpecialKey.KEYPADENTER, keypadKey.key)
        assertEquals(returnKey.sequence + 1, keypadKey.sequence)
    }

    private fun verifyShortcuts(landscape: Boolean) = withVideo(landscape) { scenario, channel ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
        fun command() = compose.onNodeWithContentDescription(context.getString(R.string.modifier_command))
        fun pressCommand() { command().performScrollTo().performSemanticsAction(SemanticsActions.OnClick) }
        fun shift() = compose.onNodeWithContentDescription(context.getString(R.string.modifier_shift))
        val letter = hasText("T") and isEnabled()
        val video = compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
        fun waitForKeyboard(visible: Boolean) {
            compose.waitUntil(10_000) {
                var open = false
                scenario.onActivity {
                    open = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                open == visible
            }
        }
        waitForKeyboard(false)
        fun assertKeyName(name: Int) {
            compose.onNodeWithContentDescription(context.getString(name)).assertHasClickAction()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Text))
        }
        assertKeyName(R.string.modifier_control)
        assertKeyName(R.string.modifier_shift)
        assertKeyName(R.string.key_up)
        assertKeyName(R.string.key_right)
        val videoBeforeShortcut = if (landscape) video.getUnclippedBoundsInRoot() else null
        compose.onNode(keyboard).performClick()
        waitForKeyboard(true)
        if (landscape) {
            val escape = compose.onNodeWithText("Esc")
            compose.waitUntil(10_000) {
                val frame = video.getUnclippedBoundsInRoot()
                val keys = escape.getUnclippedBoundsInRoot()
                frame.bottom - frame.top >= 32.dp && frame.right - frame.left >= 48.dp &&
                    (frame.bottom <= keys.top || frame.right <= keys.left)
            }
            escape.assertIsDisplayed()
            command().assertIsDisplayed()
            val lastKey = shift().performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            assertEquals(lastKey.size.width.toFloat(), lastKey.boundsInRoot.width, 1f)
        }
        fun checkKey(key: SpecialKey, modifiers: Int, sequence: Long, press: () -> Unit) {
            val message = channel.nextMessage()
            press()
            val sent = TestHost.read<KeyboardKey>(message.get(10, TimeUnit.SECONDS))
            assertEquals(key, sent.key)
            assertEquals(modifiers, sent.modifiers)
            assertEquals(sequence, sent.sequence)
        }
        val control = compose.onNodeWithContentDescription(context.getString(R.string.modifier_control))
        control.performScrollTo().performClick().assertIsSelected()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        repeat(2) { index ->
            checkKey(SpecialKey.T, 4, index + 1L) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_T) }
            control.assertIsSelected()
            waitForKeyboard(true)
            compose.onNode(letter).assertDoesNotExist()
        }
        control.performClick().assertIsNotSelected()
        waitForKeyboard(true)
        scenario.onActivity { (it.currentFocus as RemoteKeyboardView).hideKeyboard() }
        waitForKeyboard(false)
        pressCommand()
        compose.waitUntil(10_000) { compose.onAllNodes(letter).fetchSemanticsNodes().size == 1 }
        command().assertIsSelected()
        assertKeyName(R.string.key_semicolon)
        assertKeyName(R.string.key_slash)
        if (videoBeforeShortcut != null) {
            val originalHeight = videoBeforeShortcut.bottom - videoBeforeShortcut.top
            // Android 8ではIMEが閉じた後にステータスバーの余白が戻る。
            compose.waitUntil(5_000) {
                val frame = video.getUnclippedBoundsInRoot()
                frame.bottom - frame.top == originalHeight
            }
            val videoDuringShortcut = video.getUnclippedBoundsInRoot()
            val letterBounds = compose.onNode(letter).getUnclippedBoundsInRoot()
            assertTrue("The shortcut keys should be beside the video", videoDuringShortcut.right <= letterBounds.left)
            val videoHeight = videoDuringShortcut.bottom - videoDuringShortcut.top
            if (videoHeight >= 176.dp) {
                val lastRow = compose.onNodeWithText("Space").getUnclippedBoundsInRoot()
                assertTrue("The last shortcut row should fit", lastRow.bottom <= videoDuringShortcut.bottom + 1.dp)
            }
        }
        shift().performScrollTo().performClick().assertIsSelected()
        repeat(2) { index ->
            checkKey(SpecialKey.T, 9, index + 3L) { compose.onNode(letter).performClick() }
            command().assertIsSelected()
            shift().assertIsSelected()
            compose.onNode(letter).assertIsDisplayed()
        }
        shift().performScrollTo().performClick().assertIsNotSelected()
        checkKey(SpecialKey.T, 1, 5L) { compose.onNode(letter).performClick() }
        pressCommand()
        command().assertIsNotSelected()
        compose.onNode(letter).assertDoesNotExist()
        waitForKeyboard(false)
        checkKey(SpecialKey.ESCAPE, 0, 6L) {
            compose.onNodeWithText("Esc").performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        }
    }

    private fun withVideo(landscape: Boolean, verify: (ActivityScenario<VideoActivity>, DataChannel) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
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
            try {
                val control = CompletableFuture<DataChannel>()
                val stream = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        val window = WindowInfo(1, 320, 240, "Editor", "Document", true, 123)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            control.complete(channel)
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                    scenario.onActivity {
                        it.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    }
                    compose.waitUntil(10_000) {
                        var orientationApplied = false
                        scenario.onActivity {
                            orientationApplied = it.resources.configuration.orientation == orientation
                        }
                        orientationApplied
                    }
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(15_000) { compose.onAllNodes(hasText("Document")).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText("Document").performClick()
                    compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    verify(scenario, control.get(10, TimeUnit.SECONDS))
                }
                stream.get(15, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }
}
