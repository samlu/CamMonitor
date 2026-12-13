package com.a0soft.gphone.camonitor.webrtc

import com.a0soft.gphone.camonitor.config.AppConfig
import com.a0soft.gphone.camonitor.data.webrtc.VideoOutputFormat
import com.a0soft.gphone.camonitor.data.webrtc.VideoOutputTarget
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoOutputTargetTest {

    @Test
    fun defaultsMatchAppConfig() {
        val target = VideoOutputTarget()
        assertEquals(
            VideoOutputFormat(AppConfig.VIDEO_WIDTH, AppConfig.VIDEO_HEIGHT, AppConfig.VIDEO_TARGET_FPS),
            target.currentFormat()
        )
    }

    @Test
    fun hardwareFpsRedeterminationPreservesUpdatedResolution() {
        val target = VideoOutputTarget(defaultWidth = 1280, defaultHeight = 720, defaultFps = 20)
        target.configureInitial(1280, 720, 20)
        assertEquals(VideoOutputFormat(1280, 720, 15), target.onHardwareFpsDetermined(15))

        // Dynamic resolution change (e.g., Low-Data Mode) must survive subsequent CameraX Day<->Night rebinds
        assertEquals(VideoOutputFormat(640, 360, 15), target.updateResolution(640, 360))
        assertEquals(VideoOutputFormat(640, 360, 24), target.onHardwareFpsDetermined(24))
        assertEquals(VideoOutputFormat(640, 360, 15), target.onHardwareFpsDetermined(15))
    }

    @Test
    fun fpsCapSurvivesHardwareRebindAndRestoresWhenCleared() {
        val target = VideoOutputTarget(defaultWidth = 1280, defaultHeight = 720, defaultFps = 20)
        target.configureInitial(1280, 720, 20)
        target.onHardwareFpsDetermined(24)

        assertEquals(VideoOutputFormat(640, 360, 10), target.updateOutput(640, 360, maxFps = 10))
        // CameraX Day<->Night rebind reports 24fps or 15fps; cap at 10fps must hold
        assertEquals(VideoOutputFormat(640, 360, 10), target.onHardwareFpsDetermined(24))
        assertEquals(VideoOutputFormat(640, 360, 10), target.onHardwareFpsDetermined(15))
        // If hardware drops below cap (e.g., 8fps in deep low-light), follow lower hardware FPS
        assertEquals(VideoOutputFormat(640, 360, 8), target.onHardwareFpsDetermined(8))

        // Clearing cap restores latest hardware FPS
        target.onHardwareFpsDetermined(24)
        assertEquals(VideoOutputFormat(1280, 720, 24), target.updateOutput(1280, 720, maxFps = null))
    }

    @Test
    fun invalidNonPositiveDimensionsAndFpsAreIgnoredAndResetRestoresDefaults() {
        val target = VideoOutputTarget(defaultWidth = 1280, defaultHeight = 720, defaultFps = 20)
        assertEquals(VideoOutputFormat(1280, 720, 20), target.configureInitial(0, -100, -5))

        target.updateOutput(640, 360, maxFps = 10)
        assertEquals(VideoOutputFormat(640, 360, 10), target.updateResolution(0, -1))
        assertEquals(VideoOutputFormat(640, 360, 10), target.onHardwareFpsDetermined(0))

        assertEquals(VideoOutputFormat(1280, 720, 20), target.reset())
    }
}
