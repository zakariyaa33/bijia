package cn.bijia.app.shop

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import cn.bijia.app.device.VScreenElement
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.roundToInt

internal object ListingOcr {
    // Decode only the validated card, never a whole row containing two different products.
    @Suppress("DEPRECATION")
    suspend fun read(jpeg: ByteArray, width: Int, height: Int, cards: List<Rect>): List<VScreenElement> =
        withContext(Dispatchers.IO) {
            if (jpeg.isEmpty() || width <= 0 || height <= 0 || cards.isEmpty()) return@withContext emptyList()
            val decoder = try {
                BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)
            } catch (_: IOException) { null } ?: return@withContext emptyList()
            val elements = mutableListOf<VScreenElement>()
            try {
                val sx = decoder.width.toDouble() / width
                val sy = decoder.height.toDouble() / height
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()).use { recognizer ->
                    cards.forEachIndexed { index, bounds ->
                        ensureActive()
                        val card = Rect(bounds)
                        if (!card.intersect(0, 0, width, height)) return@forEachIndexed
                        // Round inwards so rescaling cannot introduce neighbouring pixels.
                        val crop = Rect(ceil(card.left * sx).toInt(), ceil(card.top * sy).toInt(),
                            (card.right * sx).toInt(), (card.bottom * sy).toInt())
                        if (crop.isEmpty) return@forEachIndexed
                        val bitmap = decoder.decodeRegion(crop, null) ?: return@forEachIndexed
                        val image = if (bitmap.width >= 600) bitmap else try {
                            Bitmap.createScaledBitmap(bitmap, bitmap.width * 2, bitmap.height * 2, true)
                        } finally {
                            bitmap.recycle()
                        }
                        val dx = crop.width().toDouble() / image.width
                        val dy = crop.height().toDouble() / image.height
                        val lines = recognizer.lines(image).mapNotNull { line ->
                            val box = line.boundingBox ?: return@mapNotNull null
                            val rect = Rect(((crop.left + box.left * dx) / sx).roundToInt(),
                                ((crop.top + box.top * dy) / sy).roundToInt(),
                                ((crop.left + box.right * dx) / sx).roundToInt(),
                                ((crop.top + box.bottom * dy) / sy).roundToInt())
                            if (line.text.isBlank() || !rect.intersect(card) || rect.isEmpty) null
                            else line.text to rect
                        }.sortedWith(compareBy({ it.second.top }, { it.second.left }))
                        for ((text, rect) in lines) {
                            elements += VScreenElement(elements.size + 1, text, rect.centerX(), rect.centerY(),
                                clickable = false, source = "ocr", card = index + 1,
                                left = rect.left, top = rect.top, right = rect.right, bottom = rect.bottom)
                        }
                    }
                }
            } finally {
                decoder.recycle()
            }
            elements
        }

    private suspend fun TextRecognizer.lines(bitmap: Bitmap): List<Text.Line> =
        suspendCancellableCoroutine { caller ->
            // ML Kit can still be reading the pixels after the caller has cancelled.
            val recognition = try {
                process(InputImage.fromBitmap(bitmap, 0))
            } catch (e: Exception) {
                bitmap.recycle()
                throw e
            }
            recognition.addOnCompleteListener { task ->
                bitmap.recycle()
                if (caller.isActive) caller.resume(
                    if (task.isSuccessful) task.result.textBlocks.flatMap { it.lines } else emptyList()
                )
            }
        }
}
