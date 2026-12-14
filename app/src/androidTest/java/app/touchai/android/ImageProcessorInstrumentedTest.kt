package app.touchai.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageProcessorInstrumentedTest {
    @Test fun onlyTheCroppedPixelsAreEncoded() = runBlocking {
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        for (y in 0 until 100) for (x in 50 until 100) bitmap.setPixel(x, y, Color.BLUE)
        val prepared = ImageProcessor.prepare(bitmap, ImageCrop(0.5f, 0f, 1f, 1f), ImageQuality.Original)
        assertTrue(prepared.input.url.startsWith("data:image/webp;base64,"))
        val bytes = Base64.getDecoder().decode(prepared.input.url.substringAfter(','))
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(50, decoded.width)
        assertEquals(100, decoded.height)
        assertEquals(Color.BLUE, decoded.getPixel(0, 0))
        assertEquals(Color.BLUE, decoded.getPixel(49, 99))
        assertFalse(prepared.input.url.isBlank())
    }

    @Test fun fullImageKeepsTheOriginalDimensionsAndBalancedReducesTheLongestEdge() = runBlocking {
        val bitmap = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.GREEN)
        val original = ImageProcessor.prepare(bitmap, ImageCrop.Full, ImageQuality.Original)
        assertTrue(original.input.url.startsWith("data:image/webp;base64,"))
        assertEquals(2400, original.preview.width)
        assertEquals(1200, original.preview.height)
        val balanced = ImageProcessor.prepare(bitmap, ImageCrop.Full, ImageQuality.Balanced)
        assertTrue(balanced.input.url.startsWith("data:image/webp;base64,"))
        assertEquals(2048, balanced.preview.width)
        assertEquals(1024, balanced.preview.height)
    }

    @Test fun lossyOriginalPhotoAvoidsLosslessBloatWhilePreservingDimensions() = runBlocking {
        val width = 1024
        val height = 768
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        var seed = 0x12345678
        for (i in pixels.indices) {
            seed = seed * 1664525 + 1013904223
            val r = (seed ushr 16) and 0xFF
            val g = (seed ushr 8) and 0xFF
            val b = seed and 0xFF
            pixels[i] = Color.rgb(r, g, b)
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)

        val lossless = ImageProcessor.prepare(bitmap, ImageCrop.Full, ImageQuality.Original, preferLossless = true)
        val lossyPhoto = ImageProcessor.prepare(bitmap, ImageCrop.Full, ImageQuality.Original, preferLossless = false)
        assertTrue(lossyPhoto.input.url.startsWith("data:image/webp;base64,"))
        assertEquals(width, lossyPhoto.preview.width)
        assertEquals(height, lossyPhoto.preview.height)
        assertTrue(
            "Expected lossy photo WebP (${lossyPhoto.input.url.length}) to be smaller than lossless WebP (${lossless.input.url.length})",
            lossyPhoto.input.url.length < lossless.input.url.length,
        )
    }

    @Test fun androidKeystoreEncryptsAndDecryptsAcrossCipherInstances() {
        val encrypted = ApiKeyCipher().encrypt("instrumentation-test-only")
        assertNotEquals("instrumentation-test-only", encrypted)
        assertEquals("instrumentation-test-only", ApiKeyCipher().decrypt(encrypted))
    }
}
