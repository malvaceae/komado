package me.mallows.komado

import android.content.Context
import androidx.core.content.edit
import me.mallows.komado.security.DeviceSigningKey

internal class HostStore(context: Context, preferenceName: String = "hosts") {
    private val preferences = context.applicationContext.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)

    fun load() = snapshot().hosts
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
        if (preferences.edit().putString(ENTRIES, next.encode()).putStringSet(UNUSED_KEYS, unused).commit()) return true
        // commitが失敗してもメモリ上の値は変わるため、登録と削除予定を一緒に戻す。
        preferences.edit(commit = true) {
            putString(ENTRIES, previous)
            putStringSet(UNUSED_KEYS, before)
        }
        false
    }

    fun reserveSigningKey(): String = synchronized(lock) {
        val alias = Pairing.newKeyAlias()
        check(preferences.edit().putStringSet(UNUSED_KEYS, pendingKeys() + alias).commit())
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
        preferences.edit().putStringSet(UNUSED_KEYS, failed).commit() && failed.isEmpty()
    }

    private companion object {
        val lock = Any()
        const val ENTRIES = "entries"
        const val UNUSED_KEYS = "unusedSigningKeys"
    }
}
