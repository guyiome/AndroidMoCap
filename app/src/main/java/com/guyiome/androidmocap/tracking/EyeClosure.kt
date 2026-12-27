package com.guyiome.androidmocap.tracking

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** 0 sous [low], 1 au-dessus de [high], progressif entre les deux. */
internal fun ramp(value: Float, low: Float, high: Float): Float = ((value - low) / (high - low)).coerceIn(0f, 1f)

private const val OPEN_BELOW = 0.3f
private const val CLOSED_ABOVE = 0.55f

/** Au-delà de cet écart entre les deux yeux, ce peut être un clin d'oeil. */
private const val APART = 0.4f

/** Ce que doit cumuler un clin d'oeil : des secondes, multipliées par l'écart et par l'assurance que l'autre oeil est ouvert. */
private const val WINK_BUILDS_UP_TO = 0.08f
private const val WINK_ENDS_BELOW = 0.25f
private const val OTHER_EYE_SHUTS_ABOVE = 0.5f

/** Sans aucun signe de MediaPipe, un clin d'oeil met deux fois plus longtemps à se montrer. */
private const val UNSEEN_WINK_PACE = 0.5f
private const val UNSEEN_BELOW = 0.05f

/** Ce qui s'ajoute au score demandé, tête très tournée, levée ou baissée. */
private const val STRICTER_AT_EXTREMES = 0.5f

/** Un clignement : les deux yeux se ferment à la fois, et presque autant l'un que l'autre. */
private const val BLINK_ABOVE = 0.45f
private const val BLINK_ALIKE = 0.35f

/**
 * Un clignement que MediaPipe voit nettement : ses deux yeux descendent d'un coup, ce que ne fait pas un regard vers le bas. Le
 * réseau peut alors se contenter d'hésiter, comme dans une pièce sombre.
 */
private const val SUDDEN_ABOVE = 0.35f
private const val SUDDEN_RISE = 0.25f
private const val SUDDEN_WITHIN_MS = 150L
private const val SUDDEN_ALIKE = 0.4f
private const val NETWORK_HESITATES_ABOVE = 0.05f
private const val SUDDEN_MAX_YAW = 30f

/** Plus court, l'avatar rouvre avant d'avoir fini de fermer : l'appli qui reçoit lisse aussi les paupières. */
private const val BLINK_LASTS_MS = 120L

/** Images récentes où chercher le signe de MediaPipe, et dont on garde la valeur du milieu. */
private const val RECENT_FRAMES = 3

/** Au-delà, les images sont trop espacées : la valeur du milieu mangerait un clignement. */
private const val MAX_MEDIAN_INTERVAL_MS = 45L

/**
 * Fermeture de chaque oeil, de 0 à 1, d'après les scores du réseau des yeux.
 *
 * - **Les deux paupières bougent ensemble**, tant qu'un oeil fermé à côté d'un oeil grand ouvert n'a pas duré assez pour être un
 *   clin d'oeil. Jugés un par un, l'un des deux se fermait seul à tort 19 fois par minute ; 3 ainsi.
 * - **Un clignement passe tout de suite.** Il ne dure que deux ou trois images : attendre la valeur du milieu en perdait un sur dix et
 *   étouffait les autres. Les deux yeux fermés à la fois n'ont pas à attendre, et restent fermés un court instant. À l'arrivée,
 *   l'avatar ferme alors vraiment les yeux 3 fois sur 4, au lieu de 4 sur 10 (244 clignements en direct, 27 décembre 2026).
 * - **MediaPipe doit être d'accord.** De face il voit bien les paupières : chaque oeil demande un signe de sa part,
 *   sauf un clin d'oeil dont le réseau est vraiment sûr : vu d'en dessous, MediaPipe en ratait la moitié (41 et 59 % de justes sur un
 *   téléphone posé sous l'écran, 84 et 80 % ainsi, sans faux clin d'oeil de plus). De 20 à 28°, il
 *   rate trop de clins d'oeil, le réseau décide seul. Au-delà, il faut un signe sur l'oeil le plus proche de la caméra.
 * - **Plus la tête tourne, se lève ou se baisse, plus le réseau doit être sûr** : mieux vaut un clignement perdu qu'un oeil fermé à
 *   tort. Très tournée, l'oeil le plus loin suit l'autre : le nez ou la monture le cache à moitié.
 *
 * Réglé le 25 décembre 2026 sur une webcam que le réseau n'avait jamais vue, images assombries et floutées comme le soir, tête
 * tournée de 35 à 60° : yeux ouverts pris pour fermés 12,7 -> 3,9 %, contre un vrai clignement sur quatre perdu. De face, rien de
 * perdu. ⚠️ Réglé avec les poids actuels de `learned_eyes.bin` : à revoir s'ils changent.
 */
