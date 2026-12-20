package me.mallows.komado

import me.mallows.komado.protocol.ClipboardOperation
import me.mallows.komado.protocol.ClipboardResult
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardActionTest {
    @Test fun matchesRepliesToThePendingOperation() {
        val text = ClipboardResult.Text("copy")
        val replies = mapOf(
            ClipboardOperation.Get to setOf(text, ClipboardResult.Concealed),
            ClipboardOperation.Prepare to setOf(ClipboardResult.Ready),
            ClipboardOperation.Set("copy") to setOf(ClipboardResult.Ok, ClipboardResult.Changed),
            ClipboardOperation.AutoStart to setOf(ClipboardResult.Started),
            ClipboardOperation.AutoPoll to setOf(text, ClipboardResult.Unchanged),
            ClipboardOperation.AutoPrepare to setOf(ClipboardResult.Ready, ClipboardResult.Changed),
            ClipboardOperation.AutoSet("copy") to setOf(ClipboardResult.Ok, ClipboardResult.Changed),
        )
        val common = setOf(ClipboardResult.Unavailable, ClipboardResult.Busy)
        val all = replies.values.flatten().toSet() + common
        assertEquals(ClipboardAction.entries.toSet(), replies.keys.map(ClipboardAction::of).toSet())
        for ((operation, allowed) in replies) {
            val action = ClipboardAction.of(operation)
            assertEquals(allowed + common, all.filter(action::accepts).toSet())
        }
    }
}
