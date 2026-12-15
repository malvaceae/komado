package me.mallows.komado

import android.content.Context
import android.content.SharedPreferences
import me.mallows.komado.security.DeviceSigningKey

internal class HostStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("hosts", Context.MODE_PRIVATE))

    fun snapshot() = synchronized(lock) { HostRecords.decode(storedEntries()) }
    fun stageRegistration(host: Host, replacing: Host?) = update { it.stageRegistration(host, replacing) }
    fun finishRegistration(host: Host, accepted: Boolean) = update { it.finishRegistration(host, accepted) }
    fun recordConnection(expected: Host, endpoint: HostEndpoint, at: Long) = update { it.recordConnection(expected, endpoint, at) }
    fun remove(expected: Host) = update { it.remove(expected) }
    fun removeInvalidEntries(damagedFile: Boolean) = update { it.removeInvalidEntries(damagedFile) }

    private fun storedEntries(): String = when (val value = preferences.all[ENTRIES]) {
        null -> "[]"
        is String -> value
        else -> ""
    }

    private fun pendingKeys() = (preferences.all[UNUSED_KEYS] as? Set<*>)?.filterIsInstance<String>().orEmpty().toSet()

    private inline fun update(change: (HostRecords) -> HostRecords?): Boolean = synchronized(lock) {
        val previous = storedEntries()
        val current = HostRecords.decode(previous)
        val next = change(current) ?: return false
        val before = pendingKeys()
        val unused = (before + current.signingKeys) - next.signingKeys
        save(before, unused, previous, next.encode())
    }

    private fun save(previousKeys: Set<String>, keys: Set<String>, previousEntries: String? = null, entries: String? = null): Boolean {
        fun commit(pending: Set<String>, records: String?): Boolean {
            val editor = preferences.edit()
            editor.putStringSet(UNUSED_KEYS, pending)
            if (records != null) editor.putString(ENTRIES, records)
            return editor.commit()
        }
        if (commit(keys, entries)) return true
        // commitが失敗してもメモリ上の値は変わるため、登録と削除予定を一緒に戻す。
        commit(previousKeys, previousEntries)
        return false
    }

    fun reserveSigningKey(): String = synchronized(lock) {
        val alias = Pairing.newKeyAlias()
        val pending = pendingKeys()
        check(save(pending, pending + alias))
        alias
    }

    fun deleteUnusedKeys(): Boolean = synchronized(lock) {
        val pending = pendingKeys()
        if (pending.isEmpty()) return true
        val current = snapshot()
        if (current.hasInvalidEntries) return false
        val failed = (pending - current.signingKeys).filterTo(mutableSetOf()) { alias ->
            Pairing.validAlias(alias) && runCatching { DeviceSigningKey(alias).delete() }.isFailure
        }
        save(pending, failed) && failed.isEmpty()
    }

    private companion object {
        val lock = Any()
        const val ENTRIES = "entries"
        const val UNUSED_KEYS = "unusedSigningKeys"
    }
}
