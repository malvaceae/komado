package me.mallows.komado

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CompositionPreviewTest {
    @Test fun revealsOnlyTheEditWithAConfirmedTarget() {
        var sequence = 0L
        val preview = CompositionPreview { ++sequence }
        preview.changed()
        preview.changed()
        preview.changed()
        assertEquals("••••", preview.text)
        assertEquals(1L, sequence)
        preview.confirm(1) { error("The confirmation was for an earlier edit") }
        assertEquals(2L, sequence)
        preview.confirm(2) { "にほん" }
        assertEquals("にほん", preview.text)
        preview.changed()
        assertEquals("••••", preview.text)
        preview.confirm(2) { error("Repeated confirmation") }
        preview.confirm(3) { "日本" }
        assertEquals("日本", preview.text)
        preview.clear()
        assertNull(preview.text)
    }

    @Test fun movingFocusKeepsUnfinishedTextHiddenEvenAfterALateReply() {
        var sequence = 0L
        val preview = CompositionPreview { ++sequence }
        preview.changed()
        preview.hideUntilFinished()
        preview.changed()
        preview.confirm(1) { error("Focus moved") }
        assertEquals("••••", preview.text)
        assertEquals(1L, sequence)
        preview.clear()
        preview.changed()
        preview.confirm(1) { error("Previous composition") }
        preview.confirm(2) { "次" }
        assertEquals("次", preview.text)
        preview.hideUntilFinished()
        assertEquals("••••", preview.text)
        preview.clear()
        preview.confirm(2) { error("Already committed") }
        assertNull(preview.text)
    }

    @Test fun eachEditAndCommitKeepTheFirstRequestUntilTheCompositionEnds() {
        val requests = mutableListOf<Long?>()
        val preview = CompositionPreview { first ->
            requests.add(first)
            requests.size.toLong()
        }
        preview.changed()
        preview.changed()
        preview.confirm(1) { error("Superseded") }
        preview.confirm(2) { "字" }
        preview.hideUntilFinished()
        assertEquals(1L, preview.composition)
        preview.clear()
        assertNull(preview.composition)
        preview.changed()
        assertEquals(3L, preview.composition)
        assertEquals(listOf(null, 1L, null), requests)
    }

    @Test fun noReplyOrUnavailableConnectionNeverReadsComposingText() {
        val preview = CompositionPreview { null }
        preview.changed()
        preview.confirm(1) { error("No request") }
        assertEquals("••••", preview.text)
        preview.clear()
        assertNull(preview.text)
    }
}
