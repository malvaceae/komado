package me.mallows.komado

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

internal class TrackpadSettings(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("trackpad_settings", Context.MODE_PRIVATE))

    data class Values(val cursor: Int, val scroll: Int)

    fun load(): Values = Values(runCatching { preferences.getInt("cursor", 100) }.getOrDefault(100).coerceIn(50, 200),
                               runCatching { preferences.getInt("scroll", 100) }.getOrDefault(100).coerceIn(50, 200))

    fun save(values: Values) {
        require(values.cursor in 50..200 && values.scroll in 50..200)
        preferences.edit {
            putInt("cursor", values.cursor)
            putInt("scroll", values.scroll)
        }
    }
}