internal class EyeClosure {
    private var winkSum = 0f
    private var winkingEye = 0
    private var shut = false
    private var blinkRemainingMs = 0L
    private val recentScores = ArrayDeque<Pair<Float, Float>>()
    private val recentBlinks = ArrayDeque<Pair<Float, Float>>()
    private var clockMs = 0L

    /** Instant, puis fermeture vue par MediaPipe sur l'oeil le plus ouvert. */
    private val recentSigns = ArrayDeque<Pair<Long, Float>>()

    fun reset() {
        winkSum = 0f
        winkingEye = 0
        shut = false
        blinkRemainingMs = 0L
        recentScores.clear()
        recentBlinks.clear()
        recentSigns.clear()
    }

    /**
     * Rend (gauche, droit). [left], [right] : scores du réseau. [blinkLeft], [blinkRight] : `eyeBlink` de MediaPipe, sans sa valeur
     * au repos. [yaw] : voir [SeenAngles]. [pitchFromUsual] : écart à la hauteur habituelle de la tête, en degrés.
     */
    fun update(
        left: Float,
        right: Float,
        blinkLeft: Float,
        blinkRight: Float,
        yaw: Float,
        pitchFromUsual: Float,
        elapsedMs: Long,
    ): Pair<Float, Float> {
        recentBlinks.keepLast(blinkLeft to blinkRight)
        val signLeft = recentBlinks.maxOf { it.first }
        val signRight = recentBlinks.maxOf { it.second }

        val turned = abs(yaw)
        val extreme = max(ramp(turned, 22f, 40f), ramp(abs(pitchFromUsual), 10f, 22f)) * STRICTER_AT_EXTREMES
        val networkAlone = ramp(turned, 10f, 20f)
        val nearSign = if (yaw > 0f) signRight else signLeft
        val nearEyeAgrees = 1f - ramp(turned, 28f, 36f) * (1f - ramp(nearSign, 0.02f, 0.07f))
        val surelyLeft = surelyWinks(left, right)
        val surelyRight = surelyWinks(right, left)
        fun trusted(score: Float, sign: Float, surely: Float) =
            max(0f, (score - extreme) / (1f - extreme)) * maxOf(networkAlone, ramp(sign, 0.03f, 0.1f), surely) * nearEyeAgrees

        recentScores.keepLast(trusted(left, signLeft, surelyLeft) to trusted(right, signRight, surelyRight))
        val sudden = suddenBlink(min(left, right), blinkLeft, blinkRight, yaw, elapsedMs)
        if (blinks(sudden, elapsedMs)) return 1f to 1f
        val steady = recentScores.size == RECENT_FRAMES && elapsedMs < MAX_MEDIAN_INTERVAL_MS
        val scores = if (steady) recentScores.map { it.first }.middle() to recentScores.map { it.second }.middle() else recentScores.last()
        val unseen = max(surelyLeft, surelyRight) > 0.5f && max(signLeft, signRight) < UNSEEN_BELOW
        return lids(scores.first, scores.second, yaw, elapsedMs / 1000f, if (unseen) UNSEEN_WINK_PACE else 1f)
    }

