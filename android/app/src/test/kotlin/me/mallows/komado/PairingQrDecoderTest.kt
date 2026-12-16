package me.mallows.komado

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.imageio.ImageIO

class PairingQrDecoderTest {
    @Test fun decodesMacQrWithALongName() {
        val bitmap = ImageIO.read(requireNotNull(javaClass.getResource("/mac-long-name-qr.png")))
        val width = bitmap.width
        val height = bitmap.height
        val luminance = ByteArray(width * height) { bitmap.getRGB(it % width, it / width).toByte() }
        fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02X".format(it) }

        val invitation = """["1","pairing","${"あ".repeat(85)}","192.0.2.1","48366","${digest("406")}","${digest("407")}"]"""
        assertEquals(invitation, PairingQrDecoder.decode(width, height, width, 1, ByteBuffer.wrap(luminance)))
    }

    @Test fun onlyReadsTheVisibleSquareAndRejectsTwoDifferentMacsInsideIt() {
        val first = """["1","pairing","Mac A","192.0.2.1","48365","${"A".repeat(64)}","${"B".repeat(64)}"]"""
        val second = first.replace("Mac A", "Mac B").replace("A".repeat(64), "C".repeat(64))
        val stride = 864
        val bytes = ByteArray(stride * 840) { 0xff.toByte() }
        for ((index, invitation) in listOf(first, second).withIndex()) {
            val text = String(invitation.toByteArray(), Charsets.ISO_8859_1)
            val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 400, 400)
            for (y in 0 until 400) for (x in 0 until 400) {
                if (code[x, y]) bytes[(y + 220) * stride + x + index * 440] = 0
            }
        }
        val data = ByteBuffer.wrap(bytes)
        assertEquals(first, PairingQrDecoder.decode(400, 400, stride, 1, data, 0, 220))
        assertEquals(second, PairingQrDecoder.decode(400, 400, stride, 1, data, 440, 220))
        assertNull(PairingQrDecoder.decode(840, 840, stride, 1, data))
        assertNull(PairingQrDecoder.decode(400, 400, stride, 1, data, 465, 220))
        assertNull(PairingQrDecoder.decode(400, 400, stride, 1, data, 0, 441))

        for (y in 120 until 280) for (x in 120 until 280) {
            bytes[(y + 220) * stride + x + 440] = 0xff.toByte()
        }
        assertNull(PairingQrDecoder.decode(400, 400, stride, 1, data, 440, 220))
        assertNull(PairingQrDecoder.decode(840, 840, stride, 1, data))
    }

    @Test fun decodesPaddedLuminanceAndRejectsInvalidInput() {
        val invitation = """["1","pairing","テストMac","192.0.2.1","48365","${"A".repeat(64)}","${"B".repeat(64)}"]"""
        // MacのQRコードはECIを付けずにUTF-8で日本語を格納する。
        val text = String(invitation.toByteArray(), Charsets.ISO_8859_1)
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
