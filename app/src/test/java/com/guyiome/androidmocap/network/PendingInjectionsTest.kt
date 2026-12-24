package com.guyiome.androidmocap.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [PendingInjections] -- pur, testable en JVM. Une image toutes les 33 ms. */
class PendingInjectionsTest {

    private val pending = PendingInjections()
    private var now = 1_000L

    /** Propose [count] images et rend combien partent. */
    private fun offer(count: Int): Int = (1..count).count {
        now += 33
        pending.tryAdd(now)
    }

    @Test
    fun `VTube Studio repond a mesure -- toutes les images partent`() {
        repeat(100) {
            assertEquals(1, offer(1))
            pending.onAnswer(now)
        }
    }

    @Test
    fun `VTube Studio se bloque -- quatre images en attente au plus, les autres sont sautees`() {
        offer(1)
        pending.onAnswer(now)
        assertEquals(4, offer(300))
    }

    @Test
    fun `VTube Studio reprend -- une image part pour chaque reponse recue`() {
        offer(1)
        pending.onAnswer(now)
        offer(300)
        pending.onAnswer(now)
        assertEquals(1, offer(10))
        repeat(2) { pending.onAnswer(now) }
        assertEquals(2, offer(10))
    }

    @Test
    fun `recepteur qui ne repond jamais -- aucune limite, et jamais declare perdu`() {
        assertEquals(1_000, offer(1_000))
        assertFalse(pending.isStalled(now))
    }

    @Test
    fun `plus aucune reponse pendant plus de huit secondes -- connexion perdue`() {
        offer(1)
        pending.onAnswer(now)
        offer(4)
        val lastAnswer = now - 3 * 33 // la première des quatre images encore en attente
        assertFalse(pending.isStalled(lastAnswer + 8_000))
        assertTrue(pending.isStalled(lastAnswer + 8_001))
    }

    @Test
    fun `une reponse tardive remet le compte a zero`() {
        offer(1)
        pending.onAnswer(now)
        offer(4)
        now += 7_000
        pending.onAnswer(now)
        offer(1)
        assertFalse(pending.isStalled(now + 7_000))
    }

    @Test
    fun `sans rien envoyer -- visage absent -- le silence ne compte pas`() {
        offer(1)
        pending.onAnswer(now)
        assertFalse(pending.isStalled(now + 60_000))
        now += 60_000
        offer(4)
        assertFalse(pending.isStalled(now + 1_000))
    }
}