    /** Vrai du début d'un clignement jusqu'à [BLINK_LASTS_MS] ; ensuite, les yeux suivent de nouveau les scores. */
    private fun blinks(sudden: Boolean, elapsedMs: Long): Boolean {
        blinkRemainingMs = max(0L, blinkRemainingMs - elapsedMs)
        val (left, right) = recentScores.last()
        val together = min(left, right) > BLINK_ABOVE && abs(left - right) < BLINK_ALIKE
        if (winkingEye == 0 && !shut && (together || sudden)) {
            blinkRemainingMs = BLINK_LASTS_MS
            winkSum = 0f
        }
        if (blinkRemainingMs == 0L) return false
        shut = true
        return true
    }

    private fun suddenBlink(bothScores: Float, blinkLeft: Float, blinkRight: Float, yaw: Float, elapsedMs: Long): Boolean {
        clockMs += elapsedMs
        val sign = min(blinkLeft, blinkRight)
        while (recentSigns.isNotEmpty() && recentSigns.first().first <= clockMs - SUDDEN_WITHIN_MS) recentSigns.removeAt(0)
        recentSigns.addLast(clockMs to sign)
        return sign > SUDDEN_ABOVE && sign - recentSigns.minOf { it.second } > SUDDEN_RISE &&
            abs(blinkLeft - blinkRight) < SUDDEN_ALIKE && bothScores > NETWORK_HESITATES_ABOVE && abs(yaw) < SUDDEN_MAX_YAW
    }

    /** Un oeil nettement fermé, l'autre grand ouvert. */
    private fun surelyWinks(score: Float, other: Float) = ramp(score, 0.6f, 0.8f) * (1f - ramp(other, 0.2f, 0.3f))

    private fun lids(leftScore: Float, rightScore: Float, yaw: Float, seconds: Float, winkPace: Float): Pair<Float, Float> {
        val surelyOpen = 1f - ramp(min(leftScore, rightScore), 0.03f, 0.1f)
        val follow = ramp(abs(yaw), 30f, 42f)
        val left = if (yaw > 0f) leftScore + (rightScore - leftScore) * follow else leftScore
        val right = if (yaw > 0f) rightScore else rightScore + (leftScore - rightScore) * follow
        val gap = left - right

        val winking = if (winkingEye > 0) left else right
        val other = if (winkingEye > 0) right else left
        if (winkingEye != 0 && (winking < WINK_ENDS_BELOW || other > OTHER_EYE_SHUTS_ABOVE)) {
            winkingEye = 0
            winkSum = 0f
        }
        if (winkingEye == 0) {
            winkSum = when {
                abs(gap) <= APART -> if (winkSum > 0f) max(0f, winkSum - seconds) else min(0f, winkSum + seconds)
                winkSum * gap < 0f -> gap * seconds * max(0.3f, surelyOpen) * winkPace
                else -> winkSum + gap * seconds * max(0.3f, surelyOpen) * winkPace
            }
            if (abs(winkSum) >= WINK_BUILDS_UP_TO) winkingEye = if (winkSum > 0f) 1 else -1
        }
        if (winkingEye != 0) {
            shut = true
            return if (winkingEye > 0) 1f to ramp(right, 0.3f, 0.8f) else ramp(left, 0.3f, 0.8f) to 1f
        }

        // Pas un clin d'oeil, ou pas encore : un oeil sûrement ouvert garde l'autre ouvert.
        val both = (left + right) / 2f * if (abs(gap) > APART) 1f - surelyOpen else 1f
        shut = both > if (shut) OPEN_BELOW else CLOSED_ABOVE
        val closed = if (shut) 1f else ramp(both, OPEN_BELOW, CLOSED_ABOVE)
        return closed to closed
    }

    private fun ArrayDeque<Pair<Float, Float>>.keepLast(value: Pair<Float, Float>) {
        addLast(value)
        if (size > RECENT_FRAMES) removeFirst()
    }

    private fun List<Float>.middle() = sorted()[size / 2]
}
