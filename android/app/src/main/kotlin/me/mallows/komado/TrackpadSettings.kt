package me.mallows.komado

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

internal class TrackpadSettings(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("trackpad_settings", Context.MODE_PRIVATE))

    data class Values(val cursor: Int, val scroll: Int) {
        companion object {
            val STANDARD = Values(100, 100)
        }
    }

    fun load(): Values = Values(read("cursor", Values.STANDARD.cursor), read("scroll", Values.STANDARD.scroll))

    private fun read(key: String, standard: Int) = runCatching { preferences.getInt(key, standard) }.getOrDefault(standard).coerceIn(50, 200)

    fun save(values: Values) {
        require(values.cursor in 50..200 && values.scroll in 50..200)
        preferences.edit {
            putInt("cursor", values.cursor)
            putInt("scroll", values.scroll)
        }
    }
}
