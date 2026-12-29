package com.cctomato.tomatofile.data.thumb

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.File

/** Produces a small JPEG thumbnail from an image file; returns false for unsupported/corrupt data. */
fun interface ThumbnailGenerator {
    fun generate(source: File, destination: File): Boolean
}

/** Android BitmapFactory based implementation used by [ThumbnailRepository]. */
object AndroidThumbnailGenerator : ThumbnailGenerator {
    private const val MAX_EDGE = ThumbnailProtocol.TARGET_PX
    private const val JPEG_QUALITY = 82

    override fun generate(source: File, destination: File): Boolean {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, MAX_EDGE)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(source.absolutePath, options) ?: return false
            var current = decoded

            val orientation = runCatching {
                ExifInterface(source).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            val oriented = applyOrientation(current, orientation)
            if (oriented !== current) {
                current.recycle()
                current = oriented
            }

            val scaled = scaleToFit(current, MAX_EDGE)
            if (scaled !== current) {
                current.recycle()
                current = scaled
            }

            // Transparent PNG/WebP pixels would otherwise turn black in JPEG output.
            val output = Bitmap.createBitmap(current.width, current.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(current, 0f, 0f, null)
            current.recycle()
            try {
                destination.outputStream().use { stream ->
                    output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
                }
            } finally {
                output.recycle()
            }
            destination.length() > 0L
        } catch (_: Throwable) {
            false
        }
    }

    private fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        val maxDim = maxOf(width, height)
        // Keep the decoded bitmap below roughly 2x the target edge before exact scaling.
        while (maxDim / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }

    private fun scaleToFit(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val maxDim = maxOf(bitmap.width, bitmap.height)
        if (maxDim <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / maxDim
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
