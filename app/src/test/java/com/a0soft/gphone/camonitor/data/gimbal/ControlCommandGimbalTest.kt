package com.a0soft.gphone.camonitor.data.gimbal

import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.ui.gimbal.GimbalMoveThrottler
import org.junit.Assert.*
import org.junit.Test

class ControlCommandGimbalTest {

    @Test
    fun testGimbalCommandRoundTrips() {
        val commands = listOf(
            ControlCommand.GimbalMove(0.425f, -0.18f, "FAST"),
            ControlCommand.GimbalMove(-1.0f, 1.0f, null),
            ControlCommand.GimbalStop,
            ControlCommand.GimbalRecenter,
            ControlCommand.GimbalSetHome,
            ControlCommand.GimbalGoHome,
            ControlCommand.GimbalCancel,
            ControlCommand.GimbalStatus(
                available = true,
                state = ControlCommand.GimbalStatus.STATE_CONNECTED,
                pan = 12.4f,
                pitch = -5.1f,
                bat = 82,
                asleep = false,
                handleActive = false,
                autoOp = ControlCommand.GimbalStatus.AUTO_OP_GO_HOME,
                hasHome = true,
                homePan = 15.0f,
                homePitch = -4.5f,
                speed = "MEDIUM",
                busy = false,
                error = null
            )
        )
        for (cmd in commands) {
            val parsed = ControlCommand.fromJson(cmd.toJson())
            assertEquals(cmd, parsed)
        }
    }

    @Test
    fun testGimbalCommandRejectsInvalidBoundsAndEnums() {
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_MOVE","yaw":1.1,"pitch":0.0}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_MOVE","yaw":0.0,"pitch":-1.2}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_MOVE","yaw":"bad","pitch":0.0}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_MOVE","yaw":0.2,"pitch":0.2,"speed":"TURBO"}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_STATUS","available":true,"state":"BOGUS"}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_STATUS","available":true,"state":"CONNECTED","pan":181.0}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_STATUS","available":true,"state":"CONNECTED","bat":101}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_STATUS","available":true,"state":"CONNECTED","autoOp":"FLIP"}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_STATUS","available":true,"state":"CONNECTED","error":"ARBITRARY"}"""))
        assertNull(ControlCommand.fromJson("""{"cmd":"GIMBAL_STATUS","available":true,"state":"CONNECTED","speed":"WARP"}"""))
    }

    @Test
    fun testGimbalStatusExplicitNullOptionalFieldsDefaultCleanly() {
        val parsed = ControlCommand.fromJson(
            """{"cmd":"GIMBAL_STATUS","available":true,"state":"CONNECTED","autoOp":null,"speed":null,"pan":null,"pitch":null,"bat":null,"error":null}"""
        )
        assertEquals(
            ControlCommand.GimbalStatus(
                available = true,
                state = ControlCommand.GimbalStatus.STATE_CONNECTED,
                autoOp = ControlCommand.GimbalStatus.AUTO_OP_NONE,
                speed = "MEDIUM"
            ),
            parsed
        )
    }

    @Test
    fun testGimbalMoveThrottlerTiming() {
        val throttler = GimbalMoveThrottler(sendIntervalMs = 80L, keepaliveIntervalMs = 150L)
        assertFalse(throttler.shouldSendMove(1000L, 0f, 0f))
        assertTrue(throttler.shouldSendMove(1000L, 0.5f, 0f))
        assertFalse(throttler.shouldSendMove(1040L, 0.6f, 0f))
        assertTrue(throttler.shouldSendMove(1080L, 0.7f, 0f))
        assertFalse(throttler.shouldSendKeepalive(1200L))
        assertTrue(throttler.shouldSendKeepalive(1230L))
        throttler.reset()
        assertFalse(throttler.shouldSendKeepalive(2000L))
        assertTrue(throttler.shouldSendMove(2000L, -0.3f, 0.2f))
    }
}
