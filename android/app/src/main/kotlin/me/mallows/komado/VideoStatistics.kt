package me.mallows.komado

import android.content.Context
import org.webrtc.RTCStats

internal class VideoStatistics private constructor(
    val width: Int?, val height: Int?, val framesPerSecond: Double?,
    val roundTripSeconds: Double?, val jitterSeconds: Double?,
    val codec: String?, val decoder: String?, val framesDropped: Double?, val iceState: String?,
    private val sample: ReceiveSample?,
) {
    private data class ReceiveSample(
        val stream: String, val timestampUs: Double, val bytes: Double?,
        val packetsReceived: Double?, val packetsLost: Double?,
        val totalDecodeSeconds: Double?, val framesDecoded: Double?,
    )

    data class Interval(val bitsPerSecond: Double?, val packetLossPercent: Double?, val decodeSecondsPerFrame: Double?)

    fun since(previous: VideoStatistics): Interval? {
        val current = sample ?: return null
        val old = previous.sample ?: return null
        val elapsed = current.timestampUs - old.timestampUs
        if (current.stream != old.stream || !elapsed.isFinite() || elapsed <= 0) return null

        fun delta(now: Double?, before: Double?): Double? =
            if (now == null || before == null) null else (now - before).takeIf { it.isFinite() && it >= 0 }

        val bitsPerSecond = delta(current.bytes, old.bytes)?.let { it * 8_000_000 / elapsed }?.takeIf { it.isFinite() }
        val received = delta(current.packetsReceived, old.packetsReceived)
        // 遅れて届いたパケットや重複により、WebRTCの損失数は減ることがある。
        val loss = if (received != null && current.packetsLost != null && old.packetsLost != null) {
            val lost = current.packetsLost - old.packetsLost
            val expected = received + lost
            if (expected.isFinite() && expected > 0) lost.coerceAtLeast(0.0) / expected * 100 else null
        } else null
        val frames = delta(current.framesDecoded, old.framesDecoded)
        val decode = delta(current.totalDecodeSeconds, old.totalDecodeSeconds)
        val average = if (frames != null && frames > 0 && decode != null) decode / frames else null
        return Interval(bitsPerSecond, loss, average)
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
            fun seconds(name: String): Double? = (members[name] as? Number)?.toDouble()?.takeIf {
                it.isFinite() && it >= 0 && (it * 1000).isFinite()
            }
            val sample = if (inbound != null && inbound.timestampUs.isFinite()) {
                ReceiveSample(inbound.id, inbound.timestampUs, count("bytesReceived"), count("packetsReceived"),
                    count("packetsLost", allowNegative = true), seconds("totalDecodeTime"), count("framesDecoded"))
            } else null
            return VideoStatistics(width, height, fps, rtt, seconds("jitter"), codec, decoder, count("framesDropped"),
                transport?.members?.get("iceState") as? String, sample)
        }
    }
}

internal fun VideoStatistics.message(context: Context, previous: VideoStatistics?): String = with(context) {
    val unknown = getString(R.string.statistics_unknown)
    val size = if (width != null && height != null) getString(R.string.statistics_size_value, width, height) else unknown
    val fps = framesPerSecond?.let { getString(R.string.statistics_fps_value, it) } ?: unknown
    val rtt = roundTripSeconds?.let { getString(R.string.statistics_rtt_value, it * 1000) } ?: unknown
    val jitter = jitterSeconds?.let { getString(R.string.statistics_duration_value, it * 1000) } ?: unknown
    val dropped = framesDropped?.let { getString(R.string.statistics_count_value, it) } ?: unknown
    val interval = previous?.let { since(it) }
    val unavailable = if (previous == null) getString(R.string.statistics_measuring) else unknown
    val loss = interval?.packetLossPercent?.let { getString(R.string.statistics_percent_value, it) } ?: unavailable
    val bitrate = interval?.bitsPerSecond?.let { getString(R.string.statistics_bitrate_value, it / 1_000_000) } ?: unavailable
    val decode = interval?.decodeSecondsPerFrame?.let { getString(R.string.statistics_duration_value, it * 1000) } ?: unavailable
    val connection = getString(when (iceState) {
        "new" -> R.string.statistics_connection_new
        "checking" -> R.string.statistics_connection_checking
        "connected", "completed" -> R.string.statistics_connection_connected
        "disconnected" -> R.string.statistics_connection_disconnected
        "failed" -> R.string.statistics_connection_failed
        "closed" -> R.string.statistics_connection_closed
        else -> R.string.statistics_unknown
    })
    getString(R.string.statistics_message, size, fps, rtt, codec ?: unknown, decoder ?: unknown, loss, dropped, bitrate,
        connection, jitter, decode)
}
