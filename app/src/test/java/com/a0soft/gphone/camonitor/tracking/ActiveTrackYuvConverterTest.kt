package com.a0soft.gphone.camonitor.tracking

import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackYuvConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ActiveTrackYuvConverterTest {

    @Test
    fun `computeScaledDimensions preserves aspect ratio and swaps dimensions on 90 and 270`() {
        assertEquals(320 to 180, ActiveTrackYuvConverter.computeScaledDimensions(1280, 720, 0, 320))
        assertEquals(180 to 320, ActiveTrackYuvConverter.computeScaledDimensions(1280, 720, 90, 320))
        assertEquals(320 to 180, ActiveTrackYuvConverter.computeScaledDimensions(1280, 720, 180, 320))
        assertEquals(180 to 320, ActiveTrackYuvConverter.computeScaledDimensions(1280, 720, 270, 320))
        assertEquals(160 to 120, ActiveTrackYuvConverter.computeScaledDimensions(160, 120, 0, 320))
    }

    @Test
    fun `convertI420ToArgb maps corners correctly for 0, 90, 180, 270 with padded row stride`() {
        // 4x2 source frame with padded Y stride = 6 (2 trailing padding bytes per row)
        // Row 0: [16 (black), 80, 160, 235 (white)]
        // Row 1: [40, 100, 180, 200]
        val srcW = 4
        val srcH = 2
        val strideY = 6
        val yBytes = byteArrayOf(
            16, 80, 160.toByte(), 235.toByte(), 99, 99,
            40, 100, 180.toByte(), 200.toByte(), 99, 99
        )
        val strideU = 3
        val strideV = 3
        val uBytes = byteArrayOf(128.toByte(), 128.toByte(), 0)
        val vBytes = byteArrayOf(128.toByte(), 128.toByte(), 0)

        val yBuf = ByteBuffer.wrap(yBytes)
        val uBuf = ByteBuffer.wrap(uBytes)
        val vBuf = ByteBuffer.wrap(vBytes)

        fun luma(argb: Int): Int = argb and 0xFF // neutral chroma -> R=G=B

        // 0 deg: top-left = (0,0)=black(0), top-right = (3,0)=white(255)
        val out0 = IntArray(4 * 2)
        ActiveTrackYuvConverter.convertI420ToArgb(yBuf, strideY, uBuf, strideU, vBuf, strideV, srcW, srcH, 0, 4, 2, out0)
        assertTrue(luma(out0[0]) < 10)
        assertTrue(luma(out0[3]) > 245)

        // 90 deg CW: dst is 2x4; top-left (0,0) comes from src (0,1)=40, bottom-left (0,3) comes from src (3,1)=200,
        // top-right (1,0) comes from src (0,0)=16 (black), bottom-right (1,3) comes from src (3,0)=235 (white)
        val out90 = IntArray(2 * 4)
        ActiveTrackYuvConverter.convertI420ToArgb(yBuf, strideY, uBuf, strideU, vBuf, strideV, srcW, srcH, 90, 2, 4, out90)
        assertTrue(luma(out90[1]) < 10) // (1,0) -> src (0,0)
        assertTrue(luma(out90[3 * 2 + 1]) > 245) // (1,3) -> src (3,0)

        // 180 deg: dst is 4x2; top-left (0,0) comes from src (3,1)=200, bottom-right (3,1) comes from src (0,0)=16
        val out180 = IntArray(4 * 2)
        ActiveTrackYuvConverter.convertI420ToArgb(yBuf, strideY, uBuf, strideU, vBuf, strideV, srcW, srcH, 180, 4, 2, out180)
        assertTrue(luma(out180[7]) < 10) // (3,1) -> src (0,0)
        assertTrue(luma(out180[4]) > 245) // (0,1) -> src (3,0)

        // 270 deg CW: dst is 2x4; top-left (0,0) comes from src (3,0)=235 (white), bottom-left (0,3) comes from src (0,0)=16 (black)
        val out270 = IntArray(2 * 4)
        ActiveTrackYuvConverter.convertI420ToArgb(yBuf, strideY, uBuf, strideU, vBuf, strideV, srcW, srcH, 270, 2, 4, out270)
        assertTrue(luma(out270[0]) > 245) // (0,0) -> src (3,0)
        assertTrue(luma(out270[3 * 2]) < 10) // (0,3) -> src (0,0)

        // Verify source ByteBuffer positions were never mutated
        assertEquals(0, yBuf.position())
        assertEquals(0, uBuf.position())
        assertEquals(0, vBuf.position())
    }
}
