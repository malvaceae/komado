package me.mallows.komado

import org.webrtc.RTCStats

internal data class VideoStatistics(val width: Int?, val height: Int?, val framesPerSecond: Double?,
                                    val roundTripSeconds: Double?, val codec: String?, val decoder: String?,
                                    val framesDropped: Double?, val iceState: String?) {
    private data class ReceiveSample(val stream: String, val timestampUs: Double, val bytes: Double?,
                                     val packetsReceived: Double?, val packetsLost: Double?) {
        fun elapsedSince(previous: ReceiveSample): Double? = (timestampUs - previous.timestampUs)
            .takeIf { stream == previous.stream && it.isFinite() && it > 0 }
    }
    private var receiveSample: ReceiveSample? = null

    fun receiveBitsPerSecond(previous: VideoStatistics): Double? {
        val current = receiveSample ?: return null
        val old = previous.receiveSample ?: return null
        val elapsed = current.elapsedSince(old) ?: return null
        val bytes = (current.bytes ?: return null) - (old.bytes ?: return null)
        if (bytes < 0) return null
        return (bytes * 8_000_000 / elapsed).takeIf { it.isFinite() }
    }

    fun packetLossPercentSince(previous: VideoStatistics): Double? {
        val current = receiveSample ?: return null
        val old = previous.receiveSample ?: return null
        if (current.elapsedSince(old) == null) return null
        val received = (current.packetsReceived ?: return null) - (old.packetsReceived ?: return null)
        val lost = (current.packetsLost ?: return null) - (old.packetsLost ?: return null)
        val expected = received + lost
        if (received < 0 || !expected.isFinite() || expected <= 0) return null
        // 遅れて届いたパケットや重複により、WebRTCの損失数は減ることがある。
        return lost.coerceAtLeast(0.0) / expected * 100
    }

    companion object {
        fun from(stats: Map<String, RTCStats>): VideoStatistics {
            val inbound = stats.values.filter {
                it.type == "inbound-rtp" && (it.members["kind"] == "video" || it.members["mediaType"] == "video")
            }.singleOrNull()
            val members = inbound?.members.orEmpty()
            fun positiveDimension(name: String): Int? {
                val value = (members[name] as? Number)?.toDouble() ?: return null
                if (!value.isFinite() || value !in 1.0..32768.0 || value % 1.0 != 0.0) return null
                return value.toInt()
            }
            val width = positiveDimension("frameWidth")
            val height = positiveDimension("frameHeight")
            val fps = (members["framesPerSecond"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it in 0.0..1000.0 }
            val transport = (members["transportId"] as? String)?.let(stats::get)?.takeIf { it.type == "transport" }
            val pair = (transport?.members?.get("selectedCandidatePairId") as? String)?.let(stats::get)
                ?.takeIf { it.type == "candidate-pair" }
            val rtt = (pair?.members?.get("currentRoundTripTime") as? Number)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..3600.0 }
            val codec = (members["codecId"] as? String)?.let(stats::get)?.takeIf { it.type == "codec" }
                ?.members?.get("mimeType")?.let { it as? String }
                ?.takeIf { it.startsWith("video/", ignoreCase = true) && it.length > "video/".length }
                ?.substringAfter('/')
            val decoder = (members["decoderImplementation"] as? String)?.takeIf { it.isNotBlank() }
            fun count(name: String, allowNegative: Boolean = false): Double? = (members[name] as? Number)?.toDouble()
                ?.takeIf { it.isFinite() && (allowNegative || it >= 0) && it % 1.0 == 0.0 }
            val iceState = transport?.members?.get("iceState") as? String
            return VideoStatistics(width, height, fps, rtt, codec, decoder, count("framesDropped"), iceState).also { result ->
                if (inbound != null && inbound.timestampUs.isFinite()) {
                    result.receiveSample = ReceiveSample(inbound.id, inbound.timestampUs, count("bytesReceived"),
                        count("packetsReceived"), count("packetsLost", allowNegative = true))
                }
            }
        }
    }
}
