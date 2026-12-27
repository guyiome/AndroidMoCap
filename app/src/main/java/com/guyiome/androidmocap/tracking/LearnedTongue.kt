package com.guyiome.androidmocap.tracking

/** De combien le réseau doit être plus sûr pour sortir la langue que pour la garder dehors, et pendant combien de temps. */
private const val EXTRA_TO_START = 0.15f
private const val START_AFTER_MS = 80L

/**
 * Langue tirée, de 0 à 1, d'après le score du réseau. Il s'allume à tort surtout **bouche fermée**, dans une image sombre ou floue,
 * alors qu'une langue tirée écarte presque toujours les lèvres : lèvres fermées, il doit être vraiment sûr. Et il doit l'être plus
 * longtemps pour commencer que pour continuer : à tort, ce n'est le plus souvent qu'un éclair.
 *
 * Webcam jamais apprise, images du soir : langue à tort 1,8 → 0,3 %, vraies langues vues 88 → 77 %, retard au départ compris
 * (26 décembre 2026). Un réseau réappris sur des images sombres ne faisait pas mieux.
 */
internal class LearnedTongue {
    private var isOut = false

    /** Depuis combien de temps le réseau est assez sûr pour commencer, négatif s'il ne l'est pas. */
    private var sureForMs = -1L

    fun reset() {
        isOut = false
        sureForMs = -1L
    }

    /** [lipGap] : voir [lipGap]. [elapsedMs] : depuis la réponse précédente du réseau. */
    fun update(score: Float, lipGap: Float, elapsedMs: Long): Float {
        val closed = 1f - ramp(lipGap, 0.02f, 0.06f)
        val value = ramp(score, GESTURE_OFF + 0.45f * closed, GESTURE_FULL + 0.23f * closed)
        val sure = ramp(
            score,
            GESTURE_OFF + EXTRA_TO_START + (0.45f - EXTRA_TO_START / 2) * closed,
            GESTURE_FULL + EXTRA_TO_START + (0.23f - EXTRA_TO_START) * closed,
        ) > 0.5f
        sureForMs = if (!sure) -1L else if (sureForMs < 0) 0L else sureForMs + elapsedMs
        isOut = value > 0.5f && (isOut || sureForMs >= START_AFTER_MS)
        return if (isOut) value else 0f
    }
}
