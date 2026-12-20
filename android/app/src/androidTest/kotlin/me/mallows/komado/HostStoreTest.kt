package me.mallows.komado

import android.content.Context
import android.content.SharedPreferences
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
    private val preferences = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
    private val store = HostStore(preferences)

    @After fun cleanup() { context.deleteSharedPreferences(preferenceName) }

    @Test fun failedWritesKeepTheRegistrationAndTheCleanupQueueTogether() {
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing = Pairing(
            UUID.randomUUID().toString(), "AB".repeat(32), store.reserveSigningKey()))
        assertTrue(store.add(host))
        val reserved = store.reserveSigningKey()
        val failing = HostStore(object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        editor.commit()
                        return false
                    }
                }
            }
        })
        assertFalse(failing.remove(host))
        assertEquals(listOf(host), store.snapshot().hosts)
        assertEquals(setOf(reserved), preferences.getStringSet("unusedSigningKeys", null))
        assertTrue(runCatching { failing.reserveSigningKey() }.isFailure)
        assertEquals(setOf(reserved), preferences.getStringSet("unusedSigningKeys", null))
        assertFalse(failing.deleteUnusedKeys())
        assertEquals(setOf(reserved), preferences.getStringSet("unusedSigningKeys", null))
        assertTrue(store.deleteUnusedKeys())
        assertEquals(emptySet<String>(), preferences.getStringSet("unusedSigningKeys", null))
    }

    @Test fun onlyRestoresRemovalOfTheSameRegistrationAndDamageType() {
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing = Pairing(
            UUID.randomUUID().toString(), "AB".repeat(32), Pairing.newKeyAlias()))
        val confirmation = HomeDialog.Delete(host)
        val discard = HomeDialog.Discard(host)
        assertTrue(store.stageRegistration(host, null))
        assertEquals(discard, HomeDialog.restore(discard.save(), store.snapshot()))
        assertTrue(store.finishRegistration(host, true))
        assertEquals(null, HomeDialog.restore(discard.save(), store.snapshot()))
        assertEquals(confirmation, HomeDialog.restore(confirmation.save(), store.snapshot()))
        val replacement = host.copy(pairing = Pairing(UUID.randomUUID().toString(), "CD".repeat(32), Pairing.newKeyAlias()))
        assertTrue(store.stageRegistration(replacement, host))
        assertEquals(null, HomeDialog.restore(confirmation.save(), store.snapshot()))
        val details = HomeDialog.Details(host)
        assertEquals(details, HomeDialog.restore(details.save(), store.snapshot()))
        assertTrue(store.finishRegistration(replacement, true))
        assertEquals(null, HomeDialog.restore(confirmation.save(), store.snapshot()))
        assertEquals(null, HomeDialog.restore(details.save(), store.snapshot()))
        val invalid = HomeDialog.RemoveInvalid(false)
        val damaged = HomeDialog.RemoveInvalid(true)
        assertEquals(invalid, HomeDialog.restore(invalid.save(), HostRecords.decode("[{}]")))
        assertEquals(damaged, HomeDialog.restore(damaged.save(), HostRecords.decode("[")))
        assertEquals(null, HomeDialog.restore(invalid.save(), HostRecords.decode("[")))
        assertEquals(null, HomeDialog.restore(damaged.save(), store.snapshot()))
    }

    @Test fun addsOnlyPairedHostsAndRejectsDuplicates() {
        val paired = Pairing(UUID.randomUUID().toString(), "AB".repeat(32),
            "me.mallows.komado.pair.${UUID.randomUUID()}")
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing = paired)
        assertTrue(store.add(host))
        assertFalse(store.add(host))
        val secondPairing = paired.copy(deviceID = UUID.randomUUID().toString(), keyAlias = "me.mallows.komado.pair.${UUID.randomUUID()}")
        val secondHost = host.copy(id = UUID.randomUUID().toString(), address = "other.local", pairing = secondPairing)
        assertFalse(store.add(secondHost))
        val saved = store.snapshot().hosts.single()
        assertEquals(paired, saved.pairing)
        assertTrue(store.remove(saved))
        assertTrue(store.snapshot().hosts.isEmpty())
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
        val reopened = HostStore(preferences)
        assertEquals(replacement, reopened.snapshot().pending)
        assertEquals(host.pairing, reopened.snapshot().hosts.first().pairing)
        assertFalse(reopened.remove(host))
        assertFalse(reopened.finishRegistration(host, accepted = true))
        assertTrue(reopened.finishRegistration(replacement, accepted = false))
        assertEquals(host.pairing, reopened.snapshot().hosts.first().pairing)
        assertTrue(store.stageRegistration(replacement, host))
        assertTrue(reopened.finishRegistration(replacement, accepted = true))
        assertFalse(store.stageRegistration(replacement.copy(address = "stale.local"), host))
        assertEquals(listOf(replacement, other), store.snapshot().hosts)
        assertTrue(store.remove(replacement))
        assertFalse(store.stageRegistration(host, replacement))
        assertEquals(listOf(other), store.snapshot().hosts)
    }

    @Test fun recoversEntriesAndKeyListWithUnexpectedPreferenceTypes() {
        assertTrue(preferences.edit().putBoolean("entries", true).putString("unusedSigningKeys", "bad").commit())
        assertTrue(store.snapshot().damagedFile)
        assertFalse(store.removeInvalidEntries(damagedFile = false))
        assertTrue(preferences.getBoolean("entries", false))
        assertTrue(store.removeInvalidEntries(damagedFile = true))
        val alias = store.reserveSigningKey()
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local",
            pairing = Pairing(UUID.randomUUID().toString(), "AB".repeat(32), alias))
        assertTrue(store.add(host))
        assertEquals(listOf(host), store.snapshot().hosts)
        assertTrue(store.deleteUnusedKeys())
    }

    @Test fun retriesOnlyAbandonedKeysAndDefersDeletionWhileRegistrationsAreUnreadable() {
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
            val reopened = HostStore(preferences)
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
        val host = Host(UUID.randomUUID().toString(), "Mac", "mac.local", pairing =
            Pairing(UUID.randomUUID().toString(), "AB".repeat(32), "me.mallows.komado.pair.${UUID.randomUUID()}"))
        assertTrue(store.add(host))
        val mixed = requireNotNull(preferences.getString("entries", null)).dropLast(1) + """,{"name":"Broken"}]"""
        assertTrue(preferences.edit().putString("entries", mixed).commit())
        assertEquals(listOf(host), store.snapshot().hosts)
        assertTrue(store.recordConnection(host, host.endpoint, 1))
        assertTrue(store.snapshot().hasInvalidEntries)
        assertFalse(store.removeInvalidEntries(damagedFile = true))
        assertTrue(store.removeInvalidEntries(damagedFile = false))
        assertEquals(host.copy(lastConnectedAt = 1), store.snapshot().hosts.single())
        assertFalse(store.snapshot().hasInvalidEntries)
        assertTrue(preferences.edit().putString("entries", "[").commit())
        assertTrue(store.snapshot().damagedFile)
        assertFalse(store.add(host))
        assertFalse(store.removeInvalidEntries(damagedFile = false))
        assertEquals("[", preferences.getString("entries", null))
        assertTrue(store.removeInvalidEntries(damagedFile = true))
        assertTrue(store.add(host))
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
        val connected = store.snapshot().hosts.single()
        assertEquals(1_700_000_000_000L, connected.lastConnectedAt)
        assertEquals(host.endpoint, connected.endpoint)
        assertEquals(discovered, connected.lastConnectedEndpoint)
        assertTrue(store.recordConnection(host, host.endpoint, 1_700_000_000_001))
        assertEquals(null, store.snapshot().hosts.single().lastConnectedEndpoint)
        assertFalse(store.remove(host.copy(port = host.port + 1)))
        assertTrue(store.remove(host))
        assertFalse(store.recordConnection(host, discovered, 1_700_000_000_002))
        assertTrue(store.snapshot().hosts.isEmpty())
    }
}
