package me.mallows.komado

import me.mallows.komado.protocol.WindowInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class WindowSelectionTest {
    @Test fun distinguishesDuplicateTitlesEvenWhenTheOnScreenListIsReordered() {
        val first = WindowInfo(1, 300, 200, "Editor", "タイトルなし", true, 123)
        val second = first.copy(id = 2)
        val third = first.copy(id = 3, title = "Document")
        val fourth = third.copy(id = 4, width = 640, applicationId = 456)
        val fifth = first.copy(id = 5, application = "Browser", applicationId = 789)
        val numbers = mapOf(1L to 1, 2L to 2, 3L to 1, 4L to 2)
        assertEquals(numbers, duplicateWindowNumbers(listOf(first, second, third, fourth, fifth)))
        assertEquals(numbers, duplicateWindowNumbers(listOf(fifth, fourth, third, second, first.copy(onScreen = false))))
    }
}
