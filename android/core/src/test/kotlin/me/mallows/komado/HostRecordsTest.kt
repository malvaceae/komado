package me.mallows.komado

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostRecordsTest {
    private fun host(fingerprint: String = "AB") = Host(UUID.randomUUID().toString(), "Mac", "mac.local",
        pairing = Pairing(UUID.randomUUID().toString(), fingerprint.repeat(32), Pairing.newKeyAlias()))

    private val empty = HostRecords.decode("[]")
    private val original = host()
    private val replacing = host().copy(id = original.id)
    private val saved = empty.stageRegistration(original, null)!!.finishRegistration(original, true)!!
    private val row = saved.encode().removeSurrounding("[", "]")

    @Test fun malformedPendingMarkerCannotHideAReplacementAcrossRestarts() {
        for (bad in listOf("""{"pending":true}""", row.dropLast(1) + ""","pending":false}""",
            row.dropLast(1) + ""","pending":"true"}""", "null", "[]")) {
            val mixed = HostRecords.decode("[$row,$bad]")
            assertTrue(mixed.hasInvalidEntries)
            assertEquals(listOf(original), mixed.hosts)
            assertNull(mixed.pending)
            val staged = assertNotNull(mixed.stageRegistration(replacing, original))
            val reopened = HostRecords.decode(staged.encode())
            assertEquals(replacing, reopened.pending)
            assertEquals(setOf(original.pairing.keyAlias, replacing.pairing.keyAlias), reopened.signingKeys)
            val accepted = assertNotNull(reopened.finishRegistration(replacing, true))
            assertEquals(listOf(replacing), HostRecords.decode(accepted.encode()).hosts)
            assertTrue(accepted.hasInvalidEntries)
            val cleaned = assertNotNull(accepted.removeInvalidEntries(damagedFile = false))
            assertEquals(setOf(replacing.pairing.keyAlias), cleaned.signingKeys)
            assertFalse(cleaned.hasInvalidEntries)
        }
    }

    @Test fun invalidPendingKeyCannotBecomeValidByDeletingItsOwner() {
        val pending = row.dropLast(1) + ""","pending":true}"""
        val mixed = HostRecords.decode("[$row,$pending]")
        assertTrue(mixed.hasInvalidEntries)
        assertNull(mixed.pending)
        val removed = HostRecords.decode(mixed.remove(original)!!.encode())
        assertTrue(removed.hasInvalidEntries)
        assertNull(removed.pending)
        assertEquals(setOf(original.pairing.keyAlias), removed.signingKeys)
        assertTrue(removed.removeInvalidEntries(false)!!.signingKeys.isEmpty())
    }

    @Test fun multiplePendingRegistrationsAreIsolatedUntilExplicitDeletion() {
        val staged = saved.stageRegistration(replacing, original)!!
        val pending = staged.encode().removeSuffix("]").substringAfter("[$row,")
        val mixed = HostRecords.decode("[$row,$pending,$pending]")
        assertTrue(mixed.hasInvalidEntries)
        assertNull(mixed.pending)
        val another = host("CD")
        val reopened = HostRecords.decode(mixed.stageRegistration(another, null)!!.encode())
        assertEquals(another, reopened.pending)
        assertEquals(listOf(original), reopened.hosts)
        assertEquals(another, reopened.removeInvalidEntries(false)!!.pending)
        assertEquals(listOf(original), reopened.finishRegistration(another, false)!!.hosts)
    }

    @Test fun damagedFileIsNotOverwrittenUntilConfirmed() {
        for (bad in listOf("", "[", "null", "{}", "[] []", "[]junk", "[1,]", "[/*x*/]")) {
            val records = HostRecords.decode(bad)
            assertTrue(records.damagedFile, bad)
            assertNull(records.stageRegistration(original, null))
            assertNull(records.removeInvalidEntries(false))
            assertEquals("[]", records.removeInvalidEntries(true)!!.encode())
        }
    }

    @Test fun rejectsMalformedPairingAndConnectionHistory() {
        val broken = listOf(
            row.replace(original.pairing.deviceID, "bad"), row.replace(original.pairing.keyAlias, "other"),
            row.replace(original.pairing.fingerprint, "123"), row.replace("\"port\":48365,", ""),
            row.replace("48365", "\"48365\""), row.replace("48365", "4295015661"),
            row.dropLast(1) + ""","lastConnectedEndpoint":{"address":"other.local","port":42}}"""
        ) + listOf("\"1\"", "0", "1.5", "1e2", "null", "253402300800000").map {
            row.dropLast(1) + ""","lastConnectedAt":$it}"""
        }
        for (bad in broken) {
            val records = HostRecords.decode("[$bad]")
            assertTrue(records.hasInvalidEntries, bad)
            assertFalse(records.damagedFile, bad)
            assertTrue(records.hosts.isEmpty(), bad)
        }
    }

    @Test fun duplicatesCannotReplaceTheWrongHost() {
        val second = host("CD")
        val other = empty.stageRegistration(second, null)!!.finishRegistration(second, true)!!.encode().removeSurrounding("[", "]")
        for (duplicate in listOf(other.replace(second.id, original.id),
            other.replace(second.pairing.keyAlias, original.pairing.keyAlias),
            other.replace(second.pairing.fingerprint, original.pairing.fingerprint))) {
            val records = HostRecords.decode("[$row,$duplicate]")
            assertTrue(records.hasInvalidEntries)
            assertTrue(records.hosts.isEmpty())
        }
        val connected = saved.recordConnection(original, HostEndpoint("fd00::1", 80), 1000)!!
        val staged = connected.stageRegistration(replacing, original)!!
        assertNull(staged.remove(original))
        assertNull(staged.finishRegistration(original, true))
        val rejected = staged.finishRegistration(replacing, false)!!
        assertEquals(connected.hosts, rejected.hosts)
        assertEquals(setOf(original.pairing.keyAlias), rejected.signingKeys)
        val accepted = staged.finishRegistration(replacing, true)!!
        assertNull(accepted.remove(original))
        assertNull(accepted.recordConnection(original, original.endpoint, 1001))
        assertEquals(listOf(replacing), accepted.hosts)
    }
}
