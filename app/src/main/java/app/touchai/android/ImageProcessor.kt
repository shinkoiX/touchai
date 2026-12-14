package app.touchai.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.graphics.scale
import app.touchai.core.openai.OpenAIImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

data class PreparedImage(val input: OpenAIImage, val preview: Bitmap)

object ImageProcessor {
    private const val WEBP_LOSSLESS_EFFORT = 75
    private const val WEBP_ORIGINAL_LOSSY_QUALITY = 92
    private const val MAX_LOSSLESS_BYTES = 6 * 1024 * 1024

    suspend fun decode(image: OpenAIImage, maxEdge: Int): Bitmap = withContext(Dispatchers.Default) {
        val bytes = Base64.getDecoder().decode(image.url.substringAfter(','))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > maxEdge) options.inSampleSize *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw IOException("The image cannot be decoded.")
    }

    suspend fun prepare(
        bitmap: Bitmap,
        crop: ImageCrop,
        quality: ImageQuality,
        preferLossless: Boolean = true,
    ): PreparedImage = withContext(Dispatchers.Default) {
        val area = crop.pixels(bitmap.width, bitmap.height)
        val isFullBitmap = area.x == 0 && area.y == 0 && area.width == bitmap.width && area.height == bitmap.height
        val cropped = if (isFullBitmap) bitmap else Bitmap.createBitmap(bitmap, area.x, area.y, area.width, area.height)
        val maximum = quality.maxEdge
        val resized = if (maximum != null && maxOf(cropped.width, cropped.height) > maximum) {
            val scale = maximum.toFloat() / maxOf(cropped.width, cropped.height)
            val scaled = cropped.scale(
                (cropped.width * scale).roundToInt().coerceAtLeast(1),
                (cropped.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
            if (cropped !== bitmap) cropped.recycle()
            scaled
        } else cropped
        val bytes = encodeWebp(resized, quality, preferLossless)
        PreparedImage(OpenAIImage("data:image/webp;base64,${Base64.getEncoder().encodeToString(bytes)}"), resized)
    }

    private fun encodeWebp(bitmap: Bitmap, quality: ImageQuality, preferLossless: Boolean): ByteArray {
        if (quality == ImageQuality.Original && preferLossless) {
            val losslessBytes = ByteArrayOutputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, WEBP_LOSSLESS_EFFORT, output)
                output.toByteArray()
            }
            if (losslessBytes.size <= MAX_LOSSLESS_BYTES) return losslessBytes
        }
        val lossyQuality = if (quality == ImageQuality.Original) WEBP_ORIGINAL_LOSSY_QUALITY else quality.jpegQuality
        return ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, lossyQuality, output)
            output.toByteArray()
        }
    }

    suspend fun load(context: Context, uri: Uri): Bitmap = withContext(Dispatchers.IO) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            var sample = 1
            while (maxOf(info.size.width, info.size.height) / sample > 4096) sample *= 2
            decoder.setTargetSampleSize(sample)
        }
    }
}
