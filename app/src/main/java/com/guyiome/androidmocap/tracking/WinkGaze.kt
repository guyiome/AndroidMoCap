package com.guyiome.androidmocap.tracking

import kotlin.math.abs

/** Écart de fermeture entre les deux yeux qui commence un clin d'oeil, puis sous lequel il est fini. */
private const val WINK_STARTS = 0.3f
private const val WINK_ENDS = 0.2f

/**
 * Le réseau seul voit le clin un dixième de seconde avant qu'il soit sûr. Sans confirmation, il ne retient pas le regard plus
 * longtemps, et ne compte plus tant qu'il insiste : tête très tournée, il peut se tromper pendant des secondes.
 */
private const val EARLY_SIGN = 0.5f
private const val EARLY_SIGN_MS = 350L
private const val EARLY_SIGN_REST_MS = 300L

/** Regard d'avant le clin : les images d'il y a 100 à 500 ms, l'oeil n'ayant pas encore commencé à se fermer. */
private const val MEMORY_MS = 500L
private const val ONSET_MS = 100L

/** Le temps que le regard faussé se pose, et celui de rendre la main une fois l'oeil rouvert. */
private const val SETTLE_MS = 250L
private const val RELEASE_MS = 250L

/**
 * Regard pendant un clin d'oeil. Un oeil fermé fausse pour MediaPipe le regard des **deux** yeux : en fermant le gauche, ils partent
 * de 11° vers la droite de la personne (46 clins en direct) et d'une dizaine vers le bas (images filmées), et l'avatar louche
 * (C920, 26 décembre 2026).
 *
 * Le saut est absorbé : le regard reste où il était, puis suit les seuls mouvements de l'oeil ouvert. Rejoué sur ces 46 clins, il
 * ne se décale plus que de 1°. Pur, un seul fil.
 */
internal class WinkGaze {
    private class Sample(val timeMs: Long, val gaze: FloatArray)

    private val beforeWink = ArrayDeque<Sample>()
    private val settling = ArrayList<FloatArray>()
    private var timeMs = 0L
    private var startedMs = 0L
    private var endedMs = LONG_AGO

    /** Le regard au début du clin en cours, `null` hors d'un clin. */
    private var base: FloatArray? = null

    /** De combien le clin a déplacé le regard de l'oeil ouvert, une fois posé. */
    private var jump: FloatArray? = null
    private var leftIsClosed = false
    private var earlyIsArmed = true
    private var correction = FloatArray(4)
    private var correctionAtEnd = FloatArray(4)

    /** Visage perdu. */
    fun reset() {
        beforeWink.clear()
        base = null
        endedMs = LONG_AGO
        earlyIsArmed = true
        correction = FloatArray(4)
        correctionAtEnd = FloatArray(4)
    }

    /** [gaze] : voir [gazeOf]. [closure] : fermeture de l'oeil gauche moins celle du droit ; [early] : la même, vue par le réseau seul. */
    fun update(gaze: FloatArray, closure: Float, early: Float, elapsedMs: Long): FloatArray {
        timeMs += elapsedMs
        val wink = winkSide(closure, early)
        if (base != null && (wink == 0f || (wink > 0f) != leftIsClosed)) {
            base = null
            endedMs = timeMs
            correctionAtEnd = correction
            earlyIsArmed = abs(early) < WINK_STARTS
        }
        if (base == null && wink != 0f && beforeWink.isNotEmpty()) start(leftClosed = wink > 0f)

        val from = base
        correction = if (from == null) release(gaze) else follow(gaze, from)
        return FloatArray(4) { gaze[it] + correction[it] }
    }

    /** Positif : l'oeil gauche. Zéro : pas de clin d'oeil. */
    private fun winkSide(closure: Float, early: Float): Float {
        if (abs(early) < WINK_STARTS) earlyIsArmed = true
        if (abs(closure) > (if (base == null) WINK_STARTS else WINK_ENDS)) return closure
        val earlyCounts =
            if (base == null) earlyIsArmed && timeMs - endedMs > EARLY_SIGN_REST_MS else timeMs - startedMs < EARLY_SIGN_MS
        return if (abs(early) > EARLY_SIGN && earlyCounts) early else 0f
    }

    private fun start(leftClosed: Boolean) {
        val settled = beforeWink.filter { it.timeMs < timeMs - ONSET_MS }.ifEmpty { listOf(beforeWink.first()) }
        base = medianOf(settled.map { it.gaze })
        startedMs = timeMs
        leftIsClosed = leftClosed
        jump = null
        settling.clear()
    }

    private fun follow(gaze: FloatArray, from: FloatArray): FloatArray {
        val open = if (leftIsClosed) 2 else 0
        val sinceStart = timeMs - startedMs
        if (jump == null && sinceStart > ONSET_MS) {
            settling += gaze.copyOf()
            if (sinceStart >= SETTLE_MS) {
                val settled = medianOf(settling)
                jump = FloatArray(2) { settled[open + it] - from[open + it] }
            }
        }
        val absorbed = jump
        return FloatArray(4) { i ->
            val moved = if (absorbed == null) 0f else gaze[open + i % 2] - absorbed[i % 2] - from[open + i % 2]
            from[i] + moved - gaze[i]
        }
    }

    private fun release(gaze: FloatArray): FloatArray {
        val sinceEnd = timeMs - endedMs
        if (sinceEnd > RELEASE_MS) {
            while (beforeWink.isNotEmpty() && beforeWink.first().timeMs <= timeMs - MEMORY_MS) beforeWink.removeAt(0)
            beforeWink.addLast(Sample(timeMs, gaze.copyOf()))
        }
        val left = (1f - sinceEnd.toFloat() / RELEASE_MS).coerceIn(0f, 1f)
        return FloatArray(4) { correctionAtEnd[it] * left }
    }

    private fun medianOf(gazes: List<FloatArray>) = FloatArray(4) { i ->
        val sorted = gazes.map { it[i] }.sorted()
        (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
    }

    private companion object {
        const val LONG_AGO = -1_000_000L
    }
}
