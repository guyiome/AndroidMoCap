package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Test

/** Couvre [EyeClosure] et [ramp] -- purs, testables en JVM. Scores : ceux que rend le réseau des yeux, de 0 à 1. */
class EyeClosureTest {

    private val delta = 0.0001f
    private val eyes = EyeClosure()

    private fun assertEyes(left: Float, right: Float, yaw: Float = 0f, expectedLeft: Float, expectedRight: Float) {
        val (actualLeft, actualRight) = eyes.update(left, right, yaw)
        assertEquals("gauche", expectedLeft, actualLeft, delta)
        assertEquals("droit", expectedRight, actualRight, delta)
    }

    @Test
    fun `clignement -- les deux yeux se ferment`() {
        assertEyes(0.85f, 0.85f, expectedLeft = 1f, expectedRight = 1f)
    }

    @Test
    fun `clin d'oeil -- seul le bon oeil se ferme, meme quand le reseau hesite`() {
        assertEyes(0.02f, 0.97f, expectedLeft = 0f, expectedRight = 1f)
        eyes.reset()
        assertEyes(0.05f, 0.7f, expectedLeft = 0f, expectedRight = 0.8f)
    }

    @Test
    fun `clin d'oeil tenu -- un creux du score ne rouvre pas l'oeil`() {
        assertEyes(0.02f, 0.95f, expectedLeft = 0f, expectedRight = 1f)
        assertEyes(0.02f, 0.4f, expectedLeft = 0f, expectedRight = 1f)
        assertEyes(0.02f, 0.3f, expectedLeft = 0f, expectedRight = 1f)
    }

    @Test
    fun `l'oeil se rouvre des que le reseau en est sur`() {
        assertEyes(0.02f, 0.95f, expectedLeft = 0f, expectedRight = 1f)
        assertEyes(0.02f, 0.1f, expectedLeft = 0f, expectedRight = 0f)
        assertEyes(0.02f, 0.4f, expectedLeft = 0f, expectedRight = 0.2f)
    }

    @Test
    fun `une hesitation seule ne retient pas l'oeil ferme`() {
        assertEyes(0.02f, 0.7f, expectedLeft = 0f, expectedRight = 0.8f)
        assertEyes(0.02f, 0.35f, expectedLeft = 0f, expectedRight = 0.1f)
    }

    @Test
    fun `tete tres tournee -- l'oeil le plus loin suit l'autre`() {
        assertEyes(0.02f, 0.99f, yaw = -45f, expectedLeft = 0f, expectedRight = 0f)
        eyes.reset()
        assertEyes(0.99f, 0.02f, yaw = 45f, expectedLeft = 0f, expectedRight = 0f)
        eyes.reset()
        assertEyes(0.96f, 0.1f, yaw = -45f, expectedLeft = 1f, expectedRight = 1f)
        eyes.reset()
        assertEyes(0.1f, 0.96f, yaw = 45f, expectedLeft = 1f, expectedRight = 1f)
    }

    @Test
    fun `tete un peu tournee -- le clin d'oeil passe`() {
        assertEyes(0.02f, 0.99f, yaw = -28f, expectedLeft = 0f, expectedRight = 1f)
        eyes.reset()
        assertEyes(0.99f, 0.02f, yaw = 28f, expectedLeft = 1f, expectedRight = 0f)
    }

    @Test
    fun `visage perdu -- un oeil ferme n'est plus retenu`() {
        assertEyes(0.02f, 0.95f, expectedLeft = 0f, expectedRight = 1f)
        eyes.reset()
        assertEyes(0.02f, 0.4f, expectedLeft = 0f, expectedRight = 0.2f)
    }

    @Test
    fun `ramp va de 0 a 1 et n'en sort pas`() {
        assertEquals(0f, ramp(0.1f, 0.3f, 0.8f), delta)
        assertEquals(0.5f, ramp(0.55f, 0.3f, 0.8f), delta)
        assertEquals(1f, ramp(0.9f, 0.3f, 0.8f), delta)
    }
}
