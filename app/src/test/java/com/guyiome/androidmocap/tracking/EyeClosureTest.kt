package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Couvre [EyeClosure] et [ramp] -- purs, testables en JVM. Scores : ceux que rend le réseau des yeux, de 0 à 1 ; signe : le
 * clignement que voit MediaPipe, repos retiré. Une image toutes les 33 ms.
 */
class EyeClosureTest {

    private val delta = 0.0001f
    private val eyes = EyeClosure()

    /** Montre les mêmes yeux [frames] images, et rend (gauche, droit) à la dernière. */
    private fun show(
        frames: Int,
        left: Float,
        right: Float,
        signLeft: Float = 0.5f,
        signRight: Float = 0.5f,
        yaw: Float = 0f,
        pitch: Float = 0f,
        elapsedMs: Long = 33L,
    ): Pair<Float, Float> {
        var lids = 0f to 0f
        repeat(frames) { lids = eyes.update(left, right, signLeft, signRight, yaw, pitch, elapsedMs) }
        return lids
    }

    private fun assertLids(expectedLeft: Float, expectedRight: Float, actual: Pair<Float, Float>) {
        assertEquals("gauche", expectedLeft, actual.first, delta)
        assertEquals("droit", expectedRight, actual.second, delta)
    }

    @Test
    fun `clignement -- les deux yeux se ferment, puis se rouvrent`() {
        show(5, 0.02f, 0.02f)
        assertLids(1f, 1f, show(3, 0.9f, 0.7f))
        assertLids(0f, 0f, show(3, 0.05f, 0.02f))
    }

    @Test
    fun `clignement rapide -- une seule image suffit, et les yeux restent fermes un dixieme de seconde`() {
        show(5, 0.02f, 0.02f)
        assertLids(1f, 1f, show(1, 0.8f, 0.6f))
        repeat(3) { assertLids(1f, 1f, show(1, 0.02f, 0.02f)) }
        assertLids(0f, 0f, show(3, 0.02f, 0.02f))
    }

    @Test
    fun `piece sombre -- le reseau hesite, MediaPipe voit les deux yeux descendre d'un coup`() {
        show(8, 0.02f, 0.02f, signLeft = 0.05f, signRight = 0.05f)
        assertLids(1f, 1f, show(1, 0.12f, 0.1f, signLeft = 0.5f, signRight = 0.45f))
    }

    @Test
    fun `regard vers le bas -- MediaPipe descend, mais lentement ou sans que le reseau hesite`() {
        show(8, 0.02f, 0.02f, signLeft = 0.05f, signRight = 0.05f)
        assertLids(0f, 0f, show(3, 0.01f, 0.01f, signLeft = 0.5f, signRight = 0.5f))
        eyes.reset()
        for (i in 0..10) assertLids(0f, 0f, show(1, 0.12f, 0.12f, signLeft = i * 0.05f, signRight = i * 0.05f))
    }

    @Test
    fun `une image isolee ne ferme rien, si un seul oeil la voit ou si MediaPipe n'y croit pas`() {
        show(5, 0.02f, 0.02f, signLeft = 0f, signRight = 0f)
        assertLids(0f, 0f, show(1, 1f, 0.05f, signLeft = 0.5f, signRight = 0f))
        assertLids(0f, 0f, show(5, 0.02f, 0.02f, signLeft = 0f, signRight = 0f))
        assertLids(0f, 0f, show(1, 1f, 1f, signLeft = 0f, signRight = 0f))
    }

    @Test
    fun `clin d'oeil tenu -- l'autre oeil qui se plisse n'en fait pas un clignement`() {
        show(8, 0.97f, 0.01f)
        assertLids(1f, 0f, show(3, 0.97f, 0.2f))
    }

    @Test
    fun `images espacees -- un clignement n'en montre qu'une, elle suffit`() {
        show(5, 0.02f, 0.02f, elapsedMs = 100L)
        assertLids(1f, 1f, show(1, 0.95f, 0.95f, elapsedMs = 100L))
    }

