package me.mallows.komado

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.RTCStats

@RunWith(AndroidJUnit4::class)
class VideoStatisticsTest {
    private fun stat(type: String, id: String, values: Map<String, Any>) = RTCStats(1, type, id, values)

    @Test fun usesTheVideoTransportsSelectedPairOnly() {
        val stats = listOf(
            stat("inbound-rtp", "video", mapOf("kind" to "video", "transportId" to "transport", "frameWidth" to 1280,
                "frameHeight" to 720, "framesPerSecond" to 29.5, "codecId" to "codec", "decoderImplementation" to "ExampleDecoder",
                "packetsReceived" to 90, "packetsLost" to 10, "framesDropped" to 3)),
            stat("codec", "codec", mapOf("mimeType" to "video/H264")),
            stat("transport", "transport", mapOf("selectedCandidatePairId" to "selected", "iceState" to "completed")),
            stat("transport", "otherTransport", mapOf("iceState" to "failed")),
            stat("candidate-pair", "selected", mapOf("currentRoundTripTime" to 0.042)),
            stat("candidate-pair", "other", mapOf("currentRoundTripTime" to 9.0)),
            stat("inbound-rtp", "audio", mapOf("kind" to "audio")),
        ).associateBy { it.id }
        assertEquals(VideoStatistics(1280, 720, 29.5, 0.042, "H264", "ExampleDecoder", 3.0, "completed"), VideoStatistics.from(stats))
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
        assertEquals(VideoStatistics(null, null, null, null, null, null, null, null), VideoStatistics.from(mapOf(video.id to video, second.id to second)))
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
        assertEquals(10.0, duringLoss.packetLossPercentSince(beforeLoss))
        assertEquals(0.0, sample(3_000_000, 290, 10).packetLossPercentSince(duringLoss))
        assertEquals(0.0, sample(3_000_000, 320, 8).packetLossPercentSince(duringLoss))
        val withDuplicates = sample(1_000_000, 100, -4)
        assertEquals(10.0, sample(2_000_000, 190, 6).packetLossPercentSince(withDuplicates))
        assertNull(sample(3_000_000, 190, 10).packetLossPercentSince(duringLoss))
        assertNull(sample(3_000_000, 200, 10, stream = "other").packetLossPercentSince(duringLoss))
        assertNull(sample(2_000_000, 200, 10).packetLossPercentSince(duringLoss))
        assertNull(sample(3_000_000, 20, 1).packetLossPercentSince(duringLoss))
        assertNull(sample(3_000_000, 200, null).packetLossPercentSince(duringLoss))
        assertNull(sample(3_000_000, 200, Double.NaN).packetLossPercentSince(duringLoss))
        assertNull(sample(3_000_000, 200, 11).framesDropped)
    }

    @Test fun bitrateUsesTwoSamplesFromTheSameVideoStream() {
        fun sample(time: Long, stream: String = "video", bytes: Any? = 1_000): VideoStatistics {
            val members = mutableMapOf<String, Any>("kind" to "video")
            if (bytes != null) members["bytesReceived"] = bytes
            val video = RTCStats(time, "inbound-rtp", stream, members)
            return VideoStatistics.from(mapOf(video.id to video))
        }
        val first = sample(1_000_000)
        assertEquals(2_000_000.0, sample(2_000_000, bytes = 251_000).receiveBitsPerSecond(first))
        assertEquals(0.0, sample(2_000_000).receiveBitsPerSecond(first))
        assertNull(sample(2_000_000, stream = "other").receiveBitsPerSecond(first))
        assertNull(sample(1_000_000).receiveBitsPerSecond(first))
        assertNull(sample(2_000_000, bytes = 999).receiveBitsPerSecond(first))
        assertNull(sample(2_000_000, bytes = null).receiveBitsPerSecond(first))
        assertNull(sample(2_000_000, bytes = Double.NaN).receiveBitsPerSecond(first))
    }
}
