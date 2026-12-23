package com.guyiome.androidmocap.tracking

import com.guyiome.androidmocap.capabilities.DeviceCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [isFrameDue], [achievableFrameRate] et [steadyFrameRate] -- purs, JVM. */
class FramePacingTest {

    /** Rejoue une caméra qui livre une image à chaque instant de [arrivalsMs]. */
    private fun acceptedCount(arrivalsMs: List<Long>, targetFps: Int): Int {
        var last = Long.MIN_VALUE / 2
        return arrivalsMs.count { now -> isFrameDue(now - last, targetFps).also { if (it) last = now } }
    }

    /** Dix secondes de caméra, avec une avance ou un retard de quelques ms d'une image à l'autre. */
    private fun camera(fps: Int): List<Long> {
        val jitterMs = listOf(0L, -3L, 2L, -1L, 3L, -2L)
        return List(fps * 10) { i -> i * 1000L / fps + jitterMs[i % jitterMs.size] }
    }

    @Test
    fun `une camera a la cadence visee ne perd aucune image malgre son irregularite -- non-regression`() {
        assertEquals(300, acceptedCount(camera(30), targetFps = 30))
    }

    @Test
    fun `une camera deux fois trop rapide est bien ramenee a la cadence visee`() {
        assertEquals(300, acceptedCount(camera(60), targetFps = 30))
    }

    @Test
    fun `le debit reduit par la chauffe est tenu`() {
        assertEquals(150, acceptedCount(camera(30), targetFps = 15))
    }

    @Test
    fun `la chauffe saute vraiment des images, quel que soit le palier -- non-regression`() {
        val capabilities = DeviceCapabilities(arCoreSupported = true, mediaPerformanceClass = 31, cpuCoreCount = 8, totalRamMb = 8000)
        for (tier in TrackingTier.entries) {
            val nominal = achievableFrameRate(TrackingTierSelector.select(capabilities, override = tier).targetFps)
            val throttled = ThermalThrottleState.initial(nominal).next(nominal, isThermalThrottling = true).currentFps
            val before = acceptedCount(camera(CAMERA_FRAME_RATE), nominal)
            val after = acceptedCount(camera(CAMERA_FRAME_RATE), throttled)
            assertTrue("$tier : $before puis $after images en dix secondes", after <= before * 0.75)
        }
    }

    @Test
    fun `une cadence visee nulle ne divise pas par zero`() {
        assertFalse(isFrameDue(10, targetFps = 0))
        assertTrue(isFrameDue(1000, targetFps = 0))
    }

    @Test
    fun `steadyFrameRate prefere 30 fixe a une plage qui descend`() {
        val redMagicFront = listOf(10 to 10, 10 to 15, 15 to 15, 24 to 24, 10 to 30, 30 to 30)
        assertEquals(30 to 30, steadyFrameRate(redMagicFront))
        assertEquals(15 to 30, steadyFrameRate(listOf(7 to 30, 15 to 30, 24 to 24)))
    }

    @Test
    fun `steadyFrameRate laisse le choix a CameraX si rien n'atteint 30`() {
        assertNull(steadyFrameRate(emptyList()))
        assertNull(steadyFrameRate(listOf(15 to 15, 24 to 24, 15 to 60)))
    }
}
