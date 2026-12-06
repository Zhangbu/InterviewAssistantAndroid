package com.interviewassistant.android

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class LocalJdOcrEngine(private val contentResolver: ContentResolver) {
    suspend fun recognize(
        images: List<Uri>,
        onProgress: (completedSlices: Int, totalSlices: Int) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        require(images.isNotEmpty()) { "没有选择图片" }
        require(images.size <= MAX_IMAGE_COUNT) { "一次最多选择 $MAX_IMAGE_COUNT 张图片" }

        val sources = mutableListOf<ImageSource>()
        try {
            var totalPixels = 0L
            images.forEach { uri ->
                currentCoroutineContext().ensureActive()
                val source = openSource(uri)
                sources += source
                totalPixels += source.rawWidth.toLong() * source.rawHeight
                require(totalPixels <= MAX_TOTAL_IMAGE_PIXELS) {
                    "所选图片总像素过多，请减少图片数量或裁剪后重试"
                }
            }
        } catch (error: Throwable) {
            sources.forEach { it.decoder.recycle() }
            throw error
        }
        val totalSlices = sources.sumOf { source -> source.sliceRanges.size }
        val chinese = try {
            TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        } catch (error: Throwable) {
            sources.forEach { it.decoder.recycle() }
            throw error
        }
        val latin = try {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } catch (error: Throwable) {
            chinese.close()
            sources.forEach { it.decoder.recycle() }
            throw error
        }
        try {
            var completedSlices = 0
            var combinedImages = ""
            sources.forEach { source ->
                val imageSlices = mutableListOf<OcrScriptResult>()
                source.sliceRanges.forEachIndexed { sliceIndex, range ->
                    currentCoroutineContext().ensureActive()
                    imageSlices += recognizeSlice(source, range, sliceIndex, chinese, latin)
                    val imageText = combineOcrImageSlices(imageSlices, source.uprightHeight)
                    require(imageText.length <= MAX_OCR_TEXT_CHARS) {
                        "识别内容过长，请减少图片数量后重试"
                    }
                    completedSlices += 1
                    onProgress(completedSlices, totalSlices)
                }
                val imageText = combineOcrImageSlices(imageSlices, source.uprightHeight)
                combinedImages = if (combinedImages.isEmpty()) imageText
                    else "$combinedImages\n\n$imageText"
                require(combinedImages.length <= MAX_OCR_TEXT_CHARS) {
                    "识别内容过长，请减少图片数量后重试"
                }
            }
            cleanOcrText(combinedImages)
        } finally {
            chinese.close()
            latin.close()
            sources.forEach { it.decoder.recycle() }
        }
    }

    private fun openSource(uri: Uri): ImageSource {
        val compressedBytes = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        require(compressedBytes == null || compressedBytes < 0 || compressedBytes <= MAX_IMAGE_BYTES) {
            "图片文件过大，请选择较小的图片"
        }
        val exif = contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
            ?: throw IllegalArgumentException("无法读取图片方向信息")
        val decoder = contentResolver.openInputStream(uri)?.use { input ->
            BitmapRegionDecoder.newInstance(input, false)
        } ?: throw IllegalArgumentException("无法打开图片")
        return try {
            val rawWidth = decoder.width
            val rawHeight = decoder.height
            require(rawWidth in 1..MAX_IMAGE_DIMENSION && rawHeight in 1..MAX_IMAGE_DIMENSION) {
                "图片尺寸过大，请裁剪后重新选择"
            }
            require(rawWidth.toLong() * rawHeight <= MAX_IMAGE_PIXELS) {
                "图片像素过多，请裁剪后重新选择"
            }

            val rotation = exif.rotationDegrees
            val flipped = exif.isFlipped
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
            val uprightWidth = if (rotation == 90 || rotation == 270) rawHeight else rawWidth
            val uprightHeight = if (rotation == 90 || rotation == 270) rawWidth else rawHeight
            val maxSliceHeight = minOf(DEFAULT_SLICE_HEIGHT, MAX_SLICE_PIXELS / uprightWidth)
            require(maxSliceHeight >= MIN_SLICE_HEIGHT) { "图片宽度过大，请裁剪后重新选择" }
            val ranges = ocrSliceRanges(uprightHeight, maxSliceHeight, minOf(SLICE_OVERLAP, maxSliceHeight / 8))
            ImageSource(decoder, rawWidth, rawHeight, orientation, rotation, flipped, ranges, uprightHeight)
        } catch (error: Throwable) {
            decoder.recycle()
            throw error
        }
    }

    private suspend fun recognizeSlice(
        source: ImageSource,
        uprightRange: IntRange,
        sliceIndex: Int,
        chinese: com.google.mlkit.vision.text.TextRecognizer,
        latin: com.google.mlkit.vision.text.TextRecognizer,
    ): OcrScriptResult {
        val bounds = rawBoundsForUprightSlice(
            exifOrientation = source.exifOrientation,
            rawWidth = source.rawWidth,
            rawHeight = source.rawHeight,
            uprightRange = uprightRange,
        )
        val rawRect = Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
        val decoded = source.decoder.decodeRegion(rawRect, BitmapFactory.Options())
            ?: throw IllegalArgumentException("图片分段解码失败")
        val oriented = try {
            orient(decoded, source.rotation, source.flipped)
        } catch (error: Throwable) {
            decoded.recycle()
            throw error
        }
        if (oriented !== decoded) decoded.recycle()
        return try {
            val input = InputImage.fromBitmap(oriented, 0)
            val chineseText = withContext(NonCancellable) { chinese.process(input).awaitResult() }
            currentCoroutineContext().ensureActive()
            val latinText = withContext(NonCancellable) { latin.process(input).awaitResult() }
            currentCoroutineContext().ensureActive()
            OcrScriptResult(
                chinese = chineseText.text,
                latin = latinText.text,
                chineseLines = chineseText.toOcrLines(uprightRange.first, sliceIndex),
                latinLines = latinText.toOcrLines(uprightRange.first, sliceIndex),
            )
        } finally {
            oriented.recycle()
        }
    }

    private fun orient(bitmap: Bitmap, rotation: Int, flipped: Boolean): Bitmap {
        if (rotation == 0 && !flipped) return bitmap
        val matrix = Matrix().apply {
            setRotate(rotation.toFloat())
            if (flipped) postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun Text.toOcrLines(sliceTop: Int, sliceIndex: Int): List<OcrTextLine> = textBlocks.flatMap { block ->
        block.lines.mapNotNull { line ->
            val bounds = line.boundingBox ?: return@mapNotNull null
            OcrTextLine(line.text, sliceTop + bounds.top, sliceTop + bounds.bottom,
                bounds.left, bounds.right, sliceIndex)
        }
    }

    private suspend fun Task<Text>.awaitResult(): Text = suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (!continuation.isActive) return@addOnCompleteListener
            if (task.isSuccessful) continuation.resume(task.result)
            else continuation.resumeWithException(task.exception ?: IllegalStateException("OCR 识别失败"))
        }
    }

    private data class ImageSource(
        val decoder: BitmapRegionDecoder,
        val rawWidth: Int,
        val rawHeight: Int,
        val exifOrientation: Int,
        val rotation: Int,
        val flipped: Boolean,
        val sliceRanges: List<IntRange>,
        val uprightHeight: Int,
    )

    private companion object {
        const val MAX_IMAGE_COUNT = 8
        const val MAX_IMAGE_BYTES = 40L * 1024 * 1024
        const val MAX_IMAGE_DIMENSION = 30_000
        const val MAX_IMAGE_PIXELS = 100_000_000L
        const val MAX_TOTAL_IMAGE_PIXELS = 160_000_000L
        const val MAX_OCR_TEXT_CHARS = 60_000
        const val MAX_SLICE_PIXELS = 8_000_000
        const val DEFAULT_SLICE_HEIGHT = 2_400
        const val MIN_SLICE_HEIGHT = 400
        const val SLICE_OVERLAP = 240
    }
}
