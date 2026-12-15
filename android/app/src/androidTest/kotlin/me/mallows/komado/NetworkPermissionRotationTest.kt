package me.mallows.komado

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import me.mallows.komado.protocol.PairingInvitation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class NetworkPermissionRotationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun connectOnceAfterRotation() = rotateDuringRequest(pairing = false)
    @Test fun useScannedQrOnceAfterRotation() = rotateDuringRequest(pairing = true)

    private fun rotateDuringRequest(pairing: Boolean) {
        val id = UUID.randomUUID().toString()
        val invitation = PairingInvitation("Mac", "127.0.0.1", 443, "AB".repeat(32), "CD".repeat(32))
        val connections = mutableListOf<String>()
        val registrations = mutableListOf<Pair<String?, PairingInvitation?>>()
        val launches = mutableListOf<Int>()
        lateinit var registry: ActivityResultRegistry
        lateinit var network: HomeNetworkPermission
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage != Stage.CREATED || activity !is ComponentActivity) return@ActivityLifecycleCallback
            val state = activity.savedStateRegistry
            registry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    assertEquals(Manifest.permission.ACCESS_LOCAL_NETWORK, input)
                    launches.add(requestCode)
                }
            }
            registry.onRestoreInstanceState(state.consumeRestoredStateForKey("permissionTest"))
            state.registerSavedStateProvider("permissionTest") { Bundle().also(registry::onSaveInstanceState) }
            network = HomeNetworkPermission(activity, registry, connections::add) {
                registrations.add(network.replacingHostId to it)
            }
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                compose.withRestoredOrientation(scenario) {
                    lateinit var original: ComponentActivity
                    scenario.onActivity {
                        original = it
                        if (pairing) {
                            ScannedPairing.put(invitation)
                            network.replacingHostId = id
                            network.pair(requestPermission = Manifest.permission.ACCESS_LOCAL_NETWORK)
                        } else network.connect(id, requestPermission = Manifest.permission.ACCESS_LOCAL_NETWORK)
                        it.requestedOrientation = if (it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                    compose.waitUntil(10_000) { original.isDestroyed }
                    scenario.onActivity {
                        assertNotSame(original, it)
                        assertTrue(connections.isEmpty() && registrations.isEmpty())
                        assertTrue(registry.dispatchResult(launches.single(), true))
                    }
                    scenario.recreate()
                    scenario.onActivity {
                        assertEquals(if (pairing) emptyList() else listOf(id), connections)
                        assertEquals(if (pairing) listOf(id to invitation) else emptyList(), registrations)
                        assertNull(ScannedPairing.take())
                        assertEquals(1, launches.size)
                    }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            ScannedPairing.clear()
        }
    }
}
