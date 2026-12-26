package me.mallows.komado

import android.graphics.BitmapFactory
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.detector.MultiDetector
import com.google.zxing.qrcode.decoder.Decoder
import java.io.InputStream
import java.nio.ByteBuffer

internal object PairingQrDecoder {
    private fun fits(width: Int, height: Int) =
        width in 1..4096 && height in 1..4096 && width.toLong() * height <= 4_194_304

    fun decodePhoto(open: () -> InputStream?): String? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, options) }
        val width = options.outWidth
        val height = options.outHeight
        if (width <= 0 || height <= 0) return null
        // 写真全体を原寸で展開せず、カメラと同じ画素数の上限に収める。
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (!fits((width - 1) / options.inSampleSize + 1, (height - 1) / options.inSampleSize + 1)) {
            options.inSampleSize *= 2
        }
        val bitmap = open()?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        try {
            if (!fits(bitmap.width, bitmap.height)) return null
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return decode(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))
        } finally {
            bitmap.recycle()
        }
    }

    fun decode(width: Int, height: Int, rowStride: Int, pixelStride: Int, data: ByteBuffer,
               left: Int = 0, top: Int = 0): String? {
        if (!fits(width, height) ||
            rowStride <= 0 || pixelStride <= 0 || left < 0 || top < 0 || (left.toLong() + width - 1) * pixelStride >= rowStride) return null
        val source = data.slice()
        val last = (top.toLong() + height - 1) * rowStride + (left.toLong() + width - 1) * pixelStride
        if (last < 0 || last >= source.limit()) return null
        val luminance = ByteArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            luminance[y * width + x] = source.get((top + y) * rowStride + (left + x) * pixelStride)
        }
        return decode(PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false))
    }

    private fun decode(image: LuminanceSource): String? {
        return try {
            val hints = mapOf(DecodeHintType.CHARACTER_SET to "UTF-8")
            // 読み取れなかった候補も含めて数え、複数のQRコードから接続先を選ばない。
            val code = MultiDetector(HybridBinarizer(image).blackMatrix).detectMulti(hints).singleOrNull() ?: return null
            Decoder().decode(code.bits, hints).text.takeIf { it.length <= 1024 }
        } catch (_: Exception) { null }
    }
}
