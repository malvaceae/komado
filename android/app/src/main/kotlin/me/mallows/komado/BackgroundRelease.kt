package me.mallows.komado

import java.util.concurrent.Executors

// TLSの終了通知やWebRTCのスレッドの終了は相手や回線の状態で長くかかるため、画面のスレッドでは待たない。
internal object BackgroundRelease {
    private val connections = Executors.newCachedThreadPool { Thread(it, "komado-connection-close").apply { isDaemon = true } }
    // WebRTCの解放は作成と同じ順に行う必要があるため、1本のスレッドで順に処理する。
    private val media = Executors.newSingleThreadExecutor { Thread(it, "komado-media-release").apply { isDaemon = true } }

    fun close(resource: AutoCloseable?) {
        if (resource != null) connections.execute { runCatching { resource.close() } }
    }

    fun releaseMedia(block: () -> Unit) = media.execute { runCatching(block) }
}
