package com.guyiome.androidmocap.tracking

import com.guyiome.androidmocap.capabilities.DeviceCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [TrackingTierSelector] : fonctions pures, aucune dépendance Android. */
class TrackingTierSelectorTest {

    private val highEnd = DeviceCapabilities(mediaPerformanceClass = 31, cpuCoreCount = 8, totalRamMb = 8000) // >= S
    private val lowEnd = DeviceCapabilities(mediaPerformanceClass = 0, cpuCoreCount = 4, totalRamMb = 3000)

    @Test
    fun `appareil haut de gamme donne le palier STANDARD`() {
        val config = TrackingTierSelector.select(highEnd)
        assertEquals(TrackingTier.STANDARD, config.tier)
        assertTrue(config.preferGpuDelegate)
        assertEquals(30, config.targetFps)
    }

    @Test
    fun `appareil d'entree de gamme donne le palier COMPATIBLE, pas de delegue GPU`() {
        val config = TrackingTierSelector.select(lowEnd)
        assertEquals(TrackingTier.COMPATIBLE, config.tier)
        assertFalse(config.preferGpuDelegate)
        assertEquals(20, config.targetFps)
    }

    @Test
    fun `heuristique RAM-coeurs sans Media Performance Class declaree donne haut de gamme`() {
        // mediaPerformanceClass == 0 (API < 31 ou non renseigné) : on retombe sur l'heuristique
        // RAM/cœurs (>= 8 cœurs et >= 6 Go), voir DeviceCapabilities.looksHighEnd.
        val capabilities = DeviceCapabilities(mediaPerformanceClass = 0, cpuCoreCount = 8, totalRamMb = 6000)
        assertTrue(capabilities.looksHighEnd)
        assertEquals(TrackingTier.STANDARD, TrackingTierSelector.select(capabilities).tier)
    }

    @Test
    fun `override non nul court-circuite completement la selection automatique`() {
        // Même TierConfig que celui choisi automatiquement sur un autre appareil.
        assertEquals(TrackingTierSelector.select(lowEnd), TrackingTierSelector.select(highEnd, override = TrackingTier.COMPATIBLE))
        assertEquals(TrackingTierSelector.select(highEnd), TrackingTierSelector.select(lowEnd, override = TrackingTier.STANDARD))
    }

    @Test
    fun `override null se comporte comme l'absence de parametre (selection automatique)`() {
        for (capabilities in listOf(lowEnd, highEnd)) {
            assertEquals(TrackingTierSelector.select(capabilities), TrackingTierSelector.select(capabilities, override = null))
        }
    }

    @Test
    fun `un palier force est relu tel quel, et OPTIMAL, retire depuis, devient STANDARD`() {
        for (tier in TrackingTier.entries) assertEquals(tier, TrackingTierSelector.fromSavedName(tier.name))
        assertEquals(TrackingTier.STANDARD, TrackingTierSelector.fromSavedName("OPTIMAL"))
        assertNull(TrackingTierSelector.fromSavedName("INCONNU"))
    }

    @Test
    fun `seul un palier plus exigeant que l'automatique est signale`() {
        assertTrue(TrackingTierSelector.isMoreDemandingThanAutomatic(TrackingTier.STANDARD, lowEnd))
        assertFalse(TrackingTierSelector.isMoreDemandingThanAutomatic(TrackingTier.STANDARD, highEnd))
        assertFalse(TrackingTierSelector.isMoreDemandingThanAutomatic(TrackingTier.COMPATIBLE, lowEnd))
        assertFalse(TrackingTierSelector.isMoreDemandingThanAutomatic(TrackingTier.COMPATIBLE, highEnd))
    }
}
