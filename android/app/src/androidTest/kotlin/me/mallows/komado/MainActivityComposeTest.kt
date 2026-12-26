package me.mallows.komado

import android.content.res.Configuration
import android.os.Build
import android.os.ParcelFileDescriptor
import android.text.format.DateUtils
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.PairingInvitation
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.KeyStoreException
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class MainActivityComposeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val createdHosts = mutableListOf<String>()

    @After fun cleanup() {
        val hosts = HostStore(compose.activity)
        hosts.snapshot().hosts.filter { it.id in createdHosts }.forEach {
            DeviceSigningKey(it.pairing.keyAlias).delete()
            hosts.remove(it)
        }
    }

    @Test fun addMacAvoidsSystemBars() {
        val activity = compose.activity
        val add = compose.onNodeWithText(activity.getString(R.string.add_host)).assertIsDisplayed().fetchSemanticsNode()
        if (Build.VERSION.SDK_INT >= 35) {
            compose.runOnIdle {
                val root = activity.window.decorView
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(root)).getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                assertTrue(add.boundsInWindow.bottom <= root.height - insets.bottom)
            }
        }
    }

    @Test fun addMacRemainsVisibleInLandscape() {
        val activity = compose.activity
        compose.withRestoredOrientation {
            compose.rotateTo(compose.activityRule.scenario, Configuration.ORIENTATION_LANDSCAPE)
            compose.onNodeWithText(activity.getString(R.string.add_host)).assertIsDisplayed()
        }
    }

    @Test fun sameNamedMacsHaveDistinctControlsAndRemovalConfirmation() {
        val activity = compose.activity
        val store = HostStore(activity)
        val name = "Mac ${UUID.randomUUID()}"
        val hosts = listOf("AB", "CD").map { code ->
            Host(UUID.randomUUID().toString(), name, "mac.local", pairing =
                Pairing(UUID.randomUUID().toString(), code.repeat(32), "me.mallows.komado.pair.${UUID.randomUUID()}"))
        }
        for (host in hosts) {
            assertTrue(store.add(host))
            createdHosts.add(host.id)
        }
        compose.activityRule.scenario.recreate()
        for (host in hosts) {
            compose.onNodeWithText(activity.getString(R.string.registration_details, host.displayAddress, host.registrationCode))
                .performScrollTo().assertIsDisplayed()
        }
        val removed = hosts.last()
        val label = activity.getString(R.string.host_with_registration, name, removed.displayAddress, removed.registrationCode)
        compose.onNodeWithContentDescription(activity.getString(R.string.host_actions, label)).performScrollTo().performClick()
        compose.onNodeWithText(activity.getString(R.string.remove_registration)).performClick()
        compose.onNodeWithText(activity.getString(R.string.remove_registration_message, label)).assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.remove_registration)).performClick()
        compose.activityRule.scenario.recreate()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(name).performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(activity.getString(R.string.home_actions)).assertDoesNotExist()
        assertEquals(listOf(hosts.first()), store.snapshot().hosts.filter { it.id in createdHosts })
    }

    @Test fun removingTheLastMacReturnsToAddMac() {
        val activity = compose.activity
        val store = HostStore(activity)
        val homeActions = compose.onNodeWithContentDescription(activity.getString(R.string.home_actions))
        homeActions.assertDoesNotExist()
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing =
            Pairing(UUID.randomUUID().toString(), "AB".repeat(32), Pairing.newKeyAlias()))
        assertTrue(store.add(host))
        createdHosts.add(host.id)
        compose.activityRule.scenario.recreate()
        homeActions.assertDoesNotExist()
        compose.onNodeWithContentDescription(activity.getString(R.string.host_actions, host.name)).performClick()
        compose.onNodeWithText(activity.getString(R.string.remove_registration)).performClick()
        compose.onNodeWithText(activity.getString(R.string.remove_registration)).performClick()
        val empty = hasText(activity.getString(R.string.empty_hosts))
        compose.waitUntil(5_000) { compose.onAllNodes(empty).fetchSemanticsNodes().isNotEmpty() }
        val scanStep = activity.getString(R.string.numbered_step, 3, activity.getString(R.string.empty_hosts_step_scan))
        compose.onNodeWithText(scanStep).assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.close_dialog)).assertDoesNotExist()
        homeActions.assertDoesNotExist()
        compose.onNodeWithText(activity.getString(R.string.add_host)).assertIsDisplayed().assertIsEnabled()
    }

    @Test fun registeredMacCanBeRemoved() {
        val activity = compose.activity
        val scenario = compose.activityRule.scenario
        val store = HostStore(activity)
        val id = UUID.randomUUID().toString()
        val name = "編集チーム共用のMacBook Pro ${id.take(8)}"
        val pairing = Pairing(UUID.randomUUID().toString(), "AB".repeat(32), "me.mallows.komado.pair.${UUID.randomUUID()}")
        val other = Host(UUID.randomUUID().toString(), "Other Mac", "127.0.0.1", pairing =
            Pairing(UUID.randomUUID().toString(), "CD".repeat(32), "me.mallows.komado.pair.${UUID.randomUUID()}"))
        assertTrue(store.add(other))
        createdHosts.add(other.id)
        val at = 1_700_000_000_000L
        val host = Host(id, name, "mac.local", pairing = pairing, lastConnectedAt = at,
            lastConnectedEndpoint = HostEndpoint("fd00::1", 48365))
        assertTrue(store.add(host))
        createdHosts.add(id)
        val key = DeviceSigningKey(pairing.keyAlias)
        val otherKey = DeviceSigningKey(other.pairing.keyAlias)
        key.getOrCreatePublicKeyDER()
        otherKey.getOrCreatePublicKeyDER()
        scenario.recreate()
        compose.withRestoredOrientation {
            fun openMenu() = compose.onNodeWithContentDescription(activity.getString(R.string.host_actions, name))
                .performScrollTo().performClick()
            fun remove() {
                openMenu()
                compose.onNodeWithText(activity.getString(R.string.remove_registration)).performClick()
            }
            val details = compose.onNode(hasText(name) and hasAnyAncestor(isDialog()))
            val confirmation = compose.onNodeWithText(activity.getString(R.string.remove_registration_message, name))

            compose.rotateTo(scenario, Configuration.ORIENTATION_PORTRAIT)
            openMenu()
            compose.onNodeWithText(activity.getString(R.string.host_details)).performClick()
            compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
            details.assertIsDisplayed()
            compose.onNodeWithText(activity.getString(R.string.registered_endpoint, "mac.local:48365"))
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(activity.getString(R.string.last_connected_endpoint, "[fd00::1]:48365"))
                .performScrollTo().assertIsDisplayed()
            val formatted = DateUtils.formatDateTime(activity, at,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME)
            compose.onNodeWithText(activity.getString(R.string.last_connected, formatted)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(activity.getString(R.string.close_dialog)).performClick()
            details.assertDoesNotExist()
            remove()
            val layouts = mutableListOf<TextLayoutResult>()
            confirmation.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse(layouts.single().hasVisualOverflow)
            compose.rotateTo(scenario, Configuration.ORIENTATION_PORTRAIT)
            compose.onNodeWithText(activity.getString(R.string.remove_registration_title)).assertIsDisplayed()
            confirmation.assertIsDisplayed()
            compose.onNodeWithText(activity.getString(R.string.cancel)).performClick()
            confirmation.assertDoesNotExist()
            assertTrue(store.snapshot().hosts.contains(host))

            remove()
            confirmation.assertIsDisplayed()
            val command = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK")
            ParcelFileDescriptor.AutoCloseInputStream(command).use { it.readBytes() }
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(activity.getString(R.string.remove_registration_message, name))).fetchSemanticsNodes().isEmpty() }
            assertTrue(store.snapshot().hosts.contains(host))

            remove()
            assertTrue(store.recordConnection(host, HostEndpoint("fd00::2", 48366), at + 60_000))
            compose.onNodeWithText(activity.getString(R.string.remove_registration)).performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isEmpty() }
            compose.onNode(isDialog()).assertDoesNotExist()
        }
        assertEquals(listOf(other), store.snapshot().hosts.filter { it.id in createdHosts })
        compose.waitUntil(5_000) { runCatching { key.signChallenge(ByteArray(32)) }.exceptionOrNull() is KeyStoreException }
        assertTrue(otherKey.signChallenge(ByteArray(32)).isNotEmpty())
    }

    @Test fun verifiesAnInterruptedRegistrationWithoutRepeatingTheInvitation() {
        val activity = compose.activity
        val store = HostStore(activity)
        val id = UUID.randomUUID()
        val scenario = compose.activityRule.scenario
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            try {
                val task = executor.submit {
                    (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        receiveSignal(socket) as SignalMessage.Pair
                        sendSignal(socket, SignalMessage.PairingChallenge(id, ByteArray(32)))
                        receiveSignal(socket) as SignalMessage.Proof
                        assertEquals(id.toString(), store.snapshot().pending?.pairing?.deviceID)
                        assertTrue(store.snapshot().hosts.none { it.pairing.deviceID == id.toString() })
                    }
                    (server.listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 10_000
                        assertEquals(id, (receiveSignal(socket) as SignalMessage.Authenticate).deviceID)
                        sendSignal(socket, SignalMessage.SessionInactive)
                    }
                    server.acceptAuthenticated(id).use { assertEquals(-1, it.inputStream.read()) }
                }
                val invitation = PairingInvitation("Test Mac", "127.0.0.1", server.listener.localPort, server.fingerprint.hex(), "AB".repeat(32))
                scenario.onActivity {
                    androidx.lifecycle.ViewModelProvider(it)[MacRegistration::class.java].start(invitation)
                }
                val check = hasText(activity.getString(R.string.check_registration))
                compose.waitUntil(15_000) { compose.onAllNodes(check).fetchSemanticsNodes().isNotEmpty() }
                val staged = requireNotNull(store.snapshot().pending)
                createdHosts.add(staged.id)
                compose.onNodeWithText(activity.getString(R.string.discard_registration)).performScrollTo().performClick()
                scenario.recreate()
                compose.onNodeWithText(activity.getString(R.string.discard_registration_title)).assertIsDisplayed()
                compose.onNodeWithText(activity.getString(R.string.cancel)).performClick()
                assertEquals(staged, store.snapshot().pending)
                compose.onNode(check).performClick()
                val failure = hasText(activity.getString(R.string.verification_failed_title))
                compose.waitUntil(10_000) { compose.onAllNodes(failure).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(staged, store.snapshot().pending)
                scenario.recreate()
                compose.onNodeWithText(activity.getString(R.string.retry_connection)).performClick()
                task.get(10, TimeUnit.SECONDS)
                compose.waitUntil(10_000) { store.snapshot().hosts.any { it.id == staged.id } }
                assertEquals(staged.pairing, store.snapshot().hosts.single { it.id == staged.id }.pairing)
                assertEquals(null, store.snapshot().pending)
            } finally {
                store.snapshot().pending?.takeIf { it.pairing.deviceID == id.toString() }?.let {
                    store.finishRegistration(it, accepted = false)
                    DeviceSigningKey(it.pairing.keyAlias).delete()
                }
                executor.shutdownNow()
            }
        }
    }

    @Test fun completesAuthenticatedQrPairingAfterRotation() {
        val activity = compose.activity
        val scenario = compose.activityRule.scenario
        val name = "Test Mac ${UUID.randomUUID().toString().take(8)}"
        val token = ByteArray(32) { (it + 1).toByte() }
        val challenge = ByteArray(32) { (it + 3).toByte() }
        val deviceID = UUID.randomUUID()
        val authenticated = CountDownLatch(1)
        val accept = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            val task = executor.submit {
                (server.listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 10_000
                    socket.startHandshake()
                    val request = receiveSignal(socket) as SignalMessage.Pair
                    assertArrayEquals(token, request.invitation)
                    sendSignal(socket, SignalMessage.PairingChallenge(deviceID, challenge))
                    val proof = receiveSignal(socket) as SignalMessage.Proof
                    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(request.publicKeyDER))
                    val valid = Signature.getInstance("SHA256withECDSA").apply {
                        initVerify(key)
                        update("komado.device-auth.v1\u0000".toByteArray())
                        update(challenge)
                    }.verify(proof.signatureDER)
                    assertTrue("The paired device must sign the challenge", valid)
                    authenticated.countDown()
                    assertTrue(accept.await(10, TimeUnit.SECONDS))
                    sendSignal(socket, SignalMessage.Accepted(deviceID))
                }
            }
            try {
                val invitation = PairingInvitation(name, "127.0.0.1", server.listener.localPort, server.fingerprint.hex(), token.hex())
                compose.withRestoredOrientation {
                    scenario.onActivity {
                        androidx.lifecycle.ViewModelProvider(it)[MacRegistration::class.java].start(invitation)
                    }
                    assertTrue(authenticated.await(8, TimeUnit.SECONDS))
                    val add = compose.onNodeWithText(activity.getString(R.string.add_host))
                    add.assertIsNotEnabled()
                    compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
                    assertTrue(HostStore(activity).snapshot().hosts.none { it.pairing.deviceID == deviceID.toString() })
                    add.assertIsNotEnabled()
                    val progress = compose.onNodeWithText(activity.getString(R.string.pairing_in_progress))
                    progress.assertIsDisplayed()
                    accept.countDown()
                    task.get(15, TimeUnit.SECONDS)
                    compose.waitUntil(10_000) {
                        val saved = HostStore(activity).snapshot().hosts.singleOrNull { it.pairing.deviceID == deviceID.toString() }
                        if (saved != null && saved.id !in createdHosts) createdHosts.add(saved.id)
                        saved != null && compose.onAllNodes(hasText(activity.getString(R.string.add_host)) and isEnabled())
                            .fetchSemanticsNodes().isNotEmpty()
                    }
                    progress.assertDoesNotExist()
                    compose.onNode(hasScrollAction()).performScrollToNode(hasText(name))
                    compose.onNodeWithText(name).assertIsDisplayed()
                    add.assertIsEnabled()
                }
            } finally {
                executor.shutdownNow()
                executor.awaitTermination(10, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun unreachableMacOffersRetryAndCancelWithoutLeavingUnpairedHost() {
        val activity = compose.activity
        val scenario = compose.activityRule.scenario
        val before = HostStore(activity).snapshot().hosts.map { it.id }.toSet()
        val invitation = PairingInvitation("Test Mac", "127.0.0.1", 1, "A".repeat(64), "B".repeat(64))
        compose.withRestoredOrientation {
            compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
            scenario.onActivity {
                androidx.lifecycle.ViewModelProvider(it)[MacRegistration::class.java].start(invitation)
            }
            val needsPermission = activity.needsLocalNetworkPermission()
            val retry = activity.getString(if (needsPermission) R.string.open_app_settings else R.string.retry_connection)
            val failure = if (needsPermission) R.string.pairing_network_failed_message else R.string.pairing_connection_unavailable
            fun awaitFailure() {
                compose.waitUntil(20_000) { compose.onAllNodes(hasText(retry) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                val message = compose.onNodeWithText(activity.getString(failure)).assertIsDisplayed()
                val layouts = mutableListOf<TextLayoutResult>()
                message.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                assertFalse(layouts.single().hasVisualOverflow)
            }
            awaitFailure()
            if (!needsPermission) {
                compose.onNodeWithText(retry).assertIsDisplayed().performTouchInput { click() }
                awaitFailure()
            }
            compose.onNodeWithText(activity.getString(R.string.cancel)).assertIsDisplayed().performTouchInput { click() }
            compose.onNodeWithText(retry).assertDoesNotExist()
            compose.onNodeWithText(activity.getString(R.string.add_host)).assertIsEnabled()
        }
        assertTrue(HostStore(activity).snapshot().hosts.all { it.id in before })
    }

    @Test fun changingTheMacIdentityRequiresConfirmationEvenAfterRecreation() {
        TestTlsServer().use { server ->
            val store = HostStore(compose.activity)
            val pairing = Pairing(UUID.randomUUID().toString(), "AB".repeat(32), "me.mallows.komado.pair.${UUID.randomUUID()}")
            val host = Host(UUID.randomUUID().toString(), "Original Mac", "registered.local", pairing = pairing)
            val invitation = PairingInvitation("Other Mac", "127.0.0.1", server.listener.localPort,
                server.fingerprint.hex(), "CD".repeat(32))
            assertTrue(store.add(host))
            createdHosts.add(host.id)
            val key = DeviceSigningKey(pairing.keyAlias)
            key.getOrCreatePublicKeyDER()
            val scenario = compose.activityRule.scenario
            scenario.onActivity { activity ->
                androidx.lifecycle.ViewModelProvider(activity)[MacRegistration::class.java].start(invitation, host)
            }
            scenario.recreate()
            compose.onNodeWithText(compose.activity.getString(R.string.replace_registration_title)).assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.cancel)).performClick()
            server.listener.soTimeout = 1_000
            assertThrows(SocketTimeoutException::class.java) { server.listener.accept().close() }
            assertEquals(host, store.snapshot().hosts.single { it.id == host.id })
            assertTrue(key.signChallenge(ByteArray(32)).isNotEmpty())
        }
    }

    @Test fun scanningAnAlreadyRegisteredMacKeepsTheExistingRegistration() {
        TestTlsServer().use { server ->
            val store = HostStore(compose.activity)
            val pairing = Pairing(UUID.randomUUID().toString(), server.fingerprint.hex(),
                "me.mallows.komado.pair.${UUID.randomUUID()}")
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "registered.local", pairing = pairing)
            val invitation = PairingInvitation("Renamed Mac", "127.0.0.1", server.listener.localPort,
                pairing.fingerprint, "AB".repeat(32))
            assertTrue(store.add(host))
            createdHosts.add(host.id)
            val key = DeviceSigningKey(pairing.keyAlias)
            key.getOrCreatePublicKeyDER()
            compose.activityRule.scenario.recreate()

            compose.activityRule.scenario.onActivity { activity ->
                androidx.lifecycle.ViewModelProvider(activity)[MacRegistration::class.java].start(invitation)
            }

            server.listener.soTimeout = 2_000
            assertThrows(SocketTimeoutException::class.java) { server.listener.accept().close() }
            val activity = compose.activity
            val add = compose.onNodeWithText(activity.getString(R.string.add_host))
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText(activity.getString(R.string.add_host)) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            add.assertIsEnabled()
            compose.onNodeWithText(activity.getString(R.string.pairing_failed_title)).assertDoesNotExist()
            assertEquals(listOf(host), store.snapshot().hosts.filter { it.pairing.fingerprint == pairing.fingerprint })
            assertTrue(key.signChallenge(ByteArray(32)).isNotEmpty())
        }
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02X".format(it) }
}
