package me.mallows.komado

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.MediaStore
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import me.mallows.komado.protocol.PairingInvitationCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class PairingPhotoTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val invitation = """["1","pairing","テストMac","192.0.2.1","48365","${"A".repeat(64)}","${"B".repeat(64)}"]"""

    private fun photo(vararg texts: String, width: Int = 1200): ByteArray {
        val bitmap = Bitmap.createBitmap(width, 600, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            texts.forEachIndexed { index, text ->
                val bytes = String(text.toByteArray(), Charsets.ISO_8859_1)
                val matrix = QRCodeWriter().encode(bytes, BarcodeFormat.QR_CODE, 560, 560)
                val pixels = IntArray(560 * 560) { if (matrix[it % 560, it / 560]) Color.BLACK else Color.WHITE }
                bitmap.setPixels(pixels, 0, 560, (width - 600 * texts.size) / 2 + index * 600 + 20, 20, 560, 560)
            }
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            return output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun readsLargePhotoAndRejectsMissingOrAmbiguousCodes() {
        val large = photo(invitation, width = 5000)
        assertTrue(PairingQrDecoder.decodePhoto { large.inputStream() } == invitation)
        val two = photo(invitation, invitation.replace("テストMac", "Mac B"))
        assertNull(PairingQrDecoder.decodePhoto { two.inputStream() })
        val empty = photo()
        assertNull(PairingQrDecoder.decodePhoto { empty.inputStream() })
        assertNull(PairingQrDecoder.decodePhoto { byteArrayOf(1, 2, 3).inputStream() })
        assertNull(PairingQrDecoder.decodePhoto { null })
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun canCancelPhotoSelectionAndRetryWithAValidInvitation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${UUID.randomUUID()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        val cancelled = AtomicBoolean()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.type != "image/*") return null
                if (cancelled.compareAndSet(false, true)) {
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        try {
            instrumentation.addMonitor(monitor)
            ActivityScenario.launchActivityForResult(PairingScannerActivity::class.java).use { scenario ->
                val choose = compose.onNodeWithText(context.getString(R.string.scan_from_photo))
                choose.performClick()
                compose.waitUntil(5_000) {
                    cancelled.get() && compose.onAllNodes(hasText(context.getString(R.string.scan_from_photo))).fetchSemanticsNodes().isNotEmpty()
                }
                assertNull(ScannedPairing.take())
                requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(photo("not an invitation")) }
                choose.performClick()
                val error = hasText(context.getString(R.string.photo_unreadable))
                compose.waitUntil(5_000) { compose.onAllNodes(error).fetchSemanticsNodes().isNotEmpty() }
                assertNull(ScannedPairing.take())
                requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(photo(invitation)) }
                choose.performClick()
                compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
                assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
                assertTrue(ScannedPairing.take() == PairingInvitationCodec.decode(invitation.toByteArray()))
                assertNull(ScannedPairing.take())
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            resolver.delete(uri, null, null)
            ScannedPairing.clear()
        }
    }
}
