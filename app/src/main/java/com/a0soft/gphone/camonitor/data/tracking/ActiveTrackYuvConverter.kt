package com.a0soft.gphone.camonitor.data.tracking

import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-Kotlin BT.601 I420 -> downscaled upright ARGB_8888 converter.
 * Uses absolute [ByteBuffer.get] indexing so source plane positions are never mutated.
 */
object ActiveTrackYuvConverter {
    const val DEFAULT_MAX_DIMENSION = 320

    fun computeScaledDimensions(
        srcW: Int,
        srcH: Int,
        rotationDeg: Int,
        maxDim: Int = DEFAULT_MAX_DIMENSION
    ): Pair<Int, Int> {
        require(srcW > 0 && srcH > 0) { "Source dimensions must be positive: ${srcW}x$srcH" }
        require(maxDim > 0) { "maxDim must be positive: $maxDim" }

        val rot = normalizeRotation(rotationDeg)
        val uprightW = if (rot == 90 || rot == 270) srcH else srcW
        val uprightH = if (rot == 90 || rot == 270) srcW else srcH

        val maxSide = max(uprightW, uprightH)
        if (maxSide <= maxDim) {
            return uprightW to uprightH
        }
        val scale = maxDim.toFloat() / maxSide.toFloat()
        val dstW = (uprightW * scale).roundToInt().coerceAtLeast(1)
        val dstH = (uprightH * scale).roundToInt().coerceAtLeast(1)
        return dstW to dstH
    }

    fun convertI420ToArgb(
        yPlane: ByteBuffer,
        strideY: Int,
        uPlane: ByteBuffer,
        strideU: Int,
        vPlane: ByteBuffer,
        strideV: Int,
        srcW: Int,
        srcH: Int,
        rotationDeg: Int,
        dstW: Int,
        dstH: Int,
        outArgb: IntArray
    ) {
        require(dstW > 0 && dstH > 0) { "Destination dimensions must be positive: ${dstW}x$dstH" }
        require(outArgb.size >= dstW * dstH) {
            "outArgb too small: ${outArgb.size} < ${dstW * dstH}"
        }

        val rot = normalizeRotation(rotationDeg)
        val uprightW = if (rot == 90 || rot == 270) srcH else srcW
        val uprightH = if (rot == 90 || rot == 270) srcW else srcH

        val maxSrcX = (srcW - 1).coerceAtLeast(0)
        val maxSrcY = (srcH - 1).coerceAtLeast(0)
        val maxUvX = ((srcW + 1) / 2 - 1).coerceAtLeast(0)
        val maxUvY = ((srcH + 1) / 2 - 1).coerceAtLeast(0)

        var outIndex = 0
        for (dy in 0 until dstH) {
            val ry = ((dy.toLong() * uprightH) / dstH).toInt().coerceIn(0, uprightH - 1)
            for (dx in 0 until dstW) {
                val rx = ((dx.toLong() * uprightW) / dstW).toInt().coerceIn(0, uprightW - 1)

                val sx: Int
                val sy: Int
                when (rot) {
                    90 -> {
                        sx = ry
                        sy = srcH - 1 - rx
                    }
                    180 -> {
                        sx = srcW - 1 - rx
                        sy = srcH - 1 - ry
                    }
                    270 -> {
                        sx = srcW - 1 - ry
                        sy = rx
                    }
                    else -> {
                        sx = rx
                        sy = ry
                    }
                }

                val cx = sx.coerceIn(0, maxSrcX)
                val cy = sy.coerceIn(0, maxSrcY)
                val ux = (cx shr 1).coerceIn(0, maxUvX)
                val uy = (cy shr 1).coerceIn(0, maxUvY)

                val yVal = (yPlane.get(cy * strideY + cx).toInt() and 0xFF)
                val uVal = (uPlane.get(uy * strideU + ux).toInt() and 0xFF) - 128
                val vVal = (vPlane.get(uy * strideV + ux).toInt() and 0xFF) - 128

                // BT.601 studio-swing integer conversion.
                val c = (yVal - 16).coerceAtLeast(0)
                val r = ((298 * c + 409 * vVal + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * c - 100 * uVal - 208 * vVal + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * c + 516 * uVal + 128) shr 8).coerceIn(0, 255)

                outArgb[outIndex++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun normalizeRotation(rotationDeg: Int): Int =
        ((rotationDeg % 360) + 360) % 360
}
