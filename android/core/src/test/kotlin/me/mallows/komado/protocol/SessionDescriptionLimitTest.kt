package me.mallows.komado.protocol

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionDescriptionLimitTest {
    private fun sdp(candidates: List<Pair<Long, String>>, padding: Int): String {
        val lines = candidates.map { (priority, address) -> "a=candidate:1 1 udp $priority $address 50000 typ host generation 0" }
        val sections = listOf("video", "audio", "application").map { media ->
            "m=$media 9 UDP/TLS/RTP/SAVPF 96\r\na=mid:$media\r\n" + lines.joinToString("\r\n")
        }
        return "v=0\r\na=x:" + "a".repeat(padding) + "\r\n" + sections.joinToString("\r\n") + "\r\n"
    }

    @Test fun keepsDescriptionsWithinTheLimit() {
        val small = sdp(listOf(100L to "192.0.2.1"), 10)
        assertEquals(small, SessionDescriptionLimit.fit(small))
    }

    @Test fun removesLowestPriorityCandidatesFromEverySection() {
        val candidates = (0 until 40).map { (1_000L + it) to "2001:db8::$it" } + (2_000_000_000L to "192.0.2.10")
        val large = sdp(candidates, 5_000)
        assertTrue(large.toByteArray().size > SessionDescriptionLimit.MAX_BYTES)
        val fitted = assertNotNull(SessionDescriptionLimit.fit(large))
        assertTrue(fitted.toByteArray().size <= SessionDescriptionLimit.MAX_BYTES)
        assertEquals(3, fitted.split("192.0.2.10").size - 1)
        assertFalse(fitted.contains("2001:db8::0 "))
        assertTrue(fitted.contains("2001:db8::39 "))
        assertEquals(0, fitted.split("\r\n").count { it.startsWith("a=candidate:") } % 3)
    }

    @Test fun failsWhenOnlyOneCandidateCannotFit() {
        assertNull(SessionDescriptionLimit.fit(sdp(listOf(1L to "192.0.2.1", 2L to "192.0.2.2"), 13_000)))
    }
}
