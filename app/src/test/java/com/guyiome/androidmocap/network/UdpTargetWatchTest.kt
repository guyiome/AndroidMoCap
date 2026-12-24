package com.guyiome.androidmocap.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [UdpTargetWatch] -- pur, testable en JVM. */
class UdpTargetWatchTest {

    private val changes = mutableListOf<Boolean>()
    private val watch = UdpTargetWatch { changes += it }

    @Test
    fun `tant que rien n'est refuse, rien n'est signale`() {
        (0L..5_000L step 33).forEach { watch.onSent(it) }
        assertEquals(emptyList<Boolean>(), changes)
    }

    @Test
    fun `cible fermee -- signale une fois, nouvel essai trois secondes apres chaque refus`() {
        watch.onRefused(1_000)
        assertFalse(watch.shouldRetry(3_999))
        assertTrue(watch.shouldRetry(4_000))
        watch.onRefused(4_100)
        assertFalse(watch.shouldRetry(7_099))
        assertTrue(watch.shouldRetry(7_100))
        assertEquals(listOf(false), changes)
    }

    @Test
    fun `cible relancee -- signalee quand une seconde et demie d'envois passe sans refus`() {
        watch.onRefused(1_000)
        watch.onSent(4_000)
        watch.onSent(5_499)
        assertEquals(listOf(false), changes)
        watch.onSent(5_500)
        watch.onSent(9_000)
        assertEquals(listOf(false, true), changes)
    }

    @Test
    fun `refus pendant la verification -- toujours perdue, et la verification repart de zero`() {
        watch.onRefused(1_000)
        watch.onSent(4_000)
        watch.onRefused(5_000)
        watch.onSent(8_000)
        watch.onSent(9_400)
        assertEquals(listOf(false), changes)
        watch.onSent(9_500)
        assertEquals(listOf(false, true), changes)
    }

    @Test
    fun `reseau coupe -- un echec isole ne compte pas, une seconde d'echecs d'affilee oui`() {
        assertFalse(watch.onFailed(1_000))
        watch.onSent(1_033)
        assertFalse(watch.onFailed(1_066))
        assertFalse(watch.onFailed(2_065))
        assertTrue(watch.onFailed(2_066))
    }
}
