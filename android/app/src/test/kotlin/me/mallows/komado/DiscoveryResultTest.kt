package me.mallows.komado

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

class DiscoveryResultTest {
    @Test
    fun collectsResultsThatArriveAfterTheFirstOne() {
        val result = DiscoveryResult<String>(limitMillis = 5_000, settleMillis = 300)
        thread {
            result.add(listOf("other"))
            Thread.sleep(100)
            result.add(listOf("mac", "other"))
        }
        assertEquals(listOf("other", "mac"), result.await())
    }

    @Test
    fun returnsNothingWhenNoServiceAnswers() {
        val result = DiscoveryResult<String>(limitMillis = 100, settleMillis = 50)
        assertEquals(emptyList<String>(), result.await())
    }

    @Test
    fun finishingEndsTheWaitWithTheResultsSoFar() {
        val result = DiscoveryResult<String>(limitMillis = 5_000, settleMillis = 5_000)
        result.add(listOf("mac"))
        thread { Thread.sleep(50); result.finish() }
        val started = System.nanoTime()
        assertEquals(listOf("mac"), result.await())
        assertTrue(System.nanoTime() - started < 2_000_000_000L)
        result.add(listOf("late"))
        assertTrue(result.isDone)
    }

    @Test(expected = CancellationException::class)
    fun cancellingStopsTheWait() {
        val result = DiscoveryResult<String>(limitMillis = 5_000)
        thread { Thread.sleep(50); result.cancel() }
        result.await()
    }
}
