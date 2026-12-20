package me.mallows.komado

import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.ControlInput
import me.mallows.komado.protocol.TestHost
import me.mallows.komado.protocol.KeyboardText
import me.mallows.komado.protocol.KeyboardKey
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.ControlResponse
import me.mallows.komado.protocol.HostPermission
import me.mallows.komado.protocol.HostSessionEndReason
import me.mallows.komado.protocol.KeyboardPreview
import me.mallows.komado.protocol.KeyboardTextResult
import me.mallows.komado.protocol.PointerDrag
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.DataChannel
import org.webrtc.JavaI420Buffer
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class VideoActivityFullscreenTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val video get() = compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))

    @Test fun aDialogReleasesAnActiveMouseDragWithoutEndingSharing() {
        val drags = LinkedBlockingQueue<PointerDrag>()
        withVideoSession(onChannel = { channel ->
            channel.registerObserver(object : DataChannel.Observer {
                override fun onStateChange() = Unit
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onMessage(buffer: DataChannel.Buffer) {
                    val data = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                    runCatching { TestHost.read<PointerDrag>(data) }.getOrNull()?.let(drags::add)
                }
            })
        }) { scenario, _ ->
            video.performMouseInput {
                moveTo(center)
                press()
                moveTo(center + Offset(width / 4f, 0f))
            }
            assertEquals(PointerDrag.Phase.BEGIN, drags.poll(5, TimeUnit.SECONDS)?.phase)
            val move = requireNotNull(drags.poll(5, TimeUnit.SECONDS))
            assertEquals(PointerDrag.Phase.MOVE, move.phase)
            lateinit var dialog: AlertDialog
            scenario.onActivity { activity ->
                dialog = AlertDialog.Builder(activity).setMessage("Test dialog").show()
            }
            try {
                compose.waitUntil(5_000) {
                    var focused = true
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    !focused
                }
                val end = requireNotNull(drags.poll(5, TimeUnit.SECONDS)) { "The drag must end when the dialog takes focus" }
                assertEquals(PointerDrag.Phase.END, end.phase)
                assertEquals(move.x, end.x)
                assertEquals(move.y, end.y)
            } finally {
                scenario.onActivity { dialog.dismiss() }
                video.performMouseInput { release() }
            }
            assertNull(drags.poll(300, TimeUnit.MILLISECONDS))
            textNode(R.string.keyboard).assertIsDisplayed()
            video.performMouseInput {
                moveTo(center)
                press()
                moveTo(center + Offset(width / 4f, 0f))
                release()
            }
            for (phase in listOf(PointerDrag.Phase.BEGIN, PointerDrag.Phase.MOVE, PointerDrag.Phase.END)) {
                assertEquals(phase, drags.poll(5, TimeUnit.SECONDS)?.phase)
            }
        }
    }

    @Test fun lastFrameRemainsVisibleWhenFullscreenChangesWithoutNewFrames() {
        val sending = AtomicBoolean(true)
        withVideoSession(sendFrames = sending::get) { _, _ ->
            compose.waitUntil(10_000) { displaysTestFrame() }
            sending.set(false)
            val normalHeight = video.fetchSemanticsNode().boundsInWindow.height
            enterFullscreen()
            compose.waitUntil(10_000) { video.fetchSemanticsNode().boundsInWindow.height > normalHeight }
            compose.waitUntil(10_000) { displaysTestFrame() }
            val fullscreenHeight = video.fetchSemanticsNode().boundsInWindow.height
            textNode(R.string.exit_fullscreen).performClick()
            textNode(R.string.more).assertIsDisplayed()
            compose.waitUntil(10_000) { video.fetchSemanticsNode().boundsInWindow.height < fullscreenHeight }
            compose.waitUntil(10_000) { displaysTestFrame() }
        }
    }

    @Test fun movingFullscreenControlsExposesTheVideoWithoutSendingInput() {
        val firstInput = CompletableFuture<ByteArray>()
        withVideoSession(onChannel = { it.nextMessage().thenAccept(firstInput::complete) }) { scenario, _ ->
            enterFullscreen()
            compose.waitUntil(10_000) { systemBarsMatch(scenario, visible = false) }
            val bounds = video.fetchSemanticsNode().boundsInWindow
            val handle = compose.onNodeWithContentDescription(context.getString(R.string.move_controls_down))
            val start = handle.fetchSemanticsNode().boundsInWindow.center
            val target = Offset(start.x * 0.8f, bounds.top + bounds.height * 0.45f)
            handle.performTouchInput { swipe(center, center + (target - start)) }
            val covered = handle.fetchSemanticsNode().boundsInWindow.center
            assertTrue((target - covered).getDistance() < bounds.minDimension * 0.1f)
            handle.performTouchInput { click(center) }
            val moved = compose.onNodeWithContentDescription(context.getString(R.string.move_controls_up))
            assertTrue(moved.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.top > bounds.center.y)
            assertFalse(firstInput.isDone)
            video.performTouchInput { click(covered - bounds.topLeft) }
            TestHost.read<PointerClick>(firstInput.get(5, TimeUnit.SECONDS))
            textNode(R.string.exit_fullscreen).performClick()
            textNode(R.string.more).assertIsDisplayed()
        }
    }

    @Test fun fullscreenExpandsVideoAndCanBeExitedAfterRotation() {
        withVideoSession { scenario, _ ->
            compose.withRestoredOrientation {
                val normalHeight = video.fetchSemanticsNode().boundsInWindow.height
                enterFullscreen()
                compose.waitUntil(10_000) { systemBarsMatch(scenario, visible = false) }
                compose.waitUntil(10_000) { video.fetchSemanticsNode().boundsInWindow.height > normalHeight }
                compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
                textNode(R.string.exit_fullscreen).assertIsDisplayed()
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                textNode(R.string.more).assertIsDisplayed()
            }
        }
    }

    @Test fun aTapEndsTheCurrentCompositionBeforeSelectingAnotherField() = checkFieldChange {
        video.performTouchInput { click(center) }
    }

    @Test fun aMouseClickKeepsTheKeyboardConnectedWhileChangingFields() = checkFieldChange {
        video.performMouseInput {
            click(center)
            exit()
        }
    }

    private fun checkFieldChange(selectField: () -> Unit) {
        val messages = LinkedBlockingQueue<ByteArray>()
        val control = CompletableFuture<DataChannel>()
        withVideoSession(onChannel = { channel ->
            channel.registerObserver(object : DataChannel.Observer {
                override fun onStateChange() = Unit
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onMessage(buffer: DataChannel.Buffer) {
                    messages.add(ByteArray(buffer.data.remaining()).also { buffer.data.get(it) })
                }
            })
            control.complete(channel)
        }) { scenario, _ ->
            val channel = control.get(10, TimeUnit.SECONDS)
            compose.waitUntil(10_000) { displaysTestFrame() }
            var lastSequence: Long? = null
            fun next(): ControlInput {
                while (true) {
                    val input = TestHost.input(requireNotNull(messages.poll(5, TimeUnit.SECONDS)))
                    lastSequence?.let { assertEquals(it + 1, input.sequence) }
                    lastSequence = input.sequence
                    // クリック後にマウスの移動が届く場合も、入力の順序を検証する。
                    if (input !is PointerMove) return input
                    assertEquals(3L, input.captureRevision)
                }
            }
            fun reply(bytes: ByteArray) = assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)))
            lateinit var input: InputConnection
            lateinit var keyboard: RemoteKeyboardView
            scenario.onActivity { activity ->
                keyboard = activity.window.decorView.allViews.filterIsInstance<RemoteKeyboardView>().single()
                input = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            }
            fun changeLayout(revision: Long, height: Int, draft: String): KeyboardPreview {
                scenario.onActivity { assertTrue(input.setComposingText(draft, 1)) }
                val preview = next() as KeyboardPreview
                reply("""["1","pointer.layout","$revision","320","$height"]""".encodeToByteArray())
                // 同じチャネルの応答を待ち、座標の更新が届いた後にタップする。
                reply(preview.encode())
                compose.waitUntil(5_000) { keyboard.previewText == draft }
                return preview
            }
            val preview = changeLayout(2, 300, "まえ")
            video.performTouchInput { click(center) }
            scenario.onActivity { assertEquals("まえ", keyboard.previewText) }
            assertNull(messages.poll())
            assertEquals(preview.sequence, changeLayout(3, 240, "前").composition)
            selectField()
            scenario.onActivity { assertEquals(keyboard, it.currentFocus) }
            val first = next() as KeyboardText
            assertEquals("前", first.text)
            assertEquals(preview.sequence, first.composition)
            reply(TestHost.reply(KeyboardTextResult(first.sequence, posted = true)))
            val click = next() as PointerClick
            assertEquals(3L, click.captureRevision)
            assertEquals(first.sequence + 1, click.sequence)
            scenario.onActivity {
                assertTrue(input.finishComposingText())
                assertTrue(input.setComposingText("次", 1))
            }
            val following = next() as KeyboardPreview
            assertEquals(following.sequence, following.composition)
            assertEquals(click.sequence, following.focus)
            reply("""["1","keyboard.focus","${click.sequence}","text"]""".encodeToByteArray())
            reply(preview.encode())
            reply(following.encode())
            compose.waitUntil(5_000) { keyboard.previewText == "次" }
            scenario.onActivity { assertTrue(input.commitText("次", 1)) }
            val second = next() as KeyboardText
            assertEquals("次", second.text)
            assertEquals(following.sequence, second.composition)
            assertEquals(click.sequence, second.focus)
            reply(TestHost.reply(KeyboardTextResult(second.sequence, posted = true)))
        }
    }

    @Test fun fullscreenShowsCompositionOnlyAfterConfirmationAndSendsOnlyCommittedText() {
        val control = CompletableFuture<DataChannel>()
        withVideoSession(onChannel = { control.complete(it) }) { scenario, _ ->
            val channel = control.get(10, TimeUnit.SECONDS)
            enterFullscreen()
            compose.onNodeWithContentDescription(context.getString(R.string.keyboard)).performClick()
            compose.waitUntil(10_000) {
                var visible = false
                scenario.onActivity {
                    visible = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                visible
            }
            val request = channel.nextMessage()
            lateinit var input: InputConnection
            scenario.onActivity { activity ->
                val keyboard = activity.window.decorView.allViews.filterIsInstance<RemoteKeyboardView>().single()
                input = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
                assertTrue(input.setComposingText("にほん", 1))
            }
            val preview = ControlResponse.decode(request.get(5, TimeUnit.SECONDS)) as KeyboardPreview
            compose.onNodeWithText("にほん").assertDoesNotExist()
            compose.onNodeWithText("••••").assertIsDisplayed()
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(preview.encode()), false)))
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("にほん")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("にほん").assertIsDisplayed()
            val committed = channel.nextMessage()
            scenario.onActivity { assertTrue(input.commitText("日本", 1)) }
            val message = TestHost.read<KeyboardText>(committed.get(5, TimeUnit.SECONDS))
            assertEquals("日本", message.text)
            assertEquals(preview.sequence + 1, message.sequence)
            assertEquals(preview.sequence, message.composition)
            val result = TestHost.reply(KeyboardTextResult(message.sequence, posted = true))
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(result), false)))
            compose.onNodeWithText("にほん").assertDoesNotExist()
            compose.onNodeWithText("••••").assertDoesNotExist()
        }
    }

    @Test fun fullscreenKeepsKeyboardAndShortcutsAvailableAfterRotation() {
        val control = CompletableFuture<DataChannel>()
        withVideoSession(onChannel = { control.complete(it) }) { scenario, _ ->
            compose.withRestoredOrientation {
                val channel = control.get(10, TimeUnit.SECONDS)
                fun keyboardVisible(): Boolean {
                    var visible = false
                    scenario.onActivity {
                        visible = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    }
                    return visible
                }
                fun useKeyboard() {
                    val keyboard = compose.onNodeWithContentDescription(context.getString(R.string.keyboard))
                    keyboard.assertIsDisplayed()
                    if (!keyboardVisible()) keyboard.performClick()
                    compose.waitUntil(10_000) {
                        keyboardVisible() && compose.onAllNodes(hasText("Esc") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                    }
                    val escape = channel.nextMessage()
                    compose.onNodeWithText("Esc").performScrollTo().assertIsDisplayed().performClick()
                    assertEquals(SpecialKey.ESCAPE, TestHost.read<KeyboardKey>(escape.get(10, TimeUnit.SECONDS)).key)
                    val command = compose.onNodeWithContentDescription(context.getString(R.string.modifier_command))
                        .performScrollTo().assertIsDisplayed()
                    var rightEdge = 0
                    scenario.onActivity {
                        val root = it.window.decorView
                        val navigation = ViewCompat.getRootWindowInsets(root)?.getInsets(WindowInsetsCompat.Type.navigationBars())
                        rightEdge = root.width - (navigation?.right ?: 0)
                    }
                    assertTrue(command.fetchSemanticsNode().boundsInWindow.right <= rightEdge + 1)
                    command.performTouchInput { click(center) }
                    command.assertIsSelected()
                    assertTrue(keyboardVisible())
                    val shortcut = channel.nextMessage()
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_T)
                    val key = TestHost.read<KeyboardKey>(shortcut.get(10, TimeUnit.SECONDS))
                    assertEquals(SpecialKey.T, key.key)
                    assertEquals(1, key.modifiers)
                    command.assertIsSelected().performClick().assertIsNotSelected()
                    compose.waitUntil(10_000) {
                        keyboardVisible() && compose.onAllNodes(hasText(context.getString(R.string.exit_fullscreen))).fetchSemanticsNodes().isEmpty()
                    }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    compose.waitUntil(10_000) { !keyboardVisible() && systemBarsMatch(scenario, visible = false) }
                    compose.waitUntil(10_000) { runCatching { textNode(R.string.exit_fullscreen).assertIsDisplayed() }.isSuccess }
                }
                enterFullscreen()
                useKeyboard()
                compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
                compose.waitUntil(10_000) {
                    var landscape = false
                    scenario.onActivity {
                        val root = it.window.decorView
                        landscape = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                            root.width > root.height && root.hasWindowFocus()
                    }
                    landscape && systemBarsMatch(scenario, visible = false)
                }
                useKeyboard()
            }
        }
    }

    @Test fun hostDecliningResumeExitsFullscreenAndExplainsWhy() {
        withVideoSession(denyResume = true) { _, disconnect ->
            enterFullscreen()
            textNode(R.string.exit_fullscreen).assertIsDisplayed()
            disconnect.countDown()
            val stopped = hasText(context.getString(R.string.reconnect_stopped))
            compose.waitUntil(15_000) { compose.onAllNodes(stopped).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(stopped).assertIsDisplayed()
            textNode(R.string.exit_fullscreen).assertDoesNotExist()
        }
    }

    @Test fun reconnectingToTheSameShareKeepsFullscreen() {
        withVideoSession(resumeSharing = true) { scenario, disconnect ->
            enterFullscreen()
            compose.waitUntil(10_000) { systemBarsMatch(scenario, visible = false) }
            disconnect.countDown()
            val reconnecting = hasText(context.getString(R.string.screen_reconnecting))
            compose.waitUntil(15_000) { compose.onAllNodes(reconnecting).fetchSemanticsNodes().isNotEmpty() }
            textNode(R.string.exit_fullscreen).assertIsDisplayed()
            compose.waitUntil(20_000) { keepsScreenOn(scenario) }
            textNode(R.string.exit_fullscreen).assertIsDisplayed()
            assertTrue(systemBarsMatch(scenario, visible = false))
            video.performTouchInput { click(center) }
            val stopped = hasText(context.getString(R.string.mac_sharing_stopped))
            compose.waitUntil(15_000) { compose.onAllNodes(stopped).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test fun lostTargetExitsFullscreenBeforeChoosingAnotherWindow() {
        val replacement = WindowInfo(7, 320, 240, "Editor", "Replacement document", true, 42)
        withVideoSession(windowAfterRemoval = replacement) { scenario, removeTarget ->
            compose.withRestoredOrientation {
                compose.waitUntil(5_000) { keepsScreenOn(scenario) }
                enterFullscreen()
                assertTrue(keepsScreenOn(scenario))
                compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
                compose.waitUntil(10_000) { systemBarsMatch(scenario, visible = false) }
                removeTarget.countDown()
                val window = hasText(replacement.title)
                compose.waitUntil(15_000) { compose.onAllNodes(window).fetchSemanticsNodes().isNotEmpty() }
                compose.waitUntil(10_000) { systemBarsMatch(scenario, visible = true) && !keepsScreenOn(scenario) }
                compose.onNode(window).performClick()
                val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                compose.waitUntil(20_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                compose.waitUntil(5_000) { keepsScreenOn(scenario) }
                textNode(R.string.exit_fullscreen).assertDoesNotExist()
                textNode(R.string.more).assertIsDisplayed()
                compose.onNode(keyboard).performClick()
                compose.waitUntil(10_000) {
                    var focused = false
                    scenario.onActivity { focused = it.window.decorView.findFocus() is RemoteKeyboardView }
                    focused
                }
            }
        }
    }

    @Test fun macBecomingInactiveExitsFullscreenAndAllowsResumingTheSameShare() =
        checkSharingCanResumeAfter(SignalMessage.SessionInactive, R.string.mac_session_inactive)

    @Test fun screenRecordingPermissionLossExitsFullscreenAndAllowsResumingTheSameShare() =
        checkSharingCanResumeAfter(SignalMessage.PermissionRequired(HostPermission.SCREEN_RECORDING), R.string.mac_screen_recording_required)

    private fun checkSharingCanResumeAfter(notice: SignalMessage, message: Int) {
        withVideoSession(endNotice = notice, resumeSharing = true) { _, disconnect ->
            enterFullscreen()
            disconnect.countDown()
            val prompt = hasText(context.getString(message))
            compose.waitUntil(15_000) { compose.onAllNodes(prompt).fetchSemanticsNodes().isNotEmpty() }
            textNode(R.string.exit_fullscreen).assertDoesNotExist()
            textNode(R.string.resume_sharing).assertIsDisplayed().performClick()
            val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
            compose.waitUntil(20_000) {
                runCatching { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
            video.performTouchInput { click(center) }
            val stopped = hasText(context.getString(R.string.mac_sharing_stopped))
            compose.waitUntil(15_000) { compose.onAllNodes(stopped).fetchSemanticsNodes().isNotEmpty() }
            textNode(R.string.return_to_macs).performClick()
        }
    }

    @Test fun hostStoppingSharingExitsFullscreenWithoutReconnecting() {
        withVideoSession(endNotice = SignalMessage.SessionEnded(HostSessionEndReason.HOST_STOPPED)) { _, disconnect ->
            enterFullscreen()
            textNode(R.string.exit_fullscreen).assertIsDisplayed()
            disconnect.countDown()
            val prompt = hasText(context.getString(R.string.mac_sharing_stopped))
            compose.waitUntil(15_000) { compose.onAllNodes(prompt).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(prompt).assertIsDisplayed()
            textNode(R.string.exit_fullscreen).assertDoesNotExist()
            textNode(R.string.retry_application_selection).assertDoesNotExist()
            textNode(R.string.resume_sharing).assertDoesNotExist()
        }
    }

    @Test fun keyDuringControlChannelClosureKeepsTheMacsStopNotice() {
        val senderChannel = CompletableFuture<DataChannel>()
        withVideoSession(endNotice = SignalMessage.SessionEnded(HostSessionEndReason.HOST_STOPPED),
            onChannel = { senderChannel.complete(it) }) { scenario, disconnect ->
            val channel = senderChannel.get(5, TimeUnit.SECONDS)
            scenario.onActivity { activity ->
                val keyboard = activity.window.decorView.allViews.filterIsInstance<RemoteKeyboardView>().single()
                // UIスレッドがチャネルの終了通知を処理する前に、キー入力を届ける。
                channel.close()
                val deadline = SystemClock.uptimeMillis() + 2_000
                while (channel.state() != DataChannel.State.CLOSED && SystemClock.uptimeMillis() < deadline) {
                    SystemClock.sleep(10)
                }
                assertEquals(DataChannel.State.CLOSED, channel.state())
                assertFalse(keyboard.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
            }
            disconnect.countDown()
            val stopped = textNode(R.string.mac_sharing_stopped)
            compose.waitUntil(10_000) {
                val ending = hasText(context.getString(R.string.mac_sharing_stopped)) or
                    hasText(context.getString(R.string.screen_disconnected))
                compose.onAllNodes(ending).fetchSemanticsNodes().isNotEmpty()
            }
            stopped.assertIsDisplayed()
            textNode(R.string.return_to_macs).assertIsDisplayed()
        }
    }

    @Test fun hostStoppingSharingDismissesTheMenuAndOffersReturnToMacs() = compose.withRestoredOrientation {
        withVideoSession(endNotice = SignalMessage.SessionEnded(HostSessionEndReason.HOST_STOPPED)) { scenario, disconnect ->
            compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
            val back = hasText(context.getString(R.string.back))
            compose.waitUntil(10_000) {
                compose.onAllNodes(back).fetchSemanticsNodes().isNotEmpty() &&
                    video.fetchSemanticsNode().boundsInWindow.run { width > height }
            }
            // 回転アニメーション中はタップが別のボタンに当たることがある。
            textNode(R.string.more).performSemanticsAction(SemanticsActions.OnClick)
            val menu = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
            menu.assertIsDisplayed()
            disconnect.countDown()
            val stopped = hasText(context.getString(R.string.mac_sharing_stopped))
            compose.waitUntil(15_000) { compose.onAllNodes(stopped).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(stopped).assertIsDisplayed()
            menu.assertDoesNotExist()
            textNode(R.string.retry_application_selection).assertDoesNotExist()
            textNode(R.string.return_to_macs).assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
    }

    @Test fun captureFailureExitsFullscreenAndAllowsResumingTheSameShare() =
        checkSharingCanResumeAfter(SignalMessage.SessionEnded(HostSessionEndReason.CAPTURE_FAILED), R.string.mac_capture_failed)

    @Test fun macDisplaySleepExitsFullscreenAndAllowsResumingTheSameShare() =
        checkSharingCanResumeAfter(SignalMessage.SessionEnded(HostSessionEndReason.DISPLAY_SLEEP), R.string.mac_display_sleep)

    @Test fun accessibilityPermissionLossShowsInstructionsWithUnconfirmedText() {
        val text = "確認用"
        withVideoSession(endNotice = SignalMessage.PermissionRequired(HostPermission.ACCESSIBILITY),
            unconfirmedText = text) { scenario, disconnect ->
            textNode(R.string.keyboard).performClick()
            compose.waitUntil(5_000) {
                var focused = false
                scenario.onActivity { focused = it.window.decorView.findFocus() is RemoteKeyboardView }
                focused
            }
            scenario.onActivity { activity ->
                val keyboard = activity.window.decorView.findFocus() as RemoteKeyboardView
                assertTrue(requireNotNull(keyboard.onCreateInputConnection(EditorInfo())).commitText(text, 1))
            }
            disconnect.countDown()
            val warning = hasText(context.getString(R.string.text_delivery_unconfirmed))
            val permission = hasText(context.getString(R.string.mac_accessibility_required))
            compose.waitUntil(15_000) {
                compose.onAllNodes(warning).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(permission).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(warning).assertIsDisplayed()
            compose.onNode(permission).assertIsDisplayed()
            textNode(R.string.retry_view_only).assertIsDisplayed()
            textNode(R.string.retry_control).assertIsDisplayed()
            compose.withRestoredOrientation {
                compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
                compose.onNode(warning).assertIsDisplayed()
                compose.onNode(permission).assertIsDisplayed()
                textNode(R.string.retry_view_only).assertIsDisplayed()
                textNode(R.string.retry_control).assertIsDisplayed()
            }
            scenario.recreate()
            compose.onNode(warning).assertIsDisplayed()
            compose.onNode(permission).assertIsDisplayed()
            textNode(R.string.retry_view_only).assertIsDisplayed()
            textNode(R.string.retry_control).assertIsDisplayed()
        }
    }

    private fun withVideoSession(
        denyResume: Boolean = false,
        endNotice: SignalMessage? = null,
        resumeSharing: Boolean = false,
        sendFrames: () -> Boolean = { true },
        windowAfterRemoval: WindowInfo? = null,
        unconfirmedText: String? = null,
        onChannel: (DataChannel) -> Unit = {},
        test: (ActivityScenario<VideoActivity>, CountDownLatch) -> Unit,
    ) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        // API 37のエミュレーターではH.264デコーダーが映像を返さないことがある。
                        streamTestVideo(socket, createFrame = ::testFrame, codec = "VP8", sendFrames = sendFrames) { channel ->
                            onChannel(channel)
                            val pendingText = unconfirmedText?.let { channel.nextMessage() }
                            assertTrue(disconnect.await(45, TimeUnit.SECONDS))
                            if (pendingText != null) {
                                val input = TestHost.read<KeyboardText>(pendingText.get(5, TimeUnit.SECONDS))
                                assertEquals(unconfirmedText, input.text)
                            }
                            if (endNotice != null) {
                                channel.close()
                                Thread.sleep(200)
                                sendSignal(socket, endNotice)
                            }
                            if (denyResume || (resumeSharing && endNotice == null)) socket.close()
                            if (windowAfterRemoval != null) {
                                sendSignal(socket, SignalMessage.TargetUnavailable)
                                assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                                sendSignal(socket, SignalMessage.MediaStopped)
                            }
                        }
                        if (windowAfterRemoval != null) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, listOf(windowAfterRemoval)))
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                            assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatchStopped)
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, listOf(windowAfterRemoval)))
                            assertEquals(SignalMessage.StartWindowControl(windowAfterRemoval.id), receiveSignal(socket))
                            streamTestVideo(socket, codec = "VP8") { assertEquals(-1, socket.inputStream.read()) }
                        }
                    }
                    if (denyResume) server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeDenied)
                    }
                    if (resumeSharing) server.acceptAuthenticated(device).use { socket ->
                        if (endNotice == null) {
                            assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.ResumeAllowed)
                        }
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                            sendSignal(socket, SignalMessage.SessionEnded(HostSessionEndReason.HOST_STOPPED))
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(30_000) {
                        if (task.isDone) task.get()
                        compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty()
                    }
                    test(scenario, disconnect)
                }
                disconnect.countDown()
                task.get(15, TimeUnit.SECONDS)
            } finally {
                disconnect.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun testFrame(width: Int, height: Int): JavaI420Buffer {
        val frame = JavaI420Buffer.allocate(width, height)
        val planes = listOf(frame.dataY to 92, frame.dataU to 90, frame.dataV to 230)
        for ((plane, value) in planes) {
            for (index in 0 until plane.capacity()) plane.put(index, value.toByte())
        }
        return frame
    }

    private fun displaysTestFrame(): Boolean {
        val center = video.fetchSemanticsNode().boundsInWindow.center
        val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: return false
        return try {
            val x = center.x.toInt()
            val y = center.y.toInt()
            if (x !in 0 until screenshot.width || y !in 0 until screenshot.height) return false
            val pixel = screenshot.getPixel(x, y)
            Color.red(pixel) > 200 && Color.green(pixel) < 80 && Color.blue(pixel) < 80
        } finally { screenshot.recycle() }
    }

    private fun textNode(id: Int) = compose.onNodeWithText(context.getString(id))

    private fun keepsScreenOn(scenario: ActivityScenario<VideoActivity>): Boolean {
        var keepsScreenOn = false
        scenario.onActivity { keepsScreenOn = it.window.decorView.allViews.any { view -> view.keepScreenOn } }
        return keepsScreenOn
    }

    private fun systemBarsMatch(scenario: ActivityScenario<VideoActivity>, visible: Boolean): Boolean {
        var matches = false
        scenario.onActivity { activity ->
            matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                insets != null && insets.isVisible(WindowInsetsCompat.Type.statusBars()) == visible &&
                    insets.isVisible(WindowInsetsCompat.Type.navigationBars()) == visible
            } else {
                // エッジツーエッジではAPI 29以前の表示判定が非表示でもtrueを返すため、要求したフラグで判定する。
                @Suppress("DEPRECATION")
                val hidden = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                @Suppress("DEPRECATION")
                (activity.window.decorView.systemUiVisibility and hidden == 0) == visible
            }
        }
        return matches
    }

    private fun enterFullscreen() {
        textNode(R.string.more).performClick()
        val fullscreen = hasText(context.getString(R.string.fullscreen))
        compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(fullscreen)
        compose.onNode(fullscreen).performClick()
        compose.waitForIdle()
    }
}
