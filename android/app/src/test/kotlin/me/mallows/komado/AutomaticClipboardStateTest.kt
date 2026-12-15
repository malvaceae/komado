package me.mallows.komado

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticClipboardStateTest {
    @Test fun preservesBothCopiesOnConflictAndResumesWithTheNextChange() {
        for (notified in listOf(true, false)) {
            val state = AutomaticClipboardState(100)
            assertTrue(state.canReceive(100, 100))
            if (notified) state.changed(101, true)
            assertFalse(state.canReceive(100, 101))
            assertTrue(state.matches(101))
            assertFalse(state.dirty)
            state.changed(101, true)
            assertFalse(state.dirty)
            state.changed(102, true)
            assertTrue(state.dirty)
            state.delivered(101)
            assertTrue(state.dirty)
            state.delivered(102)
            assertTrue(state.canReceive(102, 102))
        }
    }

    @Test fun rejectsStaleCopiesAfterClearingOrReplacingAnEmptyClipboard() {
        val state = AutomaticClipboardState(null)
        assertTrue(state.canReceive(null, null))
        assertFalse(state.canReceive(null, 32))
        assertFalse(state.canReceive(32, null))
        assertFalse(state.dirty)
        assertTrue(state.canReceive(null, null))
    }

    @Test fun tracksOnlyNewAllowedChangesAndDoesNotClearNewerCopies() {
        val state = AutomaticClipboardState(100)
        assertFalse(state.dirty)
        state.changed(100, true) // コピーしなくてもテキスト分類の完了時に通知が届く。
        assertFalse(state.dirty)
        state.changed(101, true)
        assertTrue(state.dirty)
        state.changed(102, true)
        state.delivered(101)
        assertTrue(state.dirty)
        state.delivered(102)
        assertFalse(state.dirty)
        state.changed(103, false)
        assertFalse(state.dirty)
        state.changed(104, true)
        state.changed(null, false)
        assertFalse(state.dirty)
        assertFalse(state.matches(null))
        state.reset(105)
        assertFalse(state.dirty)
        assertTrue(state.matches(105))
    }
}
