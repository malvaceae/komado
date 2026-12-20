package me.mallows.komado

import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class KeyboardCaptureTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun controllingTheMacCapturesSystemShortcuts() = share(control = true) { captured -> assertTrue(captured) }

    @Test fun viewingOnlyLeavesSystemShortcutsToAndroid() = share(control = false) { captured -> assertFalse(captured) }

    private fun share(control: Boolean, check: (Boolean) -> Unit) {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1)
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(if (control) SignalMessage.StartControl else SignalMessage.StartMedia, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { assertEquals(-1, socket.inputStream.read()) }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, control)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    compose.waitUntil(30_000) {
                        var shown = false
                        scenario.onActivity {
                            shown = it.javaClass.getDeclaredMethod("getFirstFrameShown").apply { isAccessible = true }.invoke(it) as Boolean
                        }
                        shown
                    }
                    if (control) {
                        val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                        compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    }
                    compose.waitForIdle()
                    scenario.onActivity { check(it.window.attributes.hasKeyboardCapture()) }
                    scenario.onActivity { it.finish() }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }
}
