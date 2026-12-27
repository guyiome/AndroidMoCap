package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Test

/** Couvre [LearnedTongue] -- pur, testable en JVM. Une réponse du réseau toutes les 33 ms. */
class LearnedTongueTest {
    private val delta = 0.001f
    private val tongue = LearnedTongue()
    private val openLips = 0.2f
    private val closedLips = 0.01f

    private fun answer(times: Int, score: Float, lipGap: Float): Float {
        var shown = 0f
        repeat(times) { shown = tongue.update(score, lipGap, 33L) }
        return shown
    }

    @Test
    fun `sort quand le reseau est sur pendant un dixieme de seconde`() {
        assertEquals(0f, answer(3, 0.8f, openLips), delta)
        assertEquals(1f, answer(1, 0.8f, openLips), delta)
    }

    @Test
    fun `un eclair ne la sort pas`() {
        repeat(10) {
            assertEquals(0f, answer(3, 1f, openLips), delta)
            assertEquals(0f, answer(1, 0f, openLips), delta)
        }
    }

    @Test
    fun `il faut etre plus sur pour la sortir que pour la garder dehors`() {
        assertEquals(0f, answer(20, 0.6f, openLips), delta)
        answer(5, 0.9f, openLips)
        assertEquals(0.625f, answer(20, 0.6f, openLips), delta)
        assertEquals(0f, answer(1, 0.5f, openLips), delta)
    }

    @Test
    fun `levres fermees, il faut un reseau vraiment sur`() {
        assertEquals(0f, answer(20, 0.85f, closedLips), delta)
        assertEquals(1f, answer(5, 0.99f, closedLips), delta)
    }

    @Test
    fun `visage perdu, elle rentre et doit refaire ses preuves`() {
        answer(5, 0.9f, openLips)
        tongue.reset()
        assertEquals(0f, answer(1, 0.6f, openLips), delta)
        assertEquals(0f, answer(3, 0.9f, openLips), delta)
    }
}