    @Test
    fun `un oeil ferme a cote d'un oeil grand ouvert -- rien au debut, un clin d'oeil s'il dure`() {
        show(5, 0.01f, 0.01f)
        assertLids(0f, 0f, show(2, 0.01f, 0.97f))
        assertLids(0f, 1f, show(4, 0.01f, 0.97f))
    }

    @Test
    fun `clin d'oeil tenu -- un creux du score ne rouvre pas l'oeil`() {
        show(8, 0.97f, 0.01f)
        assertLids(1f, 0f, show(5, 0.35f, 0.01f))
        assertLids(0f, 0f, show(3, 0.1f, 0.01f))
    }

    @Test
    fun `de face, le reseau seul ne ferme pas un oeil que MediaPipe voit ouvert, sauf s'il est vraiment sur`() {
        show(5, 0.02f, 0.02f, signLeft = 0f, signRight = 0f)
        assertLids(0f, 0f, show(10, 0.9f, 0.9f, signLeft = 0.01f, signRight = 0.01f))
        assertLids(0f, 0f, show(10, 0.58f, 0.02f, signLeft = 0f, signRight = 0f))
        assertLids(0f, 0f, show(10, 0.9f, 0.35f, signLeft = 0f, signRight = 0f))
        eyes.reset()
        assertLids(0f, 0f, show(4, 0.95f, 0.02f, signLeft = 0f, signRight = 0f))
        assertLids(1f, 0f, show(6, 0.95f, 0.02f, signLeft = 0f, signRight = 0f))
    }

    @Test
    fun `tete un peu tournee -- MediaPipe rate des clins d'oeil, le reseau decide seul`() {
        assertLids(1f, 0f, show(10, 0.97f, 0.01f, signLeft = 0f, signRight = 0f, yaw = 22f))
        eyes.reset()
        assertLids(0f, 1f, show(10, 0.01f, 0.97f, signLeft = 0f, signRight = 0f, yaw = -22f))
    }

    @Test
    fun `tete tres tournee -- il faut un signe sur l'oeil le plus proche de la camera`() {
        // yaw > 0 : l'oeil gauche est le plus loin.
        assertLids(0f, 0f, show(5, 1f, 1f, signLeft = 0.5f, signRight = 0f, yaw = 40f))
        eyes.reset()
        assertLids(1f, 1f, show(5, 1f, 1f, signLeft = 0f, signRight = 0.5f, yaw = 40f))
        eyes.reset()
        assertLids(1f, 1f, show(5, 1f, 1f, signLeft = 0.5f, signRight = 0f, yaw = -40f))
    }

    @Test
    fun `tete tres tournee -- l'oeil le plus loin suit l'autre`() {
        assertLids(0f, 0f, show(10, 1f, 0.02f, yaw = 45f))
        eyes.reset()
        assertLids(0f, 0f, show(10, 0.02f, 1f, yaw = -45f))
    }

    @Test
    fun `aux extremes, un score moyen ne suffit plus`() {
        assertLids(1f, 1f, show(5, 0.7f, 0.7f))
        eyes.reset()
        assertEquals("tournee", 0f, show(5, 0.6f, 0.6f, yaw = 40f).first, delta)
        eyes.reset()
        assertEquals("levee", 0f, show(5, 0.6f, 0.6f, pitch = 22f).first, delta)
        eyes.reset()
        assertEquals("baissee", 0f, show(5, 0.6f, 0.6f, pitch = -22f).first, delta)
    }

    @Test
    fun `visage perdu -- rien n'est retenu`() {
        show(8, 0.97f, 0.01f)
        eyes.reset()
        assertLids(0f, 0f, show(1, 0.35f, 0.01f))
    }

    @Test
    fun `ramp va de 0 a 1 et n'en sort pas`() {
        assertEquals(0f, ramp(0.1f, 0.3f, 0.8f), delta)
        assertEquals(0.5f, ramp(0.55f, 0.3f, 0.8f), delta)
        assertEquals(1f, ramp(0.9f, 0.3f, 0.8f), delta)
    }
}
