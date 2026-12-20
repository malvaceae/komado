package me.mallows.komado

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.TestHost
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.KeyboardText
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.ClipboardOperation
import me.mallows.komado.protocol.ClipboardRequest
import me.mallows.komado.protocol.ClipboardResponse
import me.mallows.komado.protocol.ClipboardResult
import me.mallows.komado.protocol.DisplayInfo
import me.mallows.komado.protocol.HostPermission
import me.mallows.komado.protocol.HostSessionEndReason
import me.mallows.komado.protocol.KeyboardTextResult
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import javax.net.ssl.SSLSocket

class TargetSelectionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val display = DisplayInfo(9, 1920, 1080, "Studio Display")
    private val app = ApplicationInfo(42, "Editor")

    private enum class Removal { BEFORE_LIST, BEFORE_OFFER, AFTER_ANSWER }
    private enum class PickerEntry { APPLICATIONS, TOOLBAR_BACK, SYSTEM_BACK, CAPTURE_TIMEOUT }
    private enum class UnavailableWindow { OFFSCREEN, OFFSCREEN_AFTER_RELOAD, VIEW_ONLY, VIEW_ONLY_BEFORE_BACKGROUND, MOVED_OFFSCREEN, CLOSED, VISIBLE_AGAIN }
    private enum class WindowListStart { AFTER_SHARING, BEFORE_FIRST_RESPONSE, AFTER_FIRST_RESPONSE, BEFORE_FIRST_OFFER }

    @Test fun cancelKeepsSharingAndRemovedDisplayReturnsToPicker() = selectAndReconnect(displayTarget = true)
    @Test fun displayDisappearingAfterListingReturnsToPicker() = selectAndReconnect(displayTarget = true, removal = Removal.BEFORE_OFFER)
    @Test fun displayDisappearingAfterAnswerReturnsToPicker() = selectAndReconnect(displayTarget = true, removal = Removal.AFTER_ANSWER)
    @Test fun terminatedApplicationReturnsToPicker() = selectAndReconnect(displayTarget = false)

    @Test fun backingOutRestoresTheViewAndReopeningLoadsANewApplicationList() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val secondListRequested = CountDownLatch(1)
        val releaseSecondList = CountDownLatch(1)
        val newListRequested = CountDownLatch(1)
        val releaseNewList = CountDownLatch(1)
        val stale = ApplicationInfo(132, "Previous application")
        val fresh = ApplicationInfo(133, "Current application")
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            fun receiveTap() {
                                val point = TestHost.read<PointerClick>(channel.nextMessage().get(30, TimeUnit.SECONDS))
                                assertTrue("Expected the zoomed position, got $point", point.x in 645_000..665_000)
                            }
                            receiveTap()
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            val firstPage = listOf(app) + (100L..130L).map { ApplicationInfo(it, "Application $it") }
                            sendSignal(socket, SignalMessage.Applications(32, firstPage))
                            assertEquals(SignalMessage.ListApplications(32), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(131, "Last application"))))
                            receiveTap()
                            assertEquals(SignalMessage.ListApplications(0), receiveWithoutApplicationIcons(socket))
                            secondListRequested.countDown()
                            assertTrue(releaseSecondList.await(15, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.Applications(0, listOf(stale)))
                            assertEquals(SignalMessage.ListApplications(0), receiveWithoutApplicationIcons(socket))
                            newListRequested.countDown()
                            assertTrue(releaseNewList.await(15, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.Applications(0, listOf(fresh)))
                            receiveTap()
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    fun waitFor(matcher: SemanticsMatcher) {
                        compose.waitUntil(30_000) { task.isDone || compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
                        if (task.isDone) task.get()
                    }
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    val video = compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                    fun tapVideo() = video.performTouchInput {
                        val fit = minOf(width / 320f, height / 240f)
                        click(center + Offset(80f * fit, 0f))
                    }
                    waitFor(keyboard)
                    video.performTouchInput {
                        down(0, center + Offset(-80f, 0f))
                        down(1, center + Offset(80f, 0f))
                        updatePointerBy(0, Offset(-50f, 0f))
                        updatePointerBy(1, Offset(50f, 0f))
                        move()
                        up(1)
                        up(0)
                    }
                    tapVideo()
                    openApplicationList()
                    waitFor(hasText(app.name))
                    compose.onNode(hasContentDescription(context.getString(R.string.back))).performClick()
                    waitFor(keyboard)
                    tapVideo()
                    openApplicationList()
                    compose.waitUntil(15_000) { task.isDone || secondListRequested.count == 0L }
                    if (task.isDone) task.get()
                    scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                    waitFor(keyboard)
                    openApplicationList()
                    releaseSecondList.countDown()
                    val staleEntry = compose.onNodeWithText(stale.name)
                    compose.waitUntil(15_000) {
                        task.isDone || newListRequested.count == 0L ||
                            compose.onAllNodes(hasText(stale.name)).fetchSemanticsNodes().isNotEmpty()
                    }
                    staleEntry.assertDoesNotExist()
                    assertEquals(0L, newListRequested.count)
                    releaseNewList.countDown()
                    waitFor(hasText(fresh.name))
                    compose.onNode(hasContentDescription(context.getString(R.string.back))).performClick()
                    waitFor(keyboard)
                    tapVideo()
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                releaseSecondList.countDown()
                releaseNewList.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun reconnectRestoresTheStreamingApplicationListAndSearch() = reconnectStreamingApplicationList()

    @Test fun backFromApplicationPickerDuringResumeCheckRestoresSharing() =
        reconnectStreamingApplicationList(cancelAt = ApplicationPickerCancelPoint.RESUME_CHECK)

    @Test fun backFromApplicationPickerDuringReloadRestoresSharing() =
        reconnectStreamingApplicationList(cancelAt = ApplicationPickerCancelPoint.LIST_REQUEST)

    private enum class ApplicationPickerCancelPoint { RESUME_CHECK, LIST_REQUEST }

    private fun reconnectStreamingApplicationList(cancelAt: ApplicationPickerCancelPoint? = null) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val replacement = ApplicationInfo(43, "Editor Second")
        val other = ApplicationInfo(44, "Terminal")
        val waitingForBack = CountDownLatch(1)
        val backSent = CountDownLatch(1)
        fun pauseAt(point: ApplicationPickerCancelPoint) {
            if (cancelAt != point) return
            waitingForBack.countDown()
            assertTrue(backSent.await(15, TimeUnit.SECONDS))
        }
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, listOf(app, other)))
                            assertEquals(SignalMessage.ListApplications(0), receiveWithoutApplicationIcons(socket))
                            socket.close()
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        pauseAt(ApplicationPickerCancelPoint.RESUME_CHECK)
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        if (cancelAt != ApplicationPickerCancelPoint.RESUME_CHECK) {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            pauseAt(ApplicationPickerCancelPoint.LIST_REQUEST)
                            sendSignal(socket, SignalMessage.Applications(0, listOf(replacement, other)))
                        }
                        val start = if (cancelAt == null) SignalMessage.StartApplicationControl(replacement.id)
                            else SignalMessage.StartControl
                        assertEquals(start, receiveWithoutApplicationIcons(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    fun click(label: Int) = compose.onNodeWithText(context.getString(label)).performClick()
                    fun waitFor(text: String) {
                        compose.waitUntil(20_000) {
                            task.isDone || compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
                        }
                        if (task.isDone) task.get()
                    }
                    waitForControls()
                    click(R.string.more)
                    click(R.string.change_target)
                    click(R.string.select_whole_application)
                    waitFor(app.name)
                    val search = compose.onNode(hasSetTextAction())
                    search.performTextReplacement("Edit")
                    compose.onNode(hasContentDescription(context.getString(R.string.connection_menu))).performClick()
                    click(R.string.refresh)
                    if (cancelAt == null) {
                        waitFor(replacement.name)
                        search.assertTextContains("Edit")
                        compose.onNodeWithText(app.name).assertDoesNotExist()
                        compose.onNodeWithText(other.name).assertDoesNotExist()
                        compose.onNodeWithText(replacement.name).performClick()
                    } else {
                        assertTrue(waitingForBack.await(15, TimeUnit.SECONDS))
                        compose.onNode(hasContentDescription(context.getString(R.string.back))).performClick()
                        backSent.countDown()
                    }
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                backSent.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun applicationListFailureCanBeRetriedWithoutChangingListOrConnection() {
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
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        val other = ApplicationInfo(43, "Terminal")
                        fun respondAfterRetry() {
                            sendSignal(socket, SignalMessage.CatalogUnavailable)
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, listOf(app, other)))
                        }
                        streamTestVideo(socket, codec = "VP8") {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            respondAfterRetry()
                            assertEquals(SignalMessage.ListApplications(0), receiveWithoutApplicationIcons(socket))
                            respondAfterRetry()
                            assertEquals(SignalMessage.StopMedia, receiveWithoutApplicationIcons(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Applications(0, listOf(app, other)))
                        assertEquals(SignalMessage.StartApplicationControl(app.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    fun click(label: Int) = compose.onNodeWithText(context.getString(label)).performClick()
                    fun waitFor(text: String) {
                        compose.waitUntil(15_000) {
                            task.isDone || compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
                        }
                        if (task.isDone) task.get()
                    }
                    val unavailable = context.getString(R.string.capture_catalog_unavailable)
                    waitForControls()
                    click(R.string.more)
                    click(R.string.change_target)
                    click(R.string.select_whole_application)
                    waitFor(unavailable)
                    click(R.string.retry_capture_catalog)
                    waitFor(app.name)
                    val search = compose.onNode(hasSetTextAction())
                    search.performTextReplacement("Edit")
                    compose.onNode(hasContentDescription(context.getString(R.string.connection_menu))).performClick()
                    click(R.string.refresh)
                    waitFor(unavailable)
                    search.assertTextContains("Edit")
                    click(R.string.retry_capture_catalog)
                    waitFor(app.name)
                    search.assertTextContains("Edit")
                    compose.onNodeWithText("Terminal").assertDoesNotExist()
                    compose.onNodeWithText(app.name).performClick()
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun reopenedDisplayListCanBeRetriedWithoutStoppingSharing() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val firstListRequested = CountDownLatch(1)
        val releaseFirstList = CountDownLatch(1)
        val newListRequested = CountDownLatch(1)
        val releaseNewList = CountDownLatch(1)
        val stale = display.copy(name = "Previous Display")
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            firstListRequested.countDown()
                            assertTrue(releaseFirstList.await(15, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.Displays(listOf(stale)))
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            newListRequested.countDown()
                            assertTrue(releaseNewList.await(15, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.CatalogUnavailable)
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(display)))
                            val input = TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                            assertEquals(1L, input.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    waitForControls()
                    fun clickLabel(id: Int) = compose.onNodeWithText(context.getString(id)).performClick()
                    fun openDisplays() {
                        clickLabel(R.string.more)
                        clickLabel(R.string.change_target)
                        clickLabel(R.string.select_screen)
                    }
                    openDisplays()
                    assertTrue(firstListRequested.await(10, TimeUnit.SECONDS))
                    clickLabel(R.string.cancel)
                    waitForControls()
                    openDisplays()
                    releaseFirstList.countDown()
                    val oldName = context.getString(R.string.screen_option, 1, stale.name, stale.width, stale.height)
                    compose.waitUntil(10_000) {
                        newListRequested.count == 0L || compose.onAllNodes(hasText(oldName)).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNodeWithText(oldName).assertDoesNotExist()
                    assertEquals(0L, newListRequested.count)
                    releaseNewList.countDown()
                    val unavailable = hasText(context.getString(R.string.screen_list_unavailable))
                    compose.waitUntil(10_000) { compose.onAllNodes(unavailable).fetchSemanticsNodes().isNotEmpty() }
                    clickLabel(R.string.retry_capture_catalog)
                    val name = context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
                    compose.waitUntil(10_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty() }
                    clickLabel(R.string.cancel)
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(12, TimeUnit.SECONDS)
                }
            } finally {
                releaseFirstList.countDown()
                releaseNewList.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun reconnectReloadsAnOpenDisplayList() = restoreDisplayListAfterReconnect(cancel = false)

    @Test fun cancellingAnOpenDisplayListDuringReconnectKeepsSharing() = restoreDisplayListAfterReconnect(cancel = true)

    private fun restoreDisplayListAfterReconnect(cancel: Boolean) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        val resuming = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        val oldDisplay = display.copy(name = "Previous display")
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(oldDisplay)))
                            assertTrue(disconnect.await(15, TimeUnit.SECONDS))
                            socket.close()
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        resuming.countDown()
                        assertTrue(allowResume.await(15, TimeUnit.SECONDS))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            if (!cancel) {
                                assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                                sendSignal(socket, SignalMessage.Displays(listOf(display)))
                            }
                            assertEquals(1L, TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS)).captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    fun click(id: Int) = compose.onNodeWithText(context.getString(id)).performClick()
                    fun label(item: DisplayInfo) = context.getString(R.string.screen_option, 1, item.name, item.width, item.height)
                    fun waitFor(text: String) {
                        compose.waitUntil(15_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
                    }
                    waitForControls()
                    click(R.string.more)
                    click(R.string.change_target)
                    click(R.string.select_screen)
                    waitFor(label(oldDisplay))
                    disconnect.countDown()
                    assertTrue(resuming.await(15, TimeUnit.SECONDS))
                    compose.onNodeWithText(label(oldDisplay)).assertDoesNotExist()
                    compose.onNodeWithText(context.getString(R.string.screen_list_waiting)).assertIsDisplayed()
                    if (cancel) click(R.string.cancel)
                    allowResume.countDown()
                    if (!cancel) {
                        waitFor(label(display))
                        click(R.string.cancel)
                    }
                    waitForControls()
                    compose.onNodeWithText(context.getString(R.string.select_screen)).assertDoesNotExist()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                disconnect.countDown()
                allowResume.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun reconnectOpensSelectedDisplayWhenOldSharingStops() = reconnectDuringDisplaySwitch(afterStop = false)
    @Test fun reconnectOpensSelectedDisplayWhenNewSharingStarts() = reconnectDuringDisplaySwitch(afterStop = true)
    @Test fun firstWindowReopensAfterDisconnectBeforeOffer() = reconnectDuringFirstWindow(afterAnswer = false)
    @Test fun firstWindowReopensAfterDisconnectBeforeFirstFrame() = reconnectDuringFirstWindow(afterAnswer = true)
    @Test fun firstWindowCanResumeAfterLeavingDuringReconnect() =
        reconnectDuringFirstWindow(afterAnswer = false, leaveWhileReconnecting = true)
    @Test fun reconnectWhileChoosingAWindowReloadsTheList() = reconnectWhileChoosingAWindow(allowed = true)
    @Test fun reconnectWhileChoosingAWindowStopsWhenTheHostDeclines() = reconnectWhileChoosingAWindow(allowed = false)
    @Test fun reconnectBeforeTheFirstWindowListResponse() =
        reconnectWhileChoosingAWindow(allowed = true, start = WindowListStart.BEFORE_FIRST_RESPONSE)
    @Test fun reconnectAfterTheFirstWindowDisappearsBeforeTheOffer() =
        reconnectWhileChoosingAWindow(allowed = true, start = WindowListStart.BEFORE_FIRST_OFFER)
    @Test fun reconnectAfterTheFirstWindowListResponse() =
        reconnectWhileChoosingAWindow(allowed = true, start = WindowListStart.AFTER_FIRST_RESPONSE)

    @Test fun reconnectKeepsTrackpadModeAndCursorPosition() = trackpadAfterSwitch(reconnect = true)

    @Test fun selectingAnotherAppKeepsTrackpadModeAndCentersCursor() = trackpadAfterSwitch(reconnect = false)

    private fun trackpadAfterSwitch(reconnect: Boolean) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val switchTarget = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        val window = WindowInfo(7, 320, 240, app.name, "Document", true, app.id)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    fun expectClick(socket: SSLSocket) {
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(25, TimeUnit.SECONDS))
                            if (reconnect) assertTrue(click.x > 600_000)
                            else assertTrue(click.x in 495_000..505_000)
                            assertTrue(click.y in 495_000..505_000)
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertTrue(switchTarget.await(25, TimeUnit.SECONDS))
                            if (reconnect) socket.close() else {
                                assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                                sendSignal(socket, SignalMessage.MediaStopped)
                            }
                        }
                        if (!reconnect) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                            assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatchStopped)
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                            assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                            expectClick(socket)
                        }
                    }
                    if (reconnect) server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        assertTrue(allowResume.await(15, TimeUnit.SECONDS))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        expectClick(socket)
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    val trackpad = hasText(context.getString(R.string.trackpad)) and isEnabled()
                    compose.waitUntil(30_000) { compose.onAllNodes(trackpad).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(trackpad).performClick()
                    val description = hasContentDescription(context.getString(R.string.control_trackpad), substring = true)
                    compose.waitUntil(5_000) { compose.onAllNodes(description).fetchSemanticsNodes().isNotEmpty() }
                    val video = compose.onNode(description)
                    video.performTouchInput {
                        down(center)
                        moveTo(center + Offset(center.x / 2f, 0f))
                        up()
                    }
                    switchTarget.countDown()
                    if (reconnect) {
                        val reconnecting = hasText(context.getString(R.string.screen_reconnecting))
                        compose.waitUntil(10_000) { compose.onAllNodes(reconnecting).fetchSemanticsNodes().isNotEmpty() }
                        allowResume.countDown()
                    } else {
                        compose.onNodeWithText(context.getString(R.string.applications)).performClick()
                        compose.waitUntil(10_000) { compose.onAllNodes(hasText(window.title)).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithText(window.title).performClick()
                    }
                    waitForControls()
                    video.performTouchInput { click(center - Offset(center.x / 2f, 0f)) }
                    task.get(20, TimeUnit.SECONDS)
                }
            } finally {
                switchTarget.countDown()
                allowResume.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun appsCanBeChosenBeforeInputIsReady() = returnToAppsBeforeCaptureIsReady(PickerEntry.APPLICATIONS)
    @Test fun toolbarBackReturnsToAppsBeforeInputIsReady() = returnToAppsBeforeCaptureIsReady(PickerEntry.TOOLBAR_BACK)
    @Test fun systemBackReturnsToAppsBeforeInputIsReady() = returnToAppsBeforeCaptureIsReady(PickerEntry.SYSTEM_BACK)
    @Test fun captureTimeoutReturnsToAppsOnTheSameConnection() = returnToAppsBeforeCaptureIsReady(PickerEntry.CAPTURE_TIMEOUT)

    @Test fun systemBackWhileWaitingForAnOfferReturnsToApps() = cancelWhileOpening(beforeOffer = true)
    @Test fun toolbarBackBeforeTheFirstFrameReturnsToApps() = cancelWhileOpening(beforeOffer = false)
    @Test fun secondBackClosesTheConnectionBeforeTheOffer() = cancelWhileOpening(beforeOffer = true, leaveAfterBack = true)
    @Test fun secondBackClosesTheConnectionBeforeTheStopResponse() = cancelWhileOpening(beforeOffer = false, leaveAfterBack = true)

    @Test fun backWhileStoppingThePreviousShareReturnsToApps() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val stopRequested = CountDownLatch(1)
        val acknowledgeStop = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(display)))
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            stopRequested.countDown()
                            assertTrue(acknowledgeStop.await(12, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    waitForControls()
                    compose.onNodeWithText(context.getString(R.string.more)).performClick()
                    compose.onNodeWithText(context.getString(R.string.change_target)).performClick()
                    compose.onNodeWithText(context.getString(R.string.select_screen)).performClick()
                    val name = context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
                    compose.waitUntil(10_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(name).performClick()
                    assertTrue(stopRequested.await(10, TimeUnit.SECONDS))
                    var focused = false
                    compose.waitUntil(4_000) {
                        scenario.onActivity { focused = it.hasWindowFocus() }
                        focused && compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
                    }
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    val returning = hasText(context.getString(R.string.returning_to_apps))
                    compose.waitUntil(4_000) { compose.onAllNodes(returning).fetchSemanticsNodes().isNotEmpty() }
                    acknowledgeStop.countDown()
                    val search = hasText(context.getString(R.string.application_search))
                    compose.waitUntil(15_000) { compose.onAllNodes(search).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(context.getString(R.string.open_desktop)).performClick()
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                acknowledgeStop.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun cancelWhileOpening(beforeOffer: Boolean, leaveAfterBack: Boolean = false) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val requested = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val answered = CountDownLatch(1)
        val stopping = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use connection@{ socket ->
                        fun servePickerUntilSelected() {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                            assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        }
                        servePickerUntilSelected()
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        requested.countDown()
                        if (beforeOffer) {
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            stopping.countDown()
                            if (leaveAfterBack) assertEquals(-1, socket.inputStream.read())
                            else {
                                assertTrue(releaseStop.await(10, TimeUnit.SECONDS))
                                sendSignal(socket, SignalMessage.Offer("v=0\r\ns=late offer\r\n"))
                                sendSignal(socket, SignalMessage.MediaStopped)
                            }
                        } else {
                            streamTestVideo(socket, codec = "VP8", sendFrames = { false }) {
                                answered.countDown()
                                assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                                stopping.countDown()
                                if (leaveAfterBack) assertEquals(-1, socket.inputStream.read())
                                else sendSignal(socket, SignalMessage.MediaStopped)
                            }
                        }
                        if (leaveAfterBack) return@connection
                        servePickerUntilSelected()
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use screen@{ scenario ->
                    val search = hasText(context.getString(R.string.application_search))
                    compose.waitUntil(15_000) { compose.onAllNodes(search).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(context.getString(R.string.open_desktop)).performClick()
                    assertTrue(requested.await(10, TimeUnit.SECONDS))
                    if (beforeOffer) {
                        compose.onNode(hasText(context.getString(R.string.screen_waiting))).assertIsDisplayed()
                        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                        assertTrue(stopping.await(10, TimeUnit.SECONDS))
                        compose.onNode(hasText(context.getString(R.string.returning_to_apps))).assertIsDisplayed()
                        if (!leaveAfterBack) releaseStop.countDown()
                    } else {
                        assertTrue(answered.await(18, TimeUnit.SECONDS))
                        compose.onNode(hasContentDescription(context.getString(R.string.back))).performClick()
                        assertTrue(stopping.await(10, TimeUnit.SECONDS))
                    }
                    if (leaveAfterBack) {
                        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                        task.get(5, TimeUnit.SECONDS)
                        compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
                        return@screen
                    }
                    compose.waitUntil(15_000) {
                        runCatching { compose.onAllNodes(search).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
                    }
                    compose.onNodeWithText(context.getString(R.string.open_desktop)).performClick()
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                releaseStop.countDown()
                executor.shutdownNow()
                store.snapshot().hosts.firstOrNull { it.id == host.id }?.let(store::remove)
                key.delete()
            }
        }
    }

    private fun returnToAppsBeforeCaptureIsReady(entry: PickerEntry) {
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
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8", startCapture = entry != PickerEntry.CAPTURE_TIMEOUT, announceCapture = false) {
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    if (entry != PickerEntry.CAPTURE_TIMEOUT) chooseAppsBeforeInput(entry)
                    val search = hasText(context.getString(R.string.application_search))
                    compose.waitUntil(32_000) { compose.onAllNodes(search).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(context.getString(R.string.open_desktop)).performClick()
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    request.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun chooseAppsBeforeInput(entry: PickerEntry) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val more = hasText(context.getString(R.string.more)) and isEnabled()
        compose.waitUntil(15_000) { compose.onAllNodes(more).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(more).performClick()
        val menu = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        val fullscreen = hasText(context.getString(R.string.fullscreen)) and hasAnyAncestor(isDialog())
        menu.performScrollToNode(fullscreen)
        compose.waitUntil(15_000) { compose.onAllNodes(fullscreen and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        if (entry == PickerEntry.APPLICATIONS) {
            val changeTarget = hasText(context.getString(R.string.change_target)) and hasAnyAncestor(isDialog())
            menu.performScrollToNode(changeTarget)
            compose.onNode(changeTarget and isEnabled()).performClick()
            compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        } else {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        }
        compose.onNodeWithText(context.getString(R.string.keyboard)).assertIsNotEnabled()
        when (entry) {
            PickerEntry.APPLICATIONS -> compose.onNode(hasText(context.getString(R.string.applications)) and isEnabled()).performClick()
            PickerEntry.TOOLBAR_BACK -> compose.onNode(hasContentDescription(context.getString(R.string.back))).performClick()
            PickerEntry.SYSTEM_BACK -> instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            PickerEntry.CAPTURE_TIMEOUT -> Unit
        }
    }

    @Test fun openConnectionInformationUpdatesAfterReconnect() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        val resume = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartMedia, receiveSignal(socket))
                        streamTestVideo(socket, width = 320, height = 240, codec = "VP8") {
                            assertTrue(disconnect.await(35, TimeUnit.SECONDS))
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        assertTrue(resume.await(10, TimeUnit.SECONDS))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        assertEquals(SignalMessage.StartMedia, receiveSignal(socket))
                        streamTestVideo(socket, width = 240, height = 320, codec = "VP8") {
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    val applications = hasText(context.getString(R.string.applications)) and isEnabled()
                    compose.waitUntil(20_000) { compose.onAllNodes(applications).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(context.getString(R.string.more)).performClick()
                    val statistics = hasText(context.getString(R.string.statistics_title))
                    compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(statistics)
                    compose.onNode(statistics).performClick()

                    fun waitForDialogText(value: String) {
                        val text = hasText(value, substring = true) and hasAnyAncestor(isDialog())
                        compose.waitUntil(12_000) { compose.onAllNodes(text).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNode(text).assertIsDisplayed()
                    }
                    waitForDialogText(context.getString(R.string.statistics_size_value, 320, 240))
                    disconnect.countDown()
                    waitForDialogText(context.getString(R.string.statistics_loading))
                    resume.countDown()
                    waitForDialogText(context.getString(R.string.statistics_size_value, 240, 320))
                }
                task.get(15, TimeUnit.SECONDS)
            } finally {
                disconnect.countDown()
                resume.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun reconnectWhileChoosingAWindow(allowed: Boolean, start: WindowListStart = WindowListStart.AFTER_SHARING) {
        val afterSharing = start == WindowListStart.AFTER_SHARING
        val beforeResponse = start == WindowListStart.BEFORE_FIRST_RESPONSE
        val beforeOffer = start == WindowListStart.BEFORE_FIRST_OFFER
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val disconnect = CountDownLatch(1)
        val watchingAgain = CountDownLatch(1)
        val original = WindowInfo(7, 320, 240, app.name, "Original document", true, app.id)
        val replacement = original.copy(id = 8, title = "Replacement document")
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    fun sendWindow(socket: SSLSocket, window: WindowInfo) {
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                    }
                    fun startWatching(socket: SSLSocket, window: WindowInfo) {
                        sendWindow(socket, window)
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        if (afterSharing) {
                            assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                            streamTestVideo(socket, codec = "VP8") {
                                assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                                sendSignal(socket, SignalMessage.MediaStopped)
                            }
                        }
                        if (beforeResponse) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        } else {
                            startWatching(socket, original)
                            if (beforeOffer) {
                                assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                                sendSignal(socket, SignalMessage.WindowsWatchStopped)
                                sendWindow(socket, original)
                                assertEquals(SignalMessage.StartWindowControl(original.id), receiveSignal(socket))
                                sendSignal(socket, SignalMessage.TargetUnavailable)
                                assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            } else assertTrue(disconnect.await(15, TimeUnit.SECONDS))
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        if (afterSharing) {
                            assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                            if (!allowed) {
                                sendSignal(socket, SignalMessage.ResumeDenied)
                                assertEquals(-1, socket.inputStream.read())
                                return@use
                            }
                            sendSignal(socket, SignalMessage.ResumeAllowed)
                        }
                        startWatching(socket, replacement)
                        watchingAgain.countDown()
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        sendWindow(socket, replacement)
                        assertEquals(SignalMessage.StartWindowControl(replacement.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, !afterSharing)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    if (afterSharing) {
                        waitForControls()
                        compose.onNodeWithText(context.getString(R.string.applications)).performClick()
                    }
                    val before = hasText(original.title)
                    if (!beforeResponse) {
                        compose.waitUntil(15_000) { compose.onAllNodes(before).fetchSemanticsNodes().isNotEmpty() }
                        if (beforeOffer) compose.onNode(before).performClick() else disconnect.countDown()
                    }
                    if (allowed) {
                        assertTrue("The window list was not fetched after reconnecting", watchingAgain.await(15, TimeUnit.SECONDS))
                        val after = hasText(replacement.title)
                        compose.waitUntil(15_000) { compose.onAllNodes(after).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNode(before).assertDoesNotExist()
                        compose.onNode(after).performClick()
                        waitForControls()
                        compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                            .performTouchInput { click(center) }
                    } else {
                        val stopped = hasText(context.getString(R.string.reconnect_stopped))
                        compose.waitUntil(15_000) { compose.onAllNodes(stopped).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNode(before).assertDoesNotExist()
                    }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                disconnect.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun reconnectReloadsLaunchableAppsWithoutRepeatingLaunch() = reconnectLaunchableApps()

    @Test fun backFromLaunchableAppsDuringResumeCheckRestoresPreviousPicker() =
        reconnectLaunchableApps(cancelAt = ApplicationPickerCancelPoint.RESUME_CHECK)

    @Test fun backFromLaunchableAppsDuringReloadRestoresPreviousPicker() =
        reconnectLaunchableApps(cancelAt = ApplicationPickerCancelPoint.LIST_REQUEST)

    private fun reconnectLaunchableApps(cancelAt: ApplicationPickerCancelPoint? = null) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val launchable = ApplicationInfo(70, "Test Launchable App")
        val replacement = ApplicationInfo(71, "New Launchable App")
        val waitingForBack = CountDownLatch(1)
        val backSent = CountDownLatch(1)
        fun pauseAt(point: ApplicationPickerCancelPoint) {
            if (cancelAt != point) return
            waitingForBack.countDown()
            assertTrue(backSent.await(15, TimeUnit.SECONDS))
        }
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    fun launchableList(socket: SSLSocket, choice: ApplicationInfo): SignalMessage {
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        assertEquals(SignalMessage.ListLaunchableApplications(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.LaunchableApplications(0, listOf(choice)))
                        val request = receiveSignal(socket)
                        if (request != SignalMessage.LaunchableApplicationIcon(choice.id)) return request
                        sendSignal(socket, SignalMessage.LaunchableApplicationIconResult(choice.id, ByteArray(0)))
                        return receiveSignal(socket)
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, emptyList()))
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListLaunchableApplications(0), receiveSignal(socket))
                    }
                    if (cancelAt == null) {
                        server.acceptAuthenticated(device).use { socket ->
                            assertEquals(SignalMessage.LaunchApplication(launchable.id), launchableList(socket, launchable))
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        if (cancelAt == null) {
                            assertEquals(SignalMessage.ListApplications(0), launchableList(socket, replacement))
                        } else {
                            assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                            pauseAt(ApplicationPickerCancelPoint.RESUME_CHECK)
                            sendSignal(socket, SignalMessage.ResumeAllowed)
                            if (cancelAt == ApplicationPickerCancelPoint.LIST_REQUEST) {
                                assertEquals(SignalMessage.ListLaunchableApplications(0), receiveSignal(socket))
                                pauseAt(ApplicationPickerCancelPoint.LIST_REQUEST)
                                sendSignal(socket, SignalMessage.LaunchableApplications(0, listOf(launchable)))
                            }
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                        }
                        sendSignal(socket, SignalMessage.Applications(0, listOf(app)))
                        var request = receiveSignal(socket)
                        if (request == SignalMessage.ApplicationIcon(app.id)) {
                            sendSignal(socket, SignalMessage.ApplicationIconResult(app.id, ByteArray(0)))
                            request = receiveSignal(socket)
                        }
                        assertEquals(SignalMessage.StartApplicationControl(app.id), request)
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    fun click(id: Int) = compose.onNodeWithText(context.getString(id)).performClick()
                    fun waitForText(text: String) = compose.waitUntil(15_000) {
                        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
                    }
                    waitForControls()
                    click(R.string.more)
                    click(R.string.change_target)
                    click(R.string.select_whole_application)
                    waitForText(context.getString(R.string.application_search))
                    val search = compose.onNode(hasSetTextAction())
                    search.performTextReplacement("Edit")
                    compose.onNode(hasContentDescription(context.getString(R.string.connection_menu))).performClick()
                    click(R.string.launch_application)
                    if (cancelAt == null) {
                        waitForText(launchable.name)
                        search.performTextReplacement("Launchable")
                        compose.onNodeWithText(launchable.name).performClick()
                        waitForText(replacement.name)
                        search.assertTextContains("Launchable")
                    } else assertTrue(waitingForBack.await(15, TimeUnit.SECONDS))
                    compose.onNode(hasContentDescription(context.getString(R.string.back))).performClick()
                    backSent.countDown()
                    waitForText(app.name)
                    search.assertTextContains("Edit")
                    compose.onNodeWithText(app.name).performClick()
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                backSent.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun unavailableOffscreenWindowShowsDesktopFallbackOnSameConnection() =
        recoverUnavailableWindow(UnavailableWindow.OFFSCREEN)

    @Test fun reloadingTheWindowListRestoresTheOffscreenWindowFallback() =
        recoverUnavailableWindow(UnavailableWindow.OFFSCREEN_AFTER_RELOAD)

    @Test fun unavailableOffscreenWindowCanBeViewedOnSameConnection() =
        recoverUnavailableWindow(UnavailableWindow.VIEW_ONLY)

    @Test fun viewOnlyWindowStaysViewOnlyWhenResumed() =
        recoverUnavailableWindow(UnavailableWindow.VIEW_ONLY_BEFORE_BACKGROUND)

    @Test fun sharedWindowMovedOffscreenCanBeViewedOnSameConnection() =
        recoverUnavailableWindow(UnavailableWindow.MOVED_OFFSCREEN)

    @Test fun closedOffscreenWindowDoesNotSuggestOpeningTheDesktop() =
        recoverUnavailableWindow(UnavailableWindow.CLOSED)

    @Test fun windowThatBecomesVisibleAgainCanBeSelectedOnTheSameConnection() =
        recoverUnavailableWindow(UnavailableWindow.VISIBLE_AGAIN)

    private fun recoverUnavailableWindow(afterFailure: UnavailableWindow) {
        val reloadCatalog = afterFailure == UnavailableWindow.OFFSCREEN_AFTER_RELOAD
        val retryAfterBackground = afterFailure == UnavailableWindow.VIEW_ONLY_BEFORE_BACKGROUND
        val movedOffscreen = afterFailure == UnavailableWindow.MOVED_OFFSCREEN
        val closed = afterFailure == UnavailableWindow.CLOSED
        val openViewOnly = afterFailure == UnavailableWindow.VIEW_ONLY || retryAfterBackground || movedOffscreen
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val store = HostStore(context)
        val window = WindowInfo(7, 320, 240, app.name, "Document", false, app.id)
        val visible = window.copy(title = "Updated Document", onScreen = true)
        val otherWindow = window.copy(id = 8, title = "Notes", onScreen = true)
        val changeVisibility = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    fun receiveClick(socket: SSLSocket) {
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                    server.acceptAuthenticated(device).use initial@{ socket ->
                        fun listWindow(windows: List<WindowInfo> = listOf(window)) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, windows))
                        }

                        fun watch() {
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                        }

                        fun stopWatching() {
                            assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        }

                        val initialWindows = listOf(window.copy(onScreen = movedOffscreen)) +
                            if (closed) listOf(otherWindow) else emptyList()
                        listWindow(initialWindows)
                        watch()
                        stopWatching()
                        listWindow(initialWindows)
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        if (movedOffscreen) {
                            streamTestVideo(socket, codec = "VP8") {
                                assertTrue(changeVisibility.await(18, TimeUnit.SECONDS))
                                sendSignal(socket, SignalMessage.TargetUnavailable)
                                assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                                sendSignal(socket, SignalMessage.MediaStopped)
                            }
                        } else sendSignal(socket, SignalMessage.TargetUnavailable)
                        if (reloadCatalog) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.CatalogUnavailable)
                        }
                        listWindow(if (closed) listOf(otherWindow) else listOf(window))
                        watch()
                        if (openViewOnly) {
                            stopWatching()
                            listWindow()
                            assertEquals(SignalMessage.StartWindow(window.id), receiveSignal(socket))
                            streamTestVideo(socket, codec = "VP8") { channel ->
                                val input = channel.nextMessage()
                                if (retryAfterBackground) {
                                    assertEquals(-1, socket.inputStream.read())
                                } else {
                                    assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                                    sendSignal(socket, SignalMessage.MediaStopped)
                                }
                                assertTrue(!input.isDone)
                            }
                            if (retryAfterBackground) return@initial
                            listWindow()
                            watch()
                        }
                        if (afterFailure == UnavailableWindow.VISIBLE_AGAIN) {
                            assertTrue(changeVisibility.await(18, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.WindowsChanged)
                            listWindow(listOf(visible))
                            stopWatching()
                            listWindow(listOf(visible))
                            assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        } else if (closed) {
                            stopWatching()
                            listWindow(listOf(otherWindow))
                            assertEquals(SignalMessage.StartWindowControl(otherWindow.id), receiveSignal(socket))
                        } else {
                            stopWatching()
                            assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        }
                        receiveClick(socket)
                    }
                    if (retryAfterBackground) server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(visible)))
                        assertEquals(SignalMessage.StartWindow(window.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val input = channel.nextMessage()
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                            assertTrue(!input.isDone)
                        }
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(visible)))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        receiveClick(socket)
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val title = hasText(window.title)
                    val notice = context.getString(R.string.offscreen_target_unavailable)
                    compose.waitUntil(15_000) { compose.onAllNodes(title).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText("画面に表示なし").assertDoesNotExist()
                    compose.onNodeWithText(notice).assertDoesNotExist()
                    if (closed) compose.onNode(hasSetTextAction()).performTextReplacement("Docu")
                    compose.onNode(title).performClick()
                    if (movedOffscreen) {
                        waitForControls()
                        changeVisibility.countDown()
                    }
                    if (reloadCatalog) {
                        val catalogError = hasText(context.getString(R.string.capture_catalog_unavailable))
                        compose.waitUntil(15_000) { compose.onAllNodes(catalogError).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithText(context.getString(R.string.retry_capture_catalog)).performClick()
                    }
                    val expected = if (closed) context.getString(R.string.target_unavailable) else notice
                    compose.waitUntil(15_000) {
                        compose.onAllNodes(hasText(expected)).fetchSemanticsNodes().isNotEmpty()
                    }
                    val viewWindow = compose.onNodeWithText(context.getString(R.string.view_window_only))
                    if (closed) {
                        viewWindow.assertDoesNotExist()
                        compose.onNodeWithText(otherWindow.title).assertDoesNotExist()
                        compose.onNode(hasContentDescription(context.getString(R.string.clear_application_search)))
                            .performTouchInput { click(center) }
                        compose.onNodeWithText(otherWindow.title).assertIsDisplayed().performClick()
                    } else if (afterFailure == UnavailableWindow.VISIBLE_AGAIN) {
                        changeVisibility.countDown()
                        compose.waitUntil(15_000) {
                            compose.onAllNodes(hasText(visible.title)).fetchSemanticsNodes().isNotEmpty()
                        }
                        compose.onNodeWithText(notice).assertDoesNotExist()
                        viewWindow.assertDoesNotExist()
                        compose.onNodeWithText(context.getString(R.string.retry_window_selection)).assertIsDisplayed()
                        compose.onNodeWithText(visible.title).performClick()
                    } else {
                        compose.onNodeWithText(expected).assertIsDisplayed()
                        if (openViewOnly) {
                            viewWindow.performClick()
                            val status = hasText(context.getString(R.string.view_only_status))
                            compose.waitUntil(20_000) { compose.onAllNodes(status).fetchSemanticsNodes().isNotEmpty() }
                            compose.onNodeWithText(context.getString(R.string.keyboard)).assertDoesNotExist()
                            compose.onNode(hasContentDescription(context.getString(R.string.video_description)))
                                .performTouchInput { click(center) }
                            if (retryAfterBackground) {
                                scenario.recreate()
                                compose.onNodeWithText(context.getString(R.string.resume_sharing)).performClick()
                                compose.waitUntil(20_000) {
                                    if (task.isDone) task.get()
                                    compose.onAllNodes(status).fetchSemanticsNodes().isNotEmpty()
                                }
                                compose.onNodeWithText(context.getString(R.string.keyboard)).assertDoesNotExist()
                                compose.onNodeWithText(context.getString(R.string.applications)).performClick()
                                compose.waitUntil(15_000) { compose.onAllNodes(hasText(visible.title)).fetchSemanticsNodes().isNotEmpty() }
                            } else {
                                compose.onNodeWithText(context.getString(R.string.applications)).performClick()
                                compose.waitUntil(15_000) { compose.onAllNodes(title).fetchSemanticsNodes().isNotEmpty() }
                            }
                        }
                        compose.onNodeWithText(context.getString(R.string.open_desktop)).performClick()
                    }
                    if (retryAfterBackground) {
                        val controls = hasText(context.getString(R.string.keyboard)) and isEnabled()
                        compose.waitUntil(20_000) {
                            if (task.isDone) task.get()
                            compose.onAllNodes(controls).fetchSemanticsNodes().isNotEmpty()
                        }
                    }
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                changeVisibility.countDown()
                executor.shutdownNow()
                store.snapshot().hosts.firstOrNull { it.id == host.id }?.let(store::remove)
                key.delete()
            }
        }
    }

    @Test fun missingFirstFrameReturnsToPickerOnSameConnection() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            val store = HostStore(context)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        socket.soTimeout = 40_000
                        streamTestVideo(socket, codec = "VP8", sendFrames = { false }) {
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    val search = hasText(context.getString(R.string.application_search))
                    compose.waitUntil(35_000) { compose.onAllNodes(search).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(context.getString(R.string.first_frame_unavailable)).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.open_desktop)).performClick()
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    request.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun returningToSharingResumesAutomatically() = resumeSharing(recreate = false)
    @Test fun returningFromHomeDoesNotReopenKeyboardWhenDismissingMenu() = resumeSharing(recreate = false, keyboardOpen = true)
    @Test fun returningDoesNotRestartSharingStoppedOnMac() = resumeSharing(recreate = false, denied = true)
    @Test fun canResumeAfterActivityRecreation() = resumeSharing(recreate = true)
    @Test fun canRetryAfterFailedResume() = resumeSharing(recreate = false, failFirstAttempt = true)
    @Test fun canResumeAfterLeavingWithDisplayPickerOpen() = resumeSharing(recreate = false, picker = TargetOption.DISPLAY)
    @Test fun canResumeAfterRecreationWithApplicationPickerOpen() = resumeSharing(recreate = true, picker = TargetOption.APPLICATIONS)

    @Test fun canResumeTheSelectedWindowBeforeTheFirstFrame() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val waitingForVideo = CountDownLatch(1)
        val window = WindowInfo(7, 320, 240, app.name, "Document", true, app.id)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    fun sendWindow(socket: SSLSocket) {
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        sendWindow(socket)
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        sendWindow(socket)
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        streamTestVideo(socket, startCapture = false, codec = "VP8") {
                            waitingForVideo.countDown()
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        sendWindow(socket)
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val title = hasText(window.title)
                    compose.waitUntil(15_000) { compose.onAllNodes(title).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(title).performClick()
                    assertTrue(waitingForVideo.await(15, TimeUnit.SECONDS))
                    scenario.moveToState(Lifecycle.State.CREATED)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    compose.onNodeWithText(context.getString(R.string.resume_sharing)).assertDoesNotExist()
                    waitForControls()
                    compose.onNode(title).assertIsDisplayed()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun resumeSharing(recreate: Boolean, failFirstAttempt: Boolean = false, picker: TargetOption? = null,
                              denied: Boolean = false, keyboardOpen: Boolean = false) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val disconnected = CountDownLatch(1)
        val resumeRequested = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            val store = HostStore(context)
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    lateinit var sharingID: UUID
                    server.acceptAuthenticated(device) { sharingID = it }.use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            when (picker) {
                                TargetOption.DISPLAY -> {
                                    assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                                    sendSignal(socket, SignalMessage.Displays(listOf(display)))
                                }
                                TargetOption.APPLICATIONS -> {
                                    assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                                    sendSignal(socket, SignalMessage.Applications(0, emptyList()))
                                }
                                else -> Unit
                            }
                            assertEquals(-1, socket.inputStream.read())
                            disconnected.countDown()
                        }
                    }
                    if (failFirstAttempt) (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        assertEquals(device, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                    }
                    server.acceptAuthenticated(device) { id ->
                        if (recreate) assertTrue(sharingID != id) else assertEquals(sharingID, id)
                    }.use { socket ->
                        assertEquals(0L, resumeRequested.count)
                        if (!recreate) {
                            assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                            sendSignal(socket, if (denied) SignalMessage.ResumeDenied else SignalMessage.ResumeAllowed)
                            if (denied) {
                                assertEquals(-1, socket.inputStream.read())
                                return@use
                            }
                        }
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    waitForControls()
                    if (picker != null) {
                        fun click(id: Int) = compose.onNodeWithText(context.getString(id)).performClick()
                        click(R.string.more)
                        click(R.string.change_target)
                        val label = if (picker == TargetOption.DISPLAY) {
                            click(R.string.select_screen)
                            context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
                        } else {
                            click(R.string.select_whole_application)
                            context.getString(R.string.application_search)
                        }
                        val visible = hasText(label)
                        compose.waitUntil(15_000) { compose.onAllNodes(visible).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNode(visible).assertIsDisplayed()
                    }
                    if (keyboardOpen) {
                        openKeyboard(scenario)
                        scenario.onActivity { assertTrue(it.moveTaskToBack(true)) }
                    } else if (recreate) scenario.recreate()
                    else scenario.moveToState(Lifecycle.State.CREATED)
                    assertTrue(disconnected.await(15, TimeUnit.SECONDS))
                    resumeRequested.countDown()
                    if (recreate) {
                        compose.onNodeWithText(context.getString(R.string.resume_sharing)).performClick()
                    } else {
                        if (keyboardOpen) {
                            context.startActivity(Intent(intent).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.RESUMED }
                        } else scenario.moveToState(Lifecycle.State.RESUMED)
                        compose.onNodeWithText(context.getString(R.string.screen_closed)).assertDoesNotExist()
                        compose.onNodeWithText(context.getString(R.string.resume_sharing)).assertDoesNotExist()
                    }
                    if (denied) {
                        val notice = hasText(context.getString(R.string.reconnect_stopped))
                        compose.waitUntil(15_000) { compose.onAllNodes(notice).fetchSemanticsNodes().isNotEmpty() }
                        request.get(15, TimeUnit.SECONDS)
                        return
                    }
                    if (failFirstAttempt) {
                        val failure = if (context.needsLocalNetworkPermission()) R.string.local_network_connection_failed
                            else R.string.reconnect_waiting
                        val status = hasText(context.getString(failure))
                        compose.waitUntil(15_000) {
                            runCatching { compose.onAllNodes(status).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
                        }
                        compose.onNode(status).assertIsDisplayed()
                        compose.onNodeWithText(context.getString(R.string.retry_connection)).performClick()
                    }
                    waitForControls()
                    if (keyboardOpen) {
                        val instrumentation = InstrumentationRegistry.getInstrumentation()
                        compose.onNodeWithText(context.getString(R.string.more)).performClick()
                        val menu = hasText(context.getString(R.string.change_target))
                        compose.onNode(menu).assertIsDisplayed()
                        compose.waitUntil(5_000) {
                            var opened = false
                            scenario.onActivity { opened = !it.hasWindowFocus() }
                            opened
                        }
                        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and hasAnyAncestor(isDialog()))
                            .performSemanticsAction(SemanticsActions.Dismiss)
                        compose.waitUntil(5_000) { compose.onAllNodes(menu).fetchSemanticsNodes().isEmpty() }
                        instrumentation.uiAutomation.waitForIdle(750, 5_000)
                        scenario.onActivity {
                            assertTrue(it.hasWindowFocus())
                            assertFalse((it.currentFocus as RemoteKeyboardView).isKeyboardVisible())
                        }
                    }
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    request.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun accessibilityDeniedAllowsViewingWithTheSameRegistration() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val viewing = CountDownLatch(1)
        val store = HostStore(context)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.PermissionRequired(HostPermission.ACCESSIBILITY))
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartMedia, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertTrue(viewing.await(25, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.SessionEnded(HostSessionEndReason.HOST_STOPPED))
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    fun waitForText(resource: Int) {
                        compose.waitUntil(20_000) {
                            compose.onAllNodes(hasText(context.getString(resource))).fetchSemanticsNodes().isNotEmpty()
                        }
                    }
                    waitForText(R.string.mac_accessibility_required)
                    compose.onNodeWithText(context.getString(R.string.retry_view_only)).performClick()
                    waitForText(R.string.view_only_status)
                    compose.onNodeWithText(context.getString(R.string.keyboard)).assertDoesNotExist()
                    viewing.countDown()
                    waitForText(R.string.mac_sharing_stopped)
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    request.get(15, TimeUnit.SECONDS)
                }
            } finally {
                viewing.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun viewingAfterPermissionDenialReturnsToTheListWhenTheWindowIsGone() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val viewing = CountDownLatch(1)
        val store = HostStore(context)
        val original = WindowInfo(7, 320, 240, app.name, "Original Doc", true, app.id)
        val replacement = original.copy(application = "Other App", title = "Other Doc", applicationId = app.id + 1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val request = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(original)))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(original)))
                        assertEquals(SignalMessage.StartWindowControl(original.id), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.PermissionRequired(HostPermission.ACCESSIBILITY))
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(replacement)))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(replacement)))
                        assertEquals(SignalMessage.StartWindow(replacement.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertTrue(viewing.await(25, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.SessionEnded(HostSessionEndReason.HOST_STOPPED))
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    compose.waitUntil(20_000) { compose.onAllNodes(hasText(original.title)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(original.title).performClick()
                    val viewOnly = context.getString(R.string.retry_view_only)
                    compose.waitUntil(20_000) { compose.onAllNodes(hasText(viewOnly)).fetchSemanticsNodes().isNotEmpty() }
                    scenario.recreate()
                    compose.onNodeWithText(viewOnly).performClick()
                    compose.waitUntil(20_000) { compose.onAllNodes(hasText(replacement.title)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(context.getString(R.string.target_unavailable)).assertIsDisplayed()
                    compose.onNodeWithText(original.title).assertDoesNotExist()
                    compose.onNodeWithText(replacement.title).performClick()
                    val viewOnlyStatus = context.getString(R.string.view_only_status)
                    compose.waitUntil(30_000) { compose.onAllNodes(hasText(viewOnlyStatus)).fetchSemanticsNodes().isNotEmpty() }
                    viewing.countDown()
                    val stopped = context.getString(R.string.mac_sharing_stopped)
                    compose.waitUntil(20_000) { compose.onAllNodes(hasText(stopped)).fetchSemanticsNodes().isNotEmpty() }
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    request.get(15, TimeUnit.SECONDS)
                }
            } finally {
                viewing.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun followsWindowTitleUntilSwitchingToWholeApplication() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val watching = CountDownLatch(1)
        val rename = CountDownLatch(1)
        val newTitle = "Updated document"
        val window = WindowInfo(7, 320, 240, app.name, "Document", true, app.id)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        watching.countDown()
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertTrue(rename.await(20, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.WindowTitle(window.id, newTitle))
                            sendSignal(socket, SignalMessage.WindowTitle(window.id + 1, "Other document"))
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Applications(0, listOf(ApplicationInfo(49, "Other App"), app)))
                        assertEquals(SignalMessage.StartApplicationControl(app.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            sendSignal(socket, SignalMessage.WindowTitle(window.id, newTitle))
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    assertTrue(watching.await(15, TimeUnit.SECONDS))
                    compose.onNodeWithText(window.title).performClick()
                    waitForControls()
                    compose.onNodeWithText(window.title).assertIsDisplayed()
                    rename.countDown()
                    compose.waitUntil(10_000) { compose.onAllNodes(hasText(newTitle)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(window.title).assertDoesNotExist()
                    compose.onNodeWithText(newTitle).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.more)).performClick()
                    compose.onNodeWithText(context.getString(R.string.change_target)).performClick()
                    compose.onNodeWithText(context.getString(R.string.open_desktop)).assertIsDisplayed()
                    compose.onNodeWithText(context.getString(R.string.show_current_application)).performClick()
                    waitForControls()
                    compose.onNodeWithText(newTitle).assertDoesNotExist()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun reconnectDuringFirstWindow(afterAnswer: Boolean, leaveWhileReconnecting: Boolean = false) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val watching = CountDownLatch(1)
        val reconnecting = CountDownLatch(1)
        val window = WindowInfo(7, 320, 240, app.name, "Document", true, app.id)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    fun respondWithWindow(socket: SSLSocket) {
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        respondWithWindow(socket)
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        watching.countDown()
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        respondWithWindow(socket)
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        if (afterAnswer) streamTestVideo(socket, startCapture = false, codec = "VP8") { socket.close() }
                    }
                    if (leaveWhileReconnecting) (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        assertEquals(device, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                        reconnecting.countDown()
                        assertEquals(-1, socket.inputStream.read())
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        respondWithWindow(socket)
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(25, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    assertTrue(watching.await(15, TimeUnit.SECONDS))
                    compose.onNodeWithText(window.title).performClick()
                    if (leaveWhileReconnecting) {
                        assertTrue(reconnecting.await(15, TimeUnit.SECONDS))
                        scenario.moveToState(Lifecycle.State.CREATED)
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        compose.onNodeWithText(context.getString(R.string.screen_closed)).assertDoesNotExist()
                        compose.onNodeWithText(context.getString(R.string.resume_sharing)).assertDoesNotExist()
                    }
                    waitForControls()
                    compose.onNodeWithText(window.title).assertIsDisplayed()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun reconnectDuringDisplaySwitch(afterStop: Boolean) {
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
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(display)))
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            if (afterStop) sendSignal(socket, SignalMessage.MediaStopped)
                            else socket.close()
                        }
                        if (afterStop) respondWithSelectedDisplay(socket)
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        respondWithSelectedDisplay(socket)
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(25, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    waitForControls()
                    compose.onNodeWithText(context.getString(R.string.more)).performClick()
                    compose.onNodeWithText(context.getString(R.string.change_target)).performClick()
                    compose.onNodeWithText(context.getString(R.string.select_screen)).performClick()
                    val name = context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
                    compose.waitUntil(10_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(name).performClick()
                    waitForControls()
                    compose.onNodeWithText(display.name).assertIsDisplayed()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput { click(center) }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun respondWithSelectedDisplay(socket: SSLSocket) {
        assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
        sendSignal(socket, SignalMessage.Displays(listOf(display)))
        assertEquals(SignalMessage.StartDisplayControl(display.id), receiveSignal(socket))
    }

    @Test fun changedDisplayRestartsWithNewCoordinatesOnSameConnection() = recoverFromDisplayChange(removed = false)
    @Test fun removedDisplayAllowsAnotherSelectionOnSameConnection() = recoverFromDisplayChange(removed = true)

    @Test fun removedDisplayDuringClipboardSyncReturnsToPickerAndResumesSync() =
        switchDuringClipboardSync(targetDisappeared = true)

    @Test fun appsCanBeChosenWhileClipboardSyncIsWaiting() = switchDuringClipboardSync(targetDisappeared = false)

    @Test fun appsCanBeChosenWhileManualClipboardReadIsWaiting() =
        switchDuringClipboardSync(targetDisappeared = false, automatic = false)

    private fun switchDuringClipboardSync(targetDisappeared: Boolean, automatic: Boolean = true) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val pendingRequest = CountDownLatch(1)
        val received = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        fun waitForPoll(channel: DataChannel): ClipboardRequest {
                            val requests = LinkedBlockingQueue<ClipboardRequest>()
                            channel.registerObserver(object : DataChannel.Observer {
                                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                                override fun onStateChange() = Unit
                                override fun onMessage(buffer: DataChannel.Buffer) {
                                    val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                                    requests.add(TestHost.read<ClipboardRequest>(bytes))
                                }
                            })
                            repeat(4) {
                                val request = checkNotNull(requests.poll(30, TimeUnit.SECONDS)) { "No automatic clipboard request received" }
                                if (request.operation == ClipboardOperation.AutoPoll) return request
                                assertEquals(ClipboardOperation.AutoStart, request.operation)
                                val reply = ClipboardResponse(request.sequence, ClipboardResult.Started)
                                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(reply)), false)))
                            }
                            error("Automatic clipboard polling did not start")
                        }
                        fun waitForRead(channel: DataChannel): ClipboardRequest {
                            val request = TestHost.read<ClipboardRequest>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(ClipboardOperation.Get, request.operation)
                            return request
                        }
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val request = if (automatic) waitForPoll(channel) else waitForRead(channel)
                            if (targetDisappeared) sendSignal(socket, SignalMessage.TargetUnavailable)
                            pendingRequest.countDown()
                            socket.soTimeout = 5_000
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            socket.soTimeout = 35_000
                            val late = ClipboardResponse(request.sequence, ClipboardResult.Text("Previous clipboard sample"))
                            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(late)), false)))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            if (automatic) waitForPoll(channel)
                            else {
                                val read = waitForRead(channel)
                                val reply = ClipboardResponse(read.sequence, ClipboardResult.Text("Current clipboard sample"))
                                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(reply)), false)))
                                assertTrue(received.await(10, TimeUnit.SECONDS))
                            }
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    waitForControls()
                    val initial = "Local clipboard sample"
                    scenario.onActivity { activity ->
                        activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Test", initial))
                    }
                    fun requestClipboard() {
                        compose.onNodeWithText(context.getString(R.string.more)).performClick()
                        val label = if (automatic) R.string.clipboard_automatic else R.string.clipboard_receive
                        val clipboard = hasText(context.getString(label))
                        compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(clipboard)
                        if (automatic) {
                            compose.onNode(isToggleable() and clipboard).performClick().assertIsOn()
                            compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and hasAnyAncestor(isDialog()))
                                .performSemanticsAction(SemanticsActions.Dismiss)
                        } else {
                            compose.onNode(clipboard and hasAnyAncestor(isDialog())).performClick()
                        }
                        compose.waitUntil(5_000) {
                            if (task.isDone) task.get()
                            var focused = false
                            scenario.onActivity { focused = it.hasWindowFocus() }
                            focused
                        }
                    }
                    requestClipboard()
                    if (!targetDisappeared) {
                        if (!pendingRequest.await(15, TimeUnit.SECONDS)) {
                            if (task.isDone) task.get()
                            error("The clipboard request did not reach the host")
                        }
                        compose.onNodeWithText(context.getString(R.string.applications)).performClick()
                    }
                    val search = hasText(context.getString(R.string.application_search))
                    compose.waitUntil(15_000) {
                        if (task.isDone) task.get()
                        compose.onAllNodes(search).fetchSemanticsNodes().isNotEmpty()
                    }
                    scenario.onActivity { activity ->
                        val contents = activity.getSystemService(ClipboardManager::class.java).primaryClip
                        assertEquals(initial, contents?.getItemAt(0)?.text?.toString())
                    }
                    compose.onNodeWithText(context.getString(R.string.open_desktop)).performClick()
                    waitForControls()
                    if (!automatic) {
                        requestClipboard()
                        compose.waitUntil(5_000) {
                            var current: String? = null
                            scenario.onActivity {
                                current = it.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
                            }
                            current == "Current clipboard sample"
                        }
                        received.countDown()
                    }
                    task.get(25, TimeUnit.SECONDS)
                }
            } finally {
                received.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun closedWindowWithUnconfirmedTextAllowsAnotherSelectionOnSameConnection() =
        recoverAfterUnconfirmedText(SignalMessage.TargetUnavailable, R.string.target_unavailable_text_unconfirmed)

    @Test fun captureFailureWithUnconfirmedTextAllowsAnotherSelectionOnSameConnection() =
        recoverAfterUnconfirmedText(SignalMessage.CaptureFailed, R.string.capture_failed_text_unconfirmed)

    @Test fun reloadingTheWindowListKeepsTheUnconfirmedTextWarning() =
        recoverAfterUnconfirmedText(SignalMessage.TargetUnavailable, R.string.target_unavailable_text_unconfirmed, TextLossAction.RELOAD_CATALOG)

    @Test fun canReopenOriginalWindowToCheckUnconfirmedText() =
        recoverAfterUnconfirmedText(null, R.string.text_delivery_unconfirmed)

    @Test fun recreatingThePickerAfterCaptureFailureKeepsTheUnconfirmedTextWarning() =
        recoverAfterUnconfirmedText(SignalMessage.CaptureFailed, R.string.capture_failed_text_unconfirmed, TextLossAction.RECREATE_PICKER)

    @Test fun disconnectingInTheApplicationPickerKeepsTheOriginalWindowAndTextWarning() =
        recoverAfterUnconfirmedText(null, R.string.text_delivery_unconfirmed, TextLossAction.PICK_APPLICATION)

    @Test fun captureFailureInTheApplicationPickerShowsTheTextWarningBeforeAnotherSelection() =
        recoverAfterUnconfirmedText(SignalMessage.CaptureFailed, R.string.capture_failed_text_unconfirmed, TextLossAction.PICK_APPLICATION)

    private enum class TextLossAction { NONE, RELOAD_CATALOG, RECREATE_PICKER, PICK_APPLICATION }

    private fun recoverAfterUnconfirmedText(failure: SignalMessage?, notice: Int, action: TextLossAction = TextLossAction.NONE) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val original = WindowInfo(7, 320, 240, app.name, "Original document", true, app.id)
        val replacement = original.copy(id = 8, title = "Replacement document")
        val resumeRequested = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    fun SSLSocket.listWindow(window: WindowInfo) {
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(this))
                        sendSignal(this, SignalMessage.Windows(0, listOf(window)))
                    }
                    fun SSLSocket.openFromPicker(window: WindowInfo) {
                        listWindow(window)
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(this))
                        sendSignal(this, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(this))
                        sendSignal(this, SignalMessage.WindowsWatchStopped)
                        listWindow(window)
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(this))
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        socket.openFromPicker(original)
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val text = TestHost.read<KeyboardText>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                            assertEquals("元の入力", text.text)
                            if (action == TextLossAction.PICK_APPLICATION) {
                                assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                                if (failure != null) sendSignal(socket, SignalMessage.Applications(0, emptyList()))
                            }
                            if (failure == null) {
                                socket.close()
                                return@streamTestVideo
                            }
                            sendSignal(socket, failure)
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            val late = TestHost.reply(KeyboardTextResult(text.sequence, posted = true))
                            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(late), false)))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        if (action == TextLossAction.RECREATE_PICKER) {
                            socket.listWindow(replacement)
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                            assertTrue(resumeRequested.await(15, TimeUnit.SECONDS))
                        } else if (failure != null) {
                            if (action == TextLossAction.RELOAD_CATALOG) {
                                assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                                sendSignal(socket, SignalMessage.CatalogUnavailable)
                            }
                            socket.openFromPicker(replacement)
                            streamTestVideo(socket, codec = "VP8") { channel ->
                                val text = TestHost.read<KeyboardText>(channel.nextMessage().get(15, TimeUnit.SECONDS))
                                assertEquals("新しい入力", text.text)
                                val result = TestHost.reply(KeyboardTextResult(text.sequence, posted = true))
                                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(result), false)))
                            }
                        }
                    }
                    if (failure == null) server.acceptAuthenticated(device).use { socket ->
                        assertEquals(0L, resumeRequested.count)
                        socket.listWindow(original)
                        assertEquals(SignalMessage.StartWindowControl(original.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val click = TestHost.read<PointerClick>(channel.nextMessage().get(20, TimeUnit.SECONDS))
                            assertEquals(1L, click.captureRevision)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    fun open(window: WindowInfo) {
                        val title = hasText(window.title)
                        compose.waitUntil(20_000) { compose.onAllNodes(title).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNode(title).performClick()
                    }
                    fun type(text: String) {
                        waitForControls()
                        openKeyboard(scenario)
                        scenario.onActivity { activity ->
                            val view = activity.window.decorView.findFocus() as RemoteKeyboardView
                            assertTrue(requireNotNull(view.onCreateInputConnection(EditorInfo())).commitText(text, 1))
                        }
                    }
                    open(original)
                    type("元の入力")
                    if (action == TextLossAction.PICK_APPLICATION) openApplicationList()
                    val warning = context.getString(notice)
                    val status = if (action == TextLossAction.RELOAD_CATALOG) context.getString(R.string.capture_catalog_unavailable) else warning
                    compose.waitUntil(15_000) {
                        compose.onAllNodes(hasText(status)).fetchSemanticsNodes().isNotEmpty()
                    }
                    if (action == TextLossAction.RECREATE_PICKER) {
                        scenario.recreate()
                        compose.onNodeWithText(context.getString(R.string.text_delivery_unconfirmed)).assertIsDisplayed()
                        compose.onNodeWithText(context.getString(R.string.retry_application_selection)).assertIsDisplayed()
                        resumeRequested.countDown()
                    } else if (failure == null) {
                        scenario.recreate()
                        compose.onNodeWithText(context.getString(notice)).assertIsDisplayed()
                        resumeRequested.countDown()
                        compose.onNodeWithText(context.getString(R.string.resume_sharing)).performClick()
                        waitForControls()
                        compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                            .performTouchInput { click(center) }
                    } else {
                        if (action == TextLossAction.RELOAD_CATALOG) {
                            compose.onNodeWithText(warning).assertIsDisplayed()
                            compose.onNodeWithText(context.getString(R.string.retry_capture_catalog)).performClick()
                            compose.waitUntil(15_000) {
                                compose.onAllNodes(hasText(replacement.title)).fetchSemanticsNodes().isNotEmpty()
                            }
                            compose.onNodeWithText(warning).assertIsDisplayed()
                        }
                        open(replacement)
                        type("新しい入力")
                    }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun recoverFromDisplayChange(removed: Boolean) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val change = CountDownLatch(1)
        val replacement = CountDownLatch(1)
        val rotated = display.copy(width = 1080, height = 1920)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            val store = HostStore(context)
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(display)))
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        respondWithSelectedDisplay(socket)
                        streamTestVideo(socket, codec = "VP8") {
                            assertTrue(change.await(25, TimeUnit.SECONDS))
                            sendSignal(socket, if (removed) SignalMessage.TargetUnavailable else SignalMessage.CaptureChanged)
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        if (removed) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                            assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatching)
                            assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.WindowsWatchStopped)
                            assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        } else {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(rotated)))
                            assertEquals(SignalMessage.StartDisplayControl(display.id), receiveSignal(socket))
                        }
                        streamTestVideo(socket, width = 240, height = 320, codec = "VP8") { channel ->
                            val message = channel.nextMessage()
                            replacement.countDown()
                            val click = TestHost.read<PointerClick>(message.get(25, TimeUnit.SECONDS))
                            assertTrue("Expected the new frame coordinates", kotlin.math.abs(click.x - 750_000L) < 4_000 &&
                                kotlin.math.abs(click.y - 250_000L) < 4_000)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    waitForControls()
                    compose.onNodeWithText(context.getString(R.string.more)).performClick()
                    compose.onNodeWithText(context.getString(R.string.change_target)).performClick()
                    compose.onNodeWithText(context.getString(R.string.select_screen)).performClick()
                    val name = context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
                    compose.waitUntil(10_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(name).performClick()
                    waitForControls()
                    change.countDown()
                    val label = if (removed) context.getString(R.string.open_desktop) else display.name
                    if (removed) {
                        val search = hasText(context.getString(R.string.application_search))
                        compose.waitUntil(15_000) { compose.onAllNodes(search).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithText(label).performClick()
                    }
                    compose.waitUntil(15_000) { replacement.count == 0L }
                    waitForControls()
                    compose.onNodeWithText(label).assertIsDisplayed()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput {
                            val fit = minOf(width / 240f, height / 320f)
                            click(center + Offset(60f * fit, -80f * fit))
                        }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                change.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun selectAndReconnect(displayTarget: Boolean, removal: Removal = Removal.BEFORE_LIST) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val drop = CountDownLatch(1)
        val zoomedTapReceived = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            val store = HostStore(context)
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket) {
                            if (displayTarget) {
                                repeat(2) { attempt ->
                                    assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                                    sendSignal(socket, SignalMessage.Displays(if (attempt == 0) emptyList() else listOf(display)))
                                }
                            } else {
                                assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                                sendSignal(socket, SignalMessage.Applications(0, listOf(app)))
                            }
                            assertEquals(SignalMessage.StopMedia, receiveWithoutApplicationIcons(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        if (displayTarget) {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(display)))
                            assertEquals(SignalMessage.StartDisplayControl(display.id), receiveSignal(socket))
                        } else {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, listOf(app)))
                            var message = receiveSignal(socket)
                            if (message == SignalMessage.ApplicationIcon(app.id)) {
                                sendSignal(socket, SignalMessage.ApplicationIconResult(app.id, ByteArray(0)))
                                message = receiveSignal(socket)
                            }
                            assertEquals(SignalMessage.StartApplicationControl(app.id), message)
                        }
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val point = TestHost.read<PointerClick>(channel.nextMessage().get(25, TimeUnit.SECONDS))
                            assertTrue("Expected the zoomed position, got $point", point.x in 645_000..665_000)
                            zoomedTapReceived.countDown()
                            assertTrue(drop.await(30, TimeUnit.SECONDS))
                            socket.close()
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        if (displayTarget) {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(if (removal == Removal.BEFORE_LIST) emptyList() else listOf(display)))
                            if (removal != Removal.BEFORE_LIST) {
                                assertEquals(SignalMessage.StartDisplayControl(display.id), receiveSignal(socket))
                                if (removal == Removal.BEFORE_OFFER) sendSignal(socket, SignalMessage.TargetUnavailable)
                                else streamTestVideo(socket, startCapture = false) {
                                    sendSignal(socket, SignalMessage.TargetUnavailable)
                                    assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                                    sendSignal(socket, SignalMessage.MediaStopped)
                                }
                            }
                        } else {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, emptyList()))
                        }
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            val point = TestHost.read<PointerClick>(channel.nextMessage().get(25, TimeUnit.SECONDS))
                            assertTrue("Expected the unzoomed position, got $point", point.x in 745_000..755_000)
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    fun click(id: Int) = compose.onNodeWithText(context.getString(id)).performClick()
                    fun choices() {
                        click(R.string.more)
                        click(R.string.change_target)
                        click(if (displayTarget) R.string.select_screen else R.string.select_whole_application)
                    }
                    waitForControls()
                    choices()
                    if (displayTarget) {
                        val name = context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
                        fun waitForDisplay() = compose.waitUntil(10_000) {
                            compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty()
                        }
                        compose.waitUntil(10_000) {
                            compose.onAllNodes(hasText(context.getString(R.string.no_available_screens))).fetchSemanticsNodes().isNotEmpty()
                        }
                        click(R.string.cancel)
                        waitForControls()
                        choices()
                        waitForDisplay()
                        compose.onNodeWithText(name).performClick()
                    } else {
                        compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.name)).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithText(app.name).performClick()
                    }
                    waitForControls()
                    val video = compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                    fun tapVideo() = video.performTouchInput {
                        val fit = minOf(width / 320f, height / 240f)
                        click(center + Offset(80f * fit, 0f))
                    }
                    video.performTouchInput {
                        down(0, center + Offset(-80f, 0f))
                        down(1, center + Offset(80f, 0f))
                        updatePointerBy(0, Offset(-50f, 0f))
                        updatePointerBy(1, Offset(50f, 0f))
                        move()
                        up(1)
                        up(0)
                    }
                    tapVideo()
                    assertTrue(zoomedTapReceived.await(10, TimeUnit.SECONDS))
                    drop.countDown()
                    val desktop = context.getString(R.string.open_desktop)
                    compose.waitUntil(30_000) { compose.onAllNodes(hasText(context.getString(R.string.application_search))).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(desktop).assertIsDisplayed().performClick()
                    waitForControls()
                    tapVideo()
                    scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                    task.get(30, TimeUnit.SECONDS)
                }
            } finally {
                drop.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    @Test fun resizedWindowAcceptsInputOnTheSameConnection() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val automaticSizeApplied = CountDownLatch(1)
        val readyToResize = CountDownLatch(1)
        val resizedStream = CountDownLatch(1)
        val window = WindowInfo(7, 320, 240, app.name, "Document", true, app.id)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            val store = HostStore(context)
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        fun sendWindow(info: WindowInfo) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, listOf(info)))
                        }
                        sendWindow(window)
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        sendWindow(window)
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        streamTestVideo(socket) {
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        sendWindow(window)
                        val automatic = receiveSignal(socket) as SignalMessage.StartWindowControl
                        assertEquals(window.id, automatic.id)
                        assertTrue(automatic.size != null)
                        streamTestVideo(socket) {
                            automaticSizeApplied.countDown()
                            assertTrue(readyToResize.await(20, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.CaptureChanged)
                            assertEquals(SignalMessage.RefreshWindow, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        streamTestVideo(socket, width = 240, height = 320) { channel ->
                            val click = channel.nextMessage()
                            resizedStream.countDown()
                            val point = TestHost.read<PointerClick>(click.get(20, TimeUnit.SECONDS))
                            assertTrue(point.x in 240_000..260_000 && point.y in 740_000..760_000)
                            socket.close()
                        }
                    }
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window.copy(width = 240, height = 320))))
                        val reconnected = receiveSignal(socket) as SignalMessage.StartWindowControl
                        assertEquals(window.id, reconnected.id)
                        assertTrue(reconnected.size != null)
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    compose.waitUntil(15_000) { compose.onAllNodes(hasText(window.title)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(window.title).performClick()
                    waitForControls()
                    compose.onNodeWithText(context.getString(R.string.more)).performClick()
                    val label = hasText(context.getString(R.string.resize_window_automatically))
                    val settings = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
                    val clipboard = hasText(context.getString(R.string.clipboard_automatic))
                    settings.performScrollToNode(clipboard)
                    compose.onNode(isToggleable() and clipboard).assertExists()
                    settings.performScrollToNode(label)
                    compose.onNode(isToggleable() and label).performClick()
                    assertTrue(automaticSizeApplied.await(30, TimeUnit.SECONDS))
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    waitForControls()
                    readyToResize.countDown()
                    assertTrue(resizedStream.await(30, TimeUnit.SECONDS))
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput {
                            val fit = minOf(width / 240f, height / 320f)
                            click(center + Offset(-60f * fit, 80f * fit))
                        }
                    task.get(25, TimeUnit.SECONDS)
                }
            } finally {
                readyToResize.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun openApplicationList() {
        compose.onNodeWithText(context.getString(R.string.more)).performClick()
        val changeTarget = hasText(context.getString(R.string.change_target)) and isEnabled()
        compose.waitUntil(5_000) { compose.onAllNodes(changeTarget).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(changeTarget).performClick()
        compose.onNodeWithText(context.getString(R.string.select_whole_application)).performClick()
    }

    private fun openKeyboard(scenario: ActivityScenario<VideoActivity>) {
        compose.onNode(hasText(context.getString(R.string.keyboard)) and isEnabled()).performClick()
        compose.waitUntil(5_000) {
            var visible = false
            scenario.onActivity { visible = (it.currentFocus as? RemoteKeyboardView)?.isKeyboardVisible() == true }
            visible
        }
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
    }

    private fun waitForControls() {
        val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
        compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun receiveWithoutApplicationIcons(socket: SSLSocket): SignalMessage {
        var request = receiveSignal(socket)
        while (request is SignalMessage.ApplicationIcon) {
            sendSignal(socket, SignalMessage.ApplicationIconResult(request.id, ByteArray(0)))
            request = receiveSignal(socket)
        }
        return request
    }
}
