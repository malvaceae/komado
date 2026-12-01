package me.mallows.komado

import android.content.ClipData
import android.content.ClipDescription
import android.os.PersistableBundle
import me.mallows.komado.protocol.ClipboardCodec

internal object ClipboardContent {
    private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"
    private const val REMOTE = "android.content.extra.IS_REMOTE_DEVICE"

    fun text(clip: ClipData?): String? {
        if (clip == null || clip.itemCount != 1) return null
        val item = clip.getItemAt(0)
        if (item.uri != null || item.intent != null) return null
        val raw = item.text ?: return null
        if (raw.length !in 1..ClipboardCodec.MAX_TEXT_BYTES) return null
        val value = raw.toString()
        return value.takeIf(ClipboardCodec::validText)
    }

    fun automaticAllowed(description: ClipDescription?): Boolean {
        description ?: return false
        val extras = description.extras
        if (extras?.getBoolean(SENSITIVE) == true || extras?.getBoolean(REMOTE) == true) return false
        return !publicFlag(description, "isExcludedFromRemoteClipboard") && !publicFlag(description, "isRemoteClipboard")
    }

    // Androidのバージョンによって共有除外フラグを取得できるかが異なる。
    private fun publicFlag(description: ClipDescription, name: String): Boolean {
        val method = try { ClipDescription::class.java.getMethod(name) }
        catch (_: NoSuchMethodException) { return false }
        catch (_: Exception) { return true }
        return try { method.invoke(description) as? Boolean ?: true } catch (_: Exception) { true }
    }

    fun remote(text: String, label: String): ClipData? {
        if (!ClipboardCodec.validText(text)) return null
        return ClipData.newPlainText(label, text).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(SENSITIVE, true)
                putBoolean(REMOTE, true)
            }
        }
    }
}
