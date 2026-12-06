package com.interviewassistant.android

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal class JdVisionImageEncoder(private val resolver: ContentResolver) {
    suspend fun encode(uris: List<Uri>, onProgress: (Int, Int) -> Unit): List<JdAiImage> = withContext(Dispatchers.IO) {
        require(uris.isNotEmpty() && uris.size <= MAX_IMAGE_COUNT) { "一次最多处理 $MAX_IMAGE_COUNT 张图片" }
        val inputs = mutableListOf<ImageInput>()
        try {
            uris.forEach { uri ->
                currentCoroutineContext().ensureActive()
                inputs += open(uri)
            }
            var totalPixels = 0L
            inputs.forEach { input ->
                totalPixels += input.decoder.width.toLong() * input.decoder.height
                require(input.decoder.width <= MAX_DIMENSION && input.decoder.height <= MAX_DIMENSION &&
                    input.decoder.width.toLong() * input.decoder.height <= MAX_IMAGE_PIXELS &&
                    totalPixels <= MAX_TOTAL_PIXELS) { "图片尺寸或总像素超出视觉请求上限；可改用本地 OCR" }
            }
            val slices = mutableListOf<Pair<ImageInput, List<IntRange>>>()
            inputs.forEach { input ->
                val width = if (input.rotation % 180 == 0) input.decoder.width else input.decoder.height
                val height = if (input.rotation % 180 == 0) input.decoder.height else input.decoder.width
                val sliceHeight = visionSliceHeight(width)
                slices += input to ocrSliceRanges(height, sliceHeight, minOf(SLICE_OVERLAP, sliceHeight / 8))
            }
            val totalSlices = slices.sumOf { it.second.size }
            require(totalSlices <= MAX_TOTAL_SLICES) { "截图过长，视觉请求分片过多；可改用本地 OCR" }
            val encoded = mutableListOf<JdAiImage>()
            var totalBytes = 0L
            var completed = 0
            slices.forEach { (input, ranges) ->
                ranges.forEach { range ->
                    currentCoroutineContext().ensureActive()
                    val bounds = rawBoundsForUprightSlice(input.orientation, input.decoder.width, input.decoder.height, range)
                    val decoded = input.decoder.decodeRegion(Rect(bounds.left, bounds.top, bounds.right, bounds.bottom), BitmapFactory.Options())
                        ?: throw IllegalArgumentException("图片分段解码失败")
                    val oriented = orientSlice(decoded, input.rotation, input.flipped)
                    try {
                        val size = scaledVisionSize(oriented.width, oriented.height)
                        val output = if (size.first == oriented.width && size.second == oriented.height) oriented
                            else oriented.scale(size.first, size.second, filter = true)
                        try {
                            val bytes = ByteArrayOutputStream().use { stream ->
                                check(output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) { "图片压缩失败" }
                                stream.toByteArray()
                            }
                            totalBytes += bytes.size
                            require(totalBytes <= MAX_PAYLOAD_BYTES) {
                                "截图压缩后超过 AI 服务统一发送上限；可改用本地 OCR"
                            }
                            encoded += JdAiImage(bytes, "image/jpeg")
                        } finally {
                            if (output !== oriented) output.recycle()
                        }
                    } finally { oriented.recycle() }
                    completed += 1
                    onProgress(completed, totalSlices)
                }
            }
            encoded
        } finally { inputs.forEach { it.decoder.recycle() } }
    }

    private fun open(uri: Uri): ImageInput {
        val length = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        require(length == null || length < 0 || length <= MAX_INPUT_BYTES) { "单张图片超过 40 MiB" }
        val exif = resolver.openInputStream(uri)?.use(::ExifInterface) ?: throw IllegalArgumentException("无法读取图片")
        val decoder = resolver.openInputStream(uri)?.use { BitmapRegionDecoder.newInstance(it, false) }
            ?: throw IllegalArgumentException("无法打开图片")
        return ImageInput(decoder,
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL),
            exif.rotationDegrees, exif.isFlipped)
    }

    private data class ImageInput(val decoder: BitmapRegionDecoder, val orientation: Int, val rotation: Int, val flipped: Boolean)

    private companion object {
        const val MAX_IMAGE_COUNT = 8
        const val MAX_INPUT_BYTES = 40L * 1024 * 1024
        const val MAX_DIMENSION = 30_000
        const val MAX_IMAGE_PIXELS = 100_000_000L
        const val MAX_TOTAL_PIXELS = 160_000_000L
        const val MAX_SLICE_PIXELS = 2_500_000
        const val MAX_SLICE_HEIGHT = 1_600
        const val MIN_SLICE_HEIGHT = 240
        const val SLICE_OVERLAP = 160
        const val MAX_TOTAL_SLICES = 32
        const val MAX_PAYLOAD_BYTES = 7 * 1024 * 1024
        const val JPEG_QUALITY = 84
    }
}

internal fun orientSlice(decoded: Bitmap, rotation: Int, flipped: Boolean): Bitmap {
    if (rotation == 0 && !flipped) return decoded
    val matrix = Matrix().apply {
        setRotate(rotation.toFloat())
        if (flipped) postScale(-1f, 1f)
    }
    return try {
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    } finally {
        decoded.recycle()
    }
}

internal fun scaledVisionSize(width: Int, height: Int, maxDimension: Int = 1_600): Pair<Int, Int> {
    require(width > 0 && height > 0 && maxDimension > 0)
    val scale = minOf(1f, maxDimension.toFloat() / maxOf(width, height))
    return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
}

internal fun visionSliceHeight(
    imageWidth: Int,
    maxSlicePixels: Int = 2_500_000,
    maxSliceHeight: Int = 1_600,
    minSliceHeight: Int = 240,
): Int {
    require(imageWidth > 0 && maxSlicePixels / imageWidth >= minSliceHeight) { "图片宽度过大；可改用本地 OCR" }
    return minOf(maxSliceHeight, maxSlicePixels / imageWidth)
}
