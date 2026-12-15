package me.mallows.komado

import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.DisplayInfo
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SignalMessageCodec
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.protocol.WindowSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ShareTargetTest {
    private val window = Selection.Window(WindowInfo(1, 1024, 768, "Editor", "Document", true, 3))
    private val size = WindowSize(1024, 768)
    private val sharing = TargetState(window, size, TargetPhase.SHARING)

    @Test fun unconfirmedTextStopsAutomaticResumeEvenInsideTheApplicationPicker() {
        val overlay = Picker.Applications(window, size)
        assertNull(sharing.afterDisconnect(null, null, unconfirmedText = true))
        assertNull(sharing.afterDisconnect(overlay, null, unconfirmedText = true))
        assertNull(sharing.afterDisconnect(overlay, window, unconfirmedText = true))
        assertEquals(window, sharing.resumableSelection)
        val reconnect = requireNotNull(sharing.afterDisconnect(overlay, null, unconfirmedText = false))
        assertSame(overlay, reconnect.target)
        assertEquals(window, reconnect.resumableSelection)
        assertNull(reconnect.size)
        assertEquals(TargetPhase.RECONNECTING, reconnect.phase)
    }

    @Test fun keepsTheWarningAfterCaptureEndsAndReconnectsToTheWindowList() {
        val closed = Picker.Windows(R.string.capture_failed_text_unconfirmed)
        val reconnect = requireNotNull(sharing.afterDisconnect(null, closed, unconfirmedText = true))
        assertSame(closed, reconnect.target)
        assertNull(reconnect.resumableSelection)
        assertNull(reconnect.size)
        assertEquals(reconnect, reconnect.afterDisconnect(null, null, unconfirmedText = true))
    }

    @Test fun recoversOnlyTheWindowBeingSharedAndSkipsCancelledSelections() {
        val starting = sharing.copy(phase = TargetPhase.OPENING)
        assertEquals(size, starting.afterDisconnect(null, null, false)?.size)
        val cancelled = starting.copy(returnToApps = true)
        assertNull(cancelled.resumableSelection)
        assertEquals(TargetState(Picker.Windows(), null, TargetPhase.RECONNECTING),
            cancelled.afterDisconnect(null, null, false))
        val launch = Picker.Applications(Picker.Applications(window, size))
        assertEquals(window, TargetState(launch, null, TargetPhase.PICKING).resumableSelection)
    }

    @Test fun restoresOnlyAnUnambiguousSelectionAndKeepsViewOnlyWindows() {
        val display = Selection.Display(DisplayInfo(2, 1440, 900, "External"))
        val application = Selection.Application(ApplicationInfo(3, "Editor"))
        for (item in listOf(Selection.Main, display, application, window, window.copy(viewOnly = true))) {
            val viewOnly = (item as? Selection.Window)?.viewOnly == true
            assertEquals(item, decodeRecoveryTarget(item.encodeRecoveryTarget(), viewOnly))
        }
        val windows = listOf(window.info, window.info.copy(id = 2))
        assertNull(decodeRecoveryTarget(SignalMessageCodec.encode(SignalMessage.Windows(0, windows)), false))
        assertNull(decodeRecoveryTarget(byteArrayOf(0), false))
        assertNull(decodeRecoveryTarget(null, false))
    }
}
