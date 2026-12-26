package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [WinkGaze] -- pur, testable en JVM. Une image toutes les 33 ms. */
class WinkGazeTest {
    private val delta = 0.0001f
    private val gaze = WinkGaze()

    private fun look(
        frames: Int, x: Float, y: Float = 0f, closure: Float = 0f, early: Float = closure, closedEye: Float = x,
    ): FloatArray {
        var shown = FloatArray(4)
        repeat(frames) {
            val measured = if (closure > 0) floatArrayOf(closedEye, y, x, y) else floatArrayOf(x, y, closedEye, y)
            shown = gaze.update(measured, closure, early, 33L)
        }
        return shown
    }

    @Test
    fun `yeux ouverts, le regard passe tel quel`() {
        repeat(40) { i -> assertEquals(i / 100f, look(1, i / 100f)[0], delta) }
    }

    @Test
    fun `un clin d'oeil ne deplace pas le regard, ni au debut ni ensuite`() {
        look(20, 0.1f)
        repeat(60) { assertArrayEquals(floatArrayOf(0.1f, 0f, 0.1f, 0f), look(1, -0.3f, y = -0.3f, closure = 1f), delta) }
    }

    @Test
    fun `pendant le clin, les deux yeux suivent celui qui reste ouvert`() {
        look(20, 0.1f)
        look(15, -0.3f, closure = 1f)
        val shown = look(1, -0.1f, closure = 1f, closedEye = 0.9f)
        assertArrayEquals(floatArrayOf(0.3f, 0f, 0.3f, 0f), shown, delta)
    }

    @Test
    fun `a droite aussi`() {
        look(20, 0.1f)
        look(15, 0.4f, closure = -1f)
        assertArrayEquals(floatArrayOf(0.2f, 0f, 0.2f, 0f), look(1, 0.5f, closure = -1f, closedEye = -0.9f), delta)
    }

    @Test
    fun `l'oeil rouvert, le regard mesure revient en un quart de seconde, sans saut`() {
        look(20, 0.1f)
        look(20, -0.3f, closure = 1f)
        val shown = List(10) { look(1, -0.3f)[0] }
        assertEquals("pas de saut", 0.1f, shown.first(), 0.06f)
        assertTrue("sans retour en arriere : $shown", shown.zipWithNext().all { (a, b) -> b <= a + delta })
        assertEquals(-0.3f, shown.last(), delta)
    }

    @Test
    fun `le reseau seul retient le regard un instant, puis ne compte plus tant qu'il insiste`() {
        look(20, 0.1f)
        assertEquals(0.1f, look(3, -0.3f, closure = 0f, early = 0.9f)[0], delta)
        look(25, -0.3f, closure = 0f, early = 0.9f)
        repeat(60) { assertEquals(-0.3f, look(1, -0.3f, closure = 0f, early = 0.9f)[0], delta) }
    }

    @Test
    fun `sans regard connu d'avant, rien n'est corrige`() {
        assertEquals(-0.3f, look(5, -0.3f, closure = 1f)[0], delta)
        look(20, 0.1f)
        gaze.reset()
        assertEquals(-0.3f, look(5, -0.3f, closure = 1f)[0], delta)
    }
}
