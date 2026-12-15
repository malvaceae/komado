package me.mallows.komado

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

internal object PairingQrDecoder {
    fun decode(width: Int, height: Int, rowStride: Int, pixelStride: Int, data: ByteBuffer,
               left: Int = 0, top: Int = 0): String? {
        if (width !in 1..4096 || height !in 1..4096 || width.toLong() * height > 4_194_304 ||
            rowStride <= 0 || pixelStride <= 0 || left < 0 || top < 0 || (left.toLong() + width - 1) * pixelStride >= rowStride) return null
        val source = data.slice()
        val last = (top.toLong() + height - 1) * rowStride + (left.toLong() + width - 1) * pixelStride
        if (last < 0 || last >= source.limit()) return null
        return try {
            val luminance = ByteArray(width * height)
            for (y in 0 until height) for (x in 0 until width) {
                luminance[y * width + x] = source.get((top + y) * rowStride + (left + x) * pixelStride)
            }
            val image = PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(image))
            val hints = mapOf(DecodeHintType.CHARACTER_SET to "UTF-8")
            val codes = try {
                QRCodeMultiReader().decodeMultiple(bitmap, hints)
            } catch (_: ReaderException) {
                arrayOf(QRCodeReader().decode(bitmap, hints))
            }
            codes.map { it.text }.distinct().singleOrNull()?.takeIf { it.length <= 1024 }
        } catch (_: Exception) { null }
    }
}
