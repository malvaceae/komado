package me.mallows.komado

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import me.mallows.komado.protocol.PairingInvitation
import me.mallows.komado.protocol.PairingInvitationCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class PairingQrDecoderTest {
    @Test fun decodesMacQrWithALongName() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val bitmap = assets.open("mac-long-name-qr.png").use { BitmapFactory.decodeStream(it) }
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()
        val luminance = ByteArray(pixels.size) { pixels[it].toByte() }
        fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02X".format(it) }

        val invitation = PairingInvitation("あ".repeat(85), "192.0.2.1", 48366, digest("406"), digest("407"))
        assertEquals(invitation, PairingQrDecoder.decode(width, height, width, 1, ByteBuffer.wrap(luminance)))
    }

    @Test fun decodesPaddedLuminanceAndRejectsInvalidInput() {
        val invitation = PairingInvitation("テストMac", "192.0.2.1", 48365, "A".repeat(64), "B".repeat(64))
        // MacのQRコードはECIを付けずにUTF-8で日本語を格納する。
        val text = String(PairingInvitationCodec.encode(invitation), Charsets.ISO_8859_1)
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 400, 400)
        val rowStride = 820
        val bytes = ByteArray(rowStride * 400) { 0xff.toByte() }
        for (y in 0 until 400) for (x in 0 until 400) bytes[y * rowStride + x * 2] = if (matrix[x, y]) 0 else 0xff.toByte()
        assertEquals(invitation, PairingQrDecoder.decode(400, 400, rowStride, 2, ByteBuffer.wrap(bytes)))
        assertNull(PairingQrDecoder.decode(400, 400, rowStride, 2, ByteBuffer.wrap(bytes, 0, 10)))
        assertNull(PairingQrDecoder.decode(4096, 4096, 4096, 1, ByteBuffer.wrap(bytes)))
        assertNull(PairingQrDecoder.decode(1, 1, -1, 1, ByteBuffer.wrap(bytes)))
    }
}
