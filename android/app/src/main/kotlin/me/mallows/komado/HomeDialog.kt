package me.mallows.komado

import android.os.Bundle

internal sealed interface HomeDialog {
    data class RemoveInvalid(val damagedFile: Boolean) : HomeDialog
    data class Discard(val host: Host) : HomeDialog
    data class Details(val host: Host) : HomeDialog
    data class Delete(val host: Host) : HomeDialog

    fun save() = Bundle().apply {
        val host = when (val dialog = this@HomeDialog) {
            is RemoveInvalid -> {
                putBoolean("damagedFile", dialog.damagedFile)
                return@apply
            }
            is Discard -> {
                putBoolean("pending", true)
                dialog.host
            }
            is Details -> {
                putBoolean("details", true)
                dialog.host
            }
            is Delete -> dialog.host
        }
        putString("host", host.id)
        putString("device", host.pairing.deviceID)
    }

    companion object {
        fun restore(state: Bundle?, records: HostRecords?): HomeDialog? {
            if (state == null || records == null) return null
            if (state.containsKey("damagedFile")) {
                val damaged = state.getBoolean("damagedFile")
                return if (records.hasInvalidEntries && records.damagedFile == damaged) RemoveInvalid(damaged) else null
            }
            val id = state.getString("host") ?: return null
            val device = state.getString("device")
            fun matches(host: Host) = host.id == id && host.pairing.deviceID == device
            if (state.getBoolean("pending")) return records.pending?.takeIf(::matches)?.let(::Discard)
            val selected = records.hosts.firstOrNull(::matches) ?: return null
            if (state.getBoolean("details")) return Details(selected)
            return if (records.pending?.id == id) null else Delete(selected)
        }
    }
}
