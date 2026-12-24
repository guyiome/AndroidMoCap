package com.guyiome.androidmocap.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [UdpSendFailures] -- pur, testable en JVM. */
class UdpSendFailuresTest {

    private val failures = UdpSendFailures()

    @Test
    fun `des echecs isoles ne comptent pas`() {
        (0L..10_000L step 500).forEach {
            assertFalse(failures.onFailed(it))
            failures.onSent()
        }
    }

    @Test
    fun `une seconde d'echecs d'affilee demande un socket neuf`() {
        assertFalse(failures.onFailed(1_000))
        assertFalse(failures.onFailed(1_999))
        assertTrue(failures.onFailed(2_000))
    }

    @Test
    fun `reseau toujours coupe -- un socket neuf par seconde, pas un par image`() {
        val fresh = (0L..10_000L step 33).count { failures.onFailed(it) }
        assertTrue("$fresh sockets en dix secondes", fresh in 9..10)
    }
}
