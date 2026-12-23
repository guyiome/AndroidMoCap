package com.guyiome.androidmocap.tracking

import com.guyiome.androidmocap.capabilities.DeviceCapabilities

/**
 * Palier de pipeline choisi automatiquement selon les capacités de l'appareil (voir [TrackingTierSelector]).
 *
 * Un troisième, `OPTIMAL`, confiait la caméra à ARCore, sans jamais envoyer sa pose de tête. Retiré le 23 décembre
 * 2026 : comparée à celle de MediaPipe sur les mêmes images, elle n'apportait rien en usage normal, pour presque
 * deux fois plus de processeur.
 */
enum class TrackingTier {
    /** Appareil haut de gamme : MediaPipe sur GPU. */
    STANDARD,

    /** Appareil d'entrée de gamme : MediaPipe sur processeur, même modèle et même image. */
    COMPATIBLE,
}

data class TierConfig(
    val tier: TrackingTier,
    /** true = on tente le délégué GPU (avec repli automatique CPU si indisponible, voir FaceLandmarkerHelper). */
    val preferGpuDelegate: Boolean,
    /** Au plus [CAMERA_FRAME_RATE] : au-delà, la moitié demandée en cas de chauffe ne sauterait plus aucune image. */
    val targetFps: Int,
)

object TrackingTierSelector {

    /**
     * Relit un palier forcé enregistré sous [name]. `OPTIMAL` devient [TrackingTier.STANDARD], le plus proche : le
     * laisser retomber sur l'automatique ferait passer certains téléphones du GPU au processeur sans le dire.
     * `null` pour un nom inconnu.
     */
    fun fromSavedName(name: String): TrackingTier? =
        if (name == "OPTIMAL") TrackingTier.STANDARD else TrackingTier.entries.firstOrNull { it.name == name }

    /**
     * [override], s'il est non nul, court-circuite complètement la sélection automatique --
     * utilisé pour forcer un palier depuis les réglages (voir `AdvancedSettingsScreen`,
     * `AppSettingsStore.tierOverride`), pensé comme outil de diagnostic/test (ex. forcer
     * `COMPATIBLE` sur un appareil haut de gamme, pour tester le calcul sur processeur sans
     * dépendre d'un second appareil), pas une fonctionnalité utilisateur
     * normale. Le `TierConfig` retourné pour un palier donné est le même qu'il soit choisi
     * automatiquement ou forcé -- seule la décision *quel* palier change.
     */
    fun select(capabilities: DeviceCapabilities, override: TrackingTier? = null): TierConfig {
        val tier = override ?: autoSelectTier(capabilities)
        return configFor(tier)
    }

    internal fun autoSelectTier(capabilities: DeviceCapabilities): TrackingTier =
        if (capabilities.looksHighEnd) TrackingTier.STANDARD else TrackingTier.COMPATIBLE

    /**
     * `true` si [tier] demande plus que ce que la sélection automatique choisirait pour ces [capabilities] : il
     * fonctionnera, mais peut chauffer ou ramer. Le sélecteur manuel le signale sans jamais l'interdire
     * ([AdvancedSettingsScreen][com.guyiome.androidmocap.ui.AdvancedSettingsScreen]).
     */
    fun isMoreDemandingThanAutomatic(tier: TrackingTier, capabilities: DeviceCapabilities): Boolean =
        tier == TrackingTier.STANDARD && autoSelectTier(capabilities) == TrackingTier.COMPATIBLE

    private fun configFor(tier: TrackingTier): TierConfig = when (tier) {
        TrackingTier.STANDARD -> TierConfig(
            tier = tier,
            preferGpuDelegate = true,
            targetFps = 30,
        )

        TrackingTier.COMPATIBLE -> TierConfig(
            tier = tier,
            preferGpuDelegate = false,
            targetFps = 20,
        )
    }
}
