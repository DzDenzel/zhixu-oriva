package com.oriva.feature.settings

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.ByteArrayOutputStream

internal object ConnectionQr {
    fun decodeFromUri(context: Context, uri: Uri): String {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(8_192)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                require(output.size() + count <= 8 * 1024 * 1024)
                output.write(chunk, 0, count)
            }
            output.toByteArray()
        } ?: error("图片不可用")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        require(options.outWidth > 0 && options.outHeight > 0)
        var sample = 1
        while (options.outWidth / sample > 2_048 || options.outHeight / sample > 2_048) sample *= 2
        options.inJustDecodeBounds = false
        options.inSampleSize = sample
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        return try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            decode(bitmap.width, bitmap.height, pixels)
        } finally {
            bitmap.recycle()
        }
    }

    fun decode(width: Int, height: Int, pixels: IntArray): String = try {
        require(width in 1..2_048 && height in 1..2_048 && pixels.size == width * height)
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, height, pixels)))
        QRCodeReader().decode(bitmap, mapOf(DecodeHintType.CHARACTER_SET to "UTF-8")).text.also { require(it.length <= 16_384) }
    } catch (_: Exception) { throw IllegalArgumentException("未识别到连接二维码，请选择清晰的二维码图片") }

    fun decodeYuvOrNull(width: Int, height: Int, yPlane: ByteArray): String? = runCatching {
        if (width !in 1..4_096 || height !in 1..4_096 || yPlane.size < width * height) return@runCatching null
        val source = PlanarYUVLuminanceSource(yPlane, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        QRCodeReader().decode(bitmap, mapOf(DecodeHintType.CHARACTER_SET to "UTF-8")).text
            .takeIf { it.length <= 16_384 }
    }.getOrNull()
}
