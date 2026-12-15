package me.mallows.komado

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.webrtc.RTCStats

class VideoStatisticsTest {
    private fun stat(type: String, id: String, values: Map<String, Any>) = RTCStats(1, type, id, values)

    @Test fun usesTheVideoTransportsSelectedPairOnly() {
        val stats = listOf(
            stat("inbound-rtp", "video", mapOf("kind" to "video", "transportId" to "transport", "frameWidth" to 1280,
                "frameHeight" to 720, "framesPerSecond" to 29.5, "codecId" to "codec", "decoderImplementation" to "ExampleDecoder",
                "packetsReceived" to 90, "packetsLost" to 10, "framesDropped" to 3, "jitter" to 0.015)),
            stat("codec", "codec", mapOf("mimeType" to "video/H264")),
            stat("transport", "transport", mapOf("selectedCandidatePairId" to "selected", "iceState" to "completed")),
            stat("transport", "otherTransport", mapOf("iceState" to "failed")),
            stat("candidate-pair", "selected", mapOf("currentRoundTripTime" to 0.042)),
            stat("candidate-pair", "other", mapOf("currentRoundTripTime" to 9.0)),
            stat("inbound-rtp", "audio", mapOf("kind" to "audio")),
        ).associateBy { it.id }
        val result = VideoStatistics.from(stats)
        assertEquals(1280, result.width)
        assertEquals(720, result.height)
        assertEquals(29.5, result.framesPerSecond)
        assertEquals(0.042, result.roundTripSeconds)
        assertEquals(0.015, result.jitterSeconds)
        assertEquals("H264", result.codec)
        assertEquals("ExampleDecoder", result.decoder)
        assertEquals(3.0, result.framesDropped)
        assertEquals("completed", result.iceState)
    }

    @Test fun ignoresMissingMalformedOrAmbiguousValues() {
        val video = stat("inbound-rtp", "video", mapOf("kind" to "video", "transportId" to "missing",
            "frameWidth" to -1, "frameHeight" to 3.5, "framesPerSecond" to Double.NaN))
        val result = VideoStatistics.from(mapOf(video.id to video))
        assertNull(result.width)
        assertNull(result.height)
        assertNull(result.framesPerSecond)
        assertNull(result.roundTripSeconds)
        assertNull(result.codec)
        assertNull(result.decoder)
        val second = stat("inbound-rtp", "second", mapOf("kind" to "video", "frameWidth" to 640))
        val ambiguous = VideoStatistics.from(mapOf(video.id to video, second.id to second))
        assertNull(ambiguous.width)
        assertNull(ambiguous.jitterSeconds)
        assertNull(ambiguous.since(result))
    }

    @Test fun ignoresAnUnrelatedCodec() {
        val video = stat("inbound-rtp", "video", mapOf("kind" to "video", "codecId" to "codec"))
        val audioCodec = stat("codec", "codec", mapOf("mimeType" to "audio/opus"))
        assertNull(VideoStatistics.from(mapOf(video.id to video, audioCodec.id to audioCodec)).codec)
    }

    @Test fun packetLossUsesTheLatestSamplesFromTheSameStream() {
        fun sample(time: Long, received: Any, lost: Any?, stream: String = "video"): VideoStatistics {
            val members = mutableMapOf<String, Any>("kind" to "video", "packetsReceived" to received, "framesDropped" to Double.NaN)
            if (lost != null) members["packetsLost"] = lost
            val video = RTCStats(time, "inbound-rtp", stream, members)
            return VideoStatistics.from(mapOf(stream to video))
        }
        val beforeLoss = sample(1_000_000, 100, 0)
        val duringLoss = sample(2_000_000, 190, 10)
        assertEquals(10.0, duringLoss.since(beforeLoss)?.packetLossPercent)
        assertEquals(0.0, sample(3_000_000, 290, 10).since(duringLoss)?.packetLossPercent)
        assertEquals(0.0, sample(3_000_000, 320, 8).since(duringLoss)?.packetLossPercent)
        val withDuplicates = sample(1_000_000, 100, -4)
        assertEquals(10.0, sample(2_000_000, 190, 6).since(withDuplicates)?.packetLossPercent)
        assertNull(sample(3_000_000, 190, 10).since(duringLoss)?.packetLossPercent)
        assertNull(sample(3_000_000, 200, 10, stream = "other").since(duringLoss)?.packetLossPercent)
        assertNull(sample(2_000_000, 200, 10).since(duringLoss)?.packetLossPercent)
        assertNull(sample(3_000_000, 20, 1).since(duringLoss)?.packetLossPercent)
        assertNull(sample(3_000_000, 200, null).since(duringLoss)?.packetLossPercent)
        assertNull(sample(3_000_000, 200, Double.NaN).since(duringLoss)?.packetLossPercent)
        assertNull(sample(3_000_000, 200, 11).framesDropped)
    }

    @Test fun reportsOnlyNewlyDecodedFramesOfTheSameStream() {
        fun sample(time: Long, frames: Int, duration: Double, stream: String = "video"): VideoStatistics {
            val stats = RTCStats(time, "inbound-rtp", stream, mapOf("kind" to "video", "framesDecoded" to frames,
                "totalDecodeTime" to duration, "jitter" to -0.01))
            return VideoStatistics.from(mapOf(stream to stats))
        }
        val first = sample(1_000_000, 10, 0.5)
        assertNull(first.jitterSeconds)
        val measured = sample(2_000_000, 35, 0.6).since(first)
        assertEquals(0.004, requireNotNull(measured?.decodeSecondsPerFrame), 1e-9)
        assertNull(sample(2_000_000, 10, 0.5).since(first)?.decodeSecondsPerFrame)
        assertNull(sample(2_000_000, 20, 0.2).since(first)?.decodeSecondsPerFrame)
        assertNull(sample(2_000_000, 20, Double.NaN).since(first)?.decodeSecondsPerFrame)
        assertNull(sample(2_000_000, 2, 0.7).since(first)?.decodeSecondsPerFrame)
        assertNull(sample(2_000_000, 35, 0.6, "new").since(first))
        assertNull(sample(1_000_000, 35, 0.6).since(first))
    }

    @Test fun bitrateUsesTwoSamplesFromTheSameVideoStream() {
        fun sample(time: Long, stream: String = "video", bytes: Any? = 1_000): VideoStatistics {
            val members = mutableMapOf<String, Any>("kind" to "video")
            if (bytes != null) members["bytesReceived"] = bytes
            val video = RTCStats(time, "inbound-rtp", stream, members)
            return VideoStatistics.from(mapOf(video.id to video))
        }
        val first = sample(1_000_000)
        assertEquals(2_000_000.0, sample(2_000_000, bytes = 251_000).since(first)?.bitsPerSecond)
        assertEquals(0.0, sample(2_000_000).since(first)?.bitsPerSecond)
        assertNull(sample(2_000_000, stream = "other").since(first)?.bitsPerSecond)
        assertNull(sample(1_000_000).since(first)?.bitsPerSecond)
        assertNull(sample(2_000_000, bytes = 999).since(first)?.bitsPerSecond)
        assertNull(sample(2_000_000, bytes = null).since(first)?.bitsPerSecond)
        assertNull(sample(2_000_000, bytes = Double.NaN).since(first)?.bitsPerSecond)
    }
}
