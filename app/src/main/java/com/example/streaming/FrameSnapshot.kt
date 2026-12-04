package com.example.streaming

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import org.webrtc.VideoFrame
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Turns decoded video frames into small JPEG snapshots for the camera tile placeholder. */
object FrameSnapshot {
    const val MAX_WIDTH = 640
    private const val JPEG_QUALITY = 75

    /** Encodes [frame], downscaled to at most [maxWidth] wide. The caller keeps ownership of [frame]. */
    fun encodeJpeg(frame: VideoFrame, maxWidth: Int = MAX_WIDTH): ByteArray {
        val source = frame.buffer
        val (width, height) = scaledSize(source.width, source.height, maxWidth)
        val scaled = source.cropAndScale(0, 0, source.width, source.height, width, height)
        val i420 = try {
            scaled.toI420() ?: throw IllegalStateException("Frame could not be converted to I420.")
        } finally {
            scaled.release()
        }
        val nv21 = try {
            toNv21(
                width = i420.width,
                height = i420.height,
                y = i420.dataY,
                strideY = i420.strideY,
                u = i420.dataU,
                strideU = i420.strideU,
                v = i420.dataV,
                strideV = i420.strideV,
            )
        } finally {
            i420.release()
        }
        val jpeg = ByteArrayOutputStream().use { out ->
            YuvImage(nv21, ImageFormat.NV21, i420.width, i420.height, null)
                .compressToJpeg(Rect(0, 0, i420.width, i420.height), JPEG_QUALITY, out)
            out.toByteArray()
        }
        return if (frame.rotation % 360 == 0) jpeg else rotate(jpeg, frame.rotation)
    }

    /** Encodes a bitmap copied from a video view, downscaling to at most [maxWidth] wide. */
    fun encodeJpeg(bitmap: Bitmap, maxWidth: Int = MAX_WIDTH): ByteArray {
        val (width, height) = scaledSize(bitmap.width, bitmap.height, maxWidth)
        val scaled = if (width == bitmap.width) bitmap else Bitmap.createScaledBitmap(bitmap, width, height, true)
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            out.toByteArray()
        }
    }

    /** Scales to fit [maxWidth], keeping both sides even as the YUV 4:2:0 layout requires. */
    internal fun scaledSize(width: Int, height: Int, maxWidth: Int): Pair<Int, Int> {
        val targetWidth = minOf(width, maxWidth)
        val targetHeight = (height.toLong() * targetWidth / width).toInt()
        return (targetWidth and 1.inv()).coerceAtLeast(2) to (targetHeight and 1.inv()).coerceAtLeast(2)
    }

    /** Repacks I420 planes, which may have row padding, into the NV21 layout that [YuvImage] reads. */
    internal fun toNv21(
        width: Int,
        height: Int,
        y: ByteBuffer,
        strideY: Int,
        u: ByteBuffer,
        strideU: Int,
        v: ByteBuffer,
        strideV: Int,
    ): ByteArray {
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        val out = ByteArray(width * height + 2 * chromaWidth * chromaHeight)
        for (row in 0 until height) {
            val rowStart = row * strideY
            for (col in 0 until width) {
                out[row * width + col] = y.get(rowStart + col)
            }
        }
        var index = width * height
        for (row in 0 until chromaHeight) {
            for (col in 0 until chromaWidth) {
                out[index++] = v.get(row * strideV + col)
                out[index++] = u.get(row * strideU + col)
            }
        }
        return out
    }

    private fun rotate(jpeg: ByteArray, degrees: Int): ByteArray {
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        val rotated = Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(degrees.toFloat()) }, true,
        )
        return ByteArrayOutputStream().use { out ->
            rotated.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            out.toByteArray()
        }
    }
}
