package me.mallows.komado

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.security.DeviceSigningKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

internal fun HostStore.add(host: Host) = stageRegistration(host, null) && finishRegistration(host, accepted = true)

@RunWith(AndroidJUnit4::class)
class HostStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferenceName = "komado-test-${UUID.randomUUID()}"
    private val store = HostStore(context, preferenceName)

    @After fun cleanup() { context.deleteSharedPreferences(preferenceName) }

    @Test fun addsOnlyPairedHostsAndRejectsDuplicates() {
        val paired = Pairing(UUID.randomUUID().toString(), "AB".repeat(32),
            "me.mallows.komado.pair.${UUID.randomUUID()}")
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing = paired)
        assertTrue(store.add(host))
        assertFalse(store.add(host))
        val secondPairing = paired.copy(deviceID = UUID.randomUUID().toString(), keyAlias = "me.mallows.komado.pair.${UUID.randomUUID()}")
        val secondHost = host.copy(id = UUID.randomUUID().toString(), address = "other.local", pairing = secondPairing)
        assertFalse(store.add(secondHost))
        val saved = store.load().single()
        assertEquals(paired, saved.pairing)
        assertTrue(store.remove(saved))
        assertTrue(store.load().isEmpty())
    }

    @Test fun replacesOnlyTheExpectedRegistration() {
        val paired = Pairing(UUID.randomUUID().toString(), "AB".repeat(32),
            "me.mallows.komado.pair.${UUID.randomUUID()}")
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing = paired)
        val replacement = host.copy(address = "new-mac.local", pairing = paired.copy(
            deviceID = UUID.randomUUID().toString(), keyAlias = "me.mallows.komado.pair.${UUID.randomUUID()}"))
        assertTrue(store.add(host))
        val other = Host(UUID.randomUUID().toString(), "Other Mac", "other.local", pairing = paired.copy(
            fingerprint = "CD".repeat(32), deviceID = UUID.randomUUID().toString(), keyAlias = "me.mallows.komado.pair.${UUID.randomUUID()}"))
        assertTrue(store.add(other))
        assertFalse(store.stageRegistration(other.copy(pairing = replacement.pairing), other))
        assertTrue(store.recordConnection(host, HostEndpoint("last-mac.local", host.port), 1_700_000_000_000))
        assertFalse(store.stageRegistration(replacement.copy(id = UUID.randomUUID().toString()), host))
        assertTrue(store.stageRegistration(replacement, host))
        val reopened = HostStore(context, preferenceName)
        assertEquals(replacement, reopened.snapshot().pending)
        assertEquals(host.pairing, reopened.load().first().pairing)
        assertFalse(reopened.remove(host))
        assertFalse(reopened.finishRegistration(host, accepted = true))
        assertTrue(reopened.finishRegistration(replacement, accepted = false))
        assertEquals(host.pairing, reopened.load().first().pairing)
        assertTrue(store.stageRegistration(replacement, host))
        assertTrue(reopened.finishRegistration(replacement, accepted = true))
        assertFalse(store.stageRegistration(replacement.copy(address = "stale.local"), host))
        assertEquals(listOf(replacement, other), store.load())
        assertTrue(store.remove(replacement))
        assertFalse(store.stageRegistration(host, replacement))
        assertEquals(listOf(other), store.load())
    }

    @Test fun rejectsCorruptedPairingMetadataWithoutOverwritingIt() {
        val preferences = context.getSharedPreferences(preferenceName, android.content.Context.MODE_PRIVATE)
        val broken = """[{"id":"${UUID.randomUUID()}","name":"Mac","address":"mac.local","port":48365,"pairing":{"deviceID":"bad","fingerprint":"AB","keyAlias":"other"}}]"""
        assertTrue(preferences.edit().putString("entries", broken).commit())
        assertTrue(store.snapshot().hasInvalidEntries)
        assertTrue(store.load().isEmpty())
        assertEquals(broken, preferences.getString("entries", null))
    }

    @Test fun retriesOnlyAbandonedKeysAndDefersDeletionWhileRegistrationsAreUnreadable() {
        val preferences = context.getSharedPreferences(preferenceName, android.content.Context.MODE_PRIVATE)
        val alias = store.reserveSigningKey()
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing =
            Pairing(UUID.randomUUID().toString(), "AB".repeat(32), alias))
        val key = DeviceSigningKey(alias)
        val abandoned = DeviceSigningKey(store.reserveSigningKey())
        try {
            key.getOrCreatePublicKeyDER()
            abandoned.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            val entries = preferences.getString("entries", null)
            assertTrue(preferences.edit().putString("entries", "[").commit())
            assertFalse(store.deleteUnusedKeys())
            assertTrue(abandoned.signChallenge(ByteArray(32)).isNotEmpty())
            assertTrue(preferences.edit().putString("entries", entries).commit())
            val reopened = HostStore(context, preferenceName)
            assertTrue(reopened.deleteUnusedKeys())
            assertTrue(runCatching { abandoned.signChallenge(ByteArray(32)) }.isFailure)
            assertTrue(key.signChallenge(ByteArray(32)).isNotEmpty())
            assertTrue(reopened.remove(host))
            assertTrue(store.deleteUnusedKeys())
            assertTrue(runCatching { key.signChallenge(ByteArray(32)) }.isFailure)
        } finally {
            key.delete()
            abandoned.delete()
        }
    }

    @Test fun quarantinesOnlyBrokenEntriesUntilExplicitRemoval() {
        val preferences = context.getSharedPreferences(preferenceName, android.content.Context.MODE_PRIVATE)
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing =
            Pairing(UUID.randomUUID().toString(), "AB".repeat(32), "me.mallows.komado.pair.${UUID.randomUUID()}"))
        assertTrue(store.add(host))
        val mixed = requireNotNull(preferences.getString("entries", null)).dropLast(1) + """,{"name":"Broken"}]"""
        assertTrue(preferences.edit().putString("entries", mixed).commit())
        assertEquals(listOf(host), store.load())
        assertTrue(store.recordConnection(host, host.endpoint, 1))
        assertTrue(store.snapshot().hasInvalidEntries)
        assertFalse(store.removeInvalidEntries(damagedFile = true))
        assertTrue(store.removeInvalidEntries(damagedFile = false))
        assertEquals(host.copy(lastConnectedAt = 1), store.load().single())
        assertFalse(store.snapshot().hasInvalidEntries)
        assertTrue(preferences.edit().putString("entries", "[").commit())
        assertTrue(store.snapshot().damagedFile)
        assertFalse(store.add(host))
        assertFalse(store.removeInvalidEntries(damagedFile = false))
        assertEquals("[", preferences.getString("entries", null))
        assertTrue(store.removeInvalidEntries(damagedFile = true))
        assertTrue(store.add(host))
    }

    @Test fun rejectsMissingPortWithoutOverwritingData() {
        val preferences = context.getSharedPreferences(preferenceName, android.content.Context.MODE_PRIVATE)
        val broken = """[{"id":"${UUID.randomUUID()}","name":"Mac","address":"mac.local"}]"""
        assertTrue(preferences.edit().putString("entries", broken).commit())
        assertTrue(store.snapshot().hasInvalidEntries)
        assertTrue(store.load().isEmpty())
        assertEquals(broken, preferences.getString("entries", null))
    }

    @Test fun recordsAuthenticatedConnectionWithoutResurrectingRemovedHosts() {
        val pairing = Pairing(UUID.randomUUID().toString(), "AB".repeat(32),
            "me.mallows.komado.pair.${UUID.randomUUID()}")
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing = pairing)
        assertTrue(store.add(host))
        val discovered = HostEndpoint("fd00::1", host.port + 1)
        assertFalse(store.recordConnection(host, discovered, 0))
        assertFalse(store.recordConnection(host, discovered.copy(port = 0), 1_700_000_000_000))
        assertTrue(store.recordConnection(host, discovered, 1_700_000_000_000))
        val connected = store.load().single()
        assertEquals(1_700_000_000_000L, connected.lastConnectedAt)
        assertEquals(host.endpoint, connected.endpoint)
        assertEquals(discovered, connected.lastConnectedEndpoint)
        assertTrue(store.recordConnection(host, host.endpoint, 1_700_000_000_001))
        assertEquals(null, store.load().single().lastConnectedEndpoint)
        assertFalse(store.remove(host.copy(port = host.port + 1)))
        assertTrue(store.remove(host))
        assertFalse(store.recordConnection(host, discovered, 1_700_000_000_002))
        assertTrue(store.load().isEmpty())
    }

    @Test fun rejectsMalformedConnectionHistoryWithoutOverwritingIt() {
        val preferences = context.getSharedPreferences(preferenceName, android.content.Context.MODE_PRIVATE)
        val id = UUID.randomUUID()
        val deviceID = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        for (value in listOf("\"yesterday\"", "0", "1.5", "253402300800000")) {
            val broken = """[{"id":"$id","name":"Mac","address":"mac.local","port":48365,"pairing":{"deviceID":"$deviceID","fingerprint":"${"AB".repeat(32)}","keyAlias":"$alias"},"lastConnectedAt":$value}]"""
            assertTrue(preferences.edit().putString("entries", broken).commit())
            assertTrue(store.snapshot().hasInvalidEntries)
            assertTrue(store.load().isEmpty())
            assertEquals(broken, preferences.getString("entries", null))
        }
        val unpaired = """[{"id":"$id","name":"Mac","address":"mac.local","port":48365,"lastConnectedAt":1}]"""
        assertTrue(preferences.edit().putString("entries", unpaired).commit())
        assertTrue(store.snapshot().hasInvalidEntries)
        assertTrue(store.load().isEmpty())
        assertEquals(unpaired, preferences.getString("entries", null))
    }
}
