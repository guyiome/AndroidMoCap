package com.guyiome.androidmocap.tracking

import kotlin.math.abs

/** 0 sous [low], 1 au-dessus de [high], progressif entre les deux. */
internal fun ramp(value: Float, low: Float, high: Float): Float = ((value - low) / (high - low)).coerceIn(0f, 1f)

private const val OPEN_BELOW = 0.3f
private const val CLOSED_ABOVE = 0.8f

/** Sous ce score, un oeil bien fermé est considéré comme rouvert. */
private const val REOPENED_BELOW = 0.25f

private const val FAR_EYE_FOLLOWS_FROM = 30f
private const val FAR_EYE_FOLLOWS_FULLY = 42f

/**
 * Fermeture de chaque oeil, de 0 à 1, d'après les scores du réseau des yeux.
 *
 * - **Un oeil bien fermé le reste** tant que le réseau n'est pas sûr qu'il s'est rouvert. Bouche ouverte, son score baisse et a
 *   des creux : mesuré le 24 décembre 2026, un clin d'oeil tenu lâchait 27 fois par minute, 4 avec cette règle.
 * - **Tête très tournée, l'oeil le plus loin suit l'autre** : le nez ou la monture le cache à moitié. Pas avant 30°, sinon un
 *   clin d'oeil tête tournée disparaît.
 */
internal class EyeClosure {
    private var leftShut = false
    private var rightShut = false

    fun reset() {
        leftShut = false
        rightShut = false
    }

    /** Rend (gauche, droit). [yaw] : voir [SeenAngles]. */
    fun update(left: Float, right: Float, yaw: Float): Pair<Float, Float> {
        leftShut = left > if (leftShut) REOPENED_BELOW else CLOSED_ABOVE
        rightShut = right > if (rightShut) REOPENED_BELOW else CLOSED_ABOVE
        val leftClosed = if (leftShut) 1f else ramp(left, OPEN_BELOW, CLOSED_ABOVE)
        val rightClosed = if (rightShut) 1f else ramp(right, OPEN_BELOW, CLOSED_ABOVE)
        val follow = ramp(abs(yaw), FAR_EYE_FOLLOWS_FROM, FAR_EYE_FOLLOWS_FULLY)
        return if (yaw > 0f) {
            leftClosed + (rightClosed - leftClosed) * follow to rightClosed
        } else {
            leftClosed to rightClosed + (leftClosed - rightClosed) * follow
        }
    }
}
