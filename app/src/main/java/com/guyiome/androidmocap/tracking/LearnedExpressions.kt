package com.guyiome.androidmocap.tracking

import kotlin.math.exp

/**
 * Ce que lit le réseau du bas du visage, dans l'ordre de ses sorties. Gauche et droite de la personne.
 *
 * Appris mais pas utilisés : [JAW_OPEN], que MediaPipe lit déjà bien, [JAW_FORWARD] et [NOSE_WRINKLE], pas assez fiables.
 */
internal enum class LearnedGesture {
    TONGUE_OUT, LEFT_CHEEK, RIGHT_CHEEK, PUCKER, SMILE, JAW_OPEN, MOUTH_LEFT, MOUTH_RIGHT, JAW_FORWARD, LIP_ROLL, NOSE_WRINKLE
}

/**
 * Scores bruts des réseaux, de 0 à 1. [mouth] suit l'ordre de [LearnedGesture] ; `null` quand rien de neuf n'est arrivé depuis
 * l'image précédente, le bas du visage étant lu sur un autre fil.
 */
internal class LearnedFaceScores(
    val leftEye: Float,
    val rightEye: Float,
    /** `eyeBlink` de MediaPipe, tel que le réseau l'a reçu. */
    val blinkLeft: Float,
    val blinkRight: Float,
    val mouth: FloatArray?,
    /** Regard lu par [LearnedGazeNet] : vers la gauche de la personne, puis vers le haut, 1 pour 30°. `null` : garder MediaPipe. */
    val gaze: FloatArray? = null,
)

/** En attendant la première mesure : réseau gauche et droit, `eyeBlink` gauche et droit, hauteur de la tête en degrés. */
private val USUAL_EYE_REST = floatArrayOf(0f, 0f, 0.05f, 0.05f, 5f)

/** Lissage des yeux par cran, en millisecondes. */
internal val EYE_SMOOTHING_MS = listOf(25f, 45f, 70f, 100f, 140f)
internal const val DEFAULT_EYE_SMOOTHING_LEVEL = 2

/** Un oeil se ferme plus vite qu'il ne s'ouvre, comme en vrai : même bien lissé, un clignement bref ne se perd pas. */
private const val EYE_CLOSING_SPEEDUP = 0.6f
private const val MOUTH_SMOOTHING_MS = 70f
private const val GAZE_SMOOTHING_MS = 50f

/** Part laissée aux gestes que MediaPipe voit aussi : son propre score reste maître de l'intensité maximale. */
private const val SHARED_GESTURE_GAIN = 0.8f

/** Blendshapes que ces réseaux rendent fiables, contrairement à MediaPipe seul (voir [BlendshapeCatalog.unreliable]). */
internal val LEARNED_RELIABLE_BLENDSHAPES = setOf("cheekPuff", "tongueOut")

/**
 * Remplace, dans les blendshapes de MediaPipe, ceux que les réseaux de [LearnedFaceTracker] lisent mieux : yeux, joues, langue,
 * moue, et dans une moindre mesure sourire, bouche de côté et lèvre rentrée. Pur, un seul fil. À placer avant le mode miroir :
 * gauche et droite sont celles de la personne.
 *
 * ⚠️ Appris le 23 et le 24 décembre 2026 sur **un seul visage** : à confirmer sur d'autres avant de l'activer par défaut.
 */
internal class LearnedExpressions {
    private val eyes = EyeClosure()
    private val winkGaze = WinkGaze()
    private val tongue = LearnedTongue()

    /** Yeux ouverts : ce que rendent le réseau et MediaPipe, et la hauteur de la tête. Dépend de la lumière et de la caméra. */
    private val eyeRest = RestMeter(USUAL_EYE_REST.size).apply { start() }

    /** Regard droit devant, mesuré seulement à la « Mise à zéro » : ailleurs, rien ne dit où la personne regarde. */
    private val straightAhead = RestMeter(2)
    private var gaze: FloatArray? = null
    private var leftEye = 0f
    private var rightEye = 0f
    private val mouth = FloatArray(LearnedGesture.entries.size)
    private val target = FloatArray(LearnedGesture.entries.size)
    private var previous = FloatArray(LearnedGesture.entries.size)
    private var beforePrevious = FloatArray(LearnedGesture.entries.size)
    private var sinceMouthMs = 0L

    /** À la « Mise à zéro », et une première fois de lui-même. */
    fun measureRest() {
        eyeRest.start()
        straightAhead.start()
    }

    /** Visage perdu : rien ne doit rester figé, ni ressurgir à son retour. */
    fun reset() {
        eyes.reset()
        winkGaze.reset()
        gaze = null
        tongue.reset()
        sinceMouthMs = 0L
        leftEye = 0f
        rightEye = 0f
        listOf(mouth, target, previous, beforePrevious).forEach { it.fill(0f) }
    }

    /** Rend les mêmes blendshapes dans le même ordre, puis `tongueOut`, que MediaPipe n'a pas. [lipGap] : voir [lipGap]. */
    fun apply(
        scores: LearnedFaceScores,
        blendshapes: List<BlendshapeScore>,
        seen: SeenAngles,
        lipGap: Float,
        elapsedMs: Long,
        eyeSmoothingLevel: Int = DEFAULT_EYE_SMOOTHING_LEVEL,
    ): List<BlendshapeScore> {
        val raw = blendshapes.associate { it.name to it.score }
        fun score(name: String) = raw[name] ?: 0f
        val elapsed = elapsedMs.coerceIn(1L, 200L).toFloat()

        eyeRest.observe(floatArrayOf(scores.leftEye, scores.rightEye, scores.blinkLeft, scores.blinkRight, seen.pitch))
        val (restLeft, restRight, restBlinkLeft, restBlinkRight, usualPitch) = eyeRest.rest ?: USUAL_EYE_REST
        val seenLeft = withoutRest(scores.leftEye, restLeft)
        val seenRight = withoutRest(scores.rightEye, restRight)
        val (left, right) = eyes.update(
            left = seenLeft,
            right = seenRight,
            blinkLeft = withoutRest(scores.blinkLeft, restBlinkLeft),
            blinkRight = withoutRest(scores.blinkRight, restBlinkRight),
            yaw = seen.yaw,
            pitchFromUsual = seen.pitch - usualPitch,
            elapsedMs = elapsed.toLong(),
        )
        val eyeMs = EYE_SMOOTHING_MS[(eyeSmoothingLevel - 1).coerceIn(EYE_SMOOTHING_MS.indices)]
        leftEye = smoothEye(leftEye, left, elapsed, eyeMs)
        rightEye = smoothEye(rightEye, right, elapsed, eyeMs)

        // Sans réponse neuve, le geste en cours tient. Se fier à la dernière reçue, même isolée, faisait lâcher la langue 14 fois au
        // lieu de 8 sur une séance rejouée à une réponse toutes les deux images (ROG Phone II, 24 décembre 2026).
        sinceMouthMs += elapsed.toLong()
        scores.mouth?.let {
            updateMouthTargets(it, lipGap, sinceMouthMs)
            sinceMouthMs = 0L
        }
        for (i in mouth.indices) mouth[i] = smooth(mouth[i], target[i], elapsed, MOUTH_SMOOTHING_MS)

        // Yeux ouverts pour le réseau : la moitié du score de MediaPipe garde les paupières mi-closes. Le même des deux côtés,
        // celui de l'oeil le plus ouvert : téléphone couché, MediaPipe voit un oeil plus fermé et plus plissé que l'autre. Ce
        // n'est pas le visage : l'écart ne suit pas une image en miroir, et change d'oeil quand on retourne le téléphone.
        val halfClosed = minOf(score("eyeBlinkLeft"), score("eyeBlinkRight")) / 2
        val squint = minOf(score("eyeSquintLeft"), score("eyeSquintRight"))
        val blinkLeft = maxOf(leftEye, halfClosed)
        val blinkRight = maxOf(rightEye, halfClosed)
        val replaced = mapOf(
            "eyeBlinkLeft" to blinkLeft,
            "eyeBlinkRight" to blinkRight,
            "eyeSquintLeft" to squint,
            "eyeSquintRight" to squint,
            "cheekPuff" to maxOf(gesture(LearnedGesture.LEFT_CHEEK), gesture(LearnedGesture.RIGHT_CHEEK)),
            "mouthPucker" to maxOf(score("mouthPucker"), gesture(LearnedGesture.PUCKER)),
            "mouthSmileLeft" to shared(score("mouthSmileLeft"), LearnedGesture.SMILE),
            "mouthSmileRight" to shared(score("mouthSmileRight"), LearnedGesture.SMILE),
            "mouthLeft" to shared(score("mouthLeft"), LearnedGesture.MOUTH_LEFT),
            "mouthRight" to shared(score("mouthRight"), LearnedGesture.MOUTH_RIGHT),
            "mouthRollLower" to shared(score("mouthRollLower"), LearnedGesture.LIP_ROLL),
        )
        val gaze = winkGaze.update(scores.gaze?.let { steady(it, elapsed) } ?: gazeOf(blendshapes), blinkLeft - blinkRight, seenLeft - seenRight, elapsed.toLong())
        return withGaze(blendshapes.map { shape -> replaced[shape.name]?.let { shape.copy(score = it) } ?: shape }, gaze) +
            BlendshapeScore("tongueOut", gesture(LearnedGesture.TONGUE_OUT))
    }

    /** Le regard appris, lissé et recentré, pour les deux yeux à la fois. */
    private fun steady(seen: FloatArray, elapsedMs: Float): FloatArray {
        straightAhead.observe(seen)
        val before = gaze ?: seen
        val now = FloatArray(2) { smooth(before[it], seen[it], elapsedMs, GAZE_SMOOTHING_MS) }
        gaze = now
        val center = straightAhead.rest
        return FloatArray(4) { i -> now[i % 2] - (center?.get(i % 2) ?: 0f) }
    }

    /** Valeur du milieu sur les trois dernières réponses : une image isolée ne déclenche rien. */
    private fun updateMouthTargets(scores: FloatArray, lipGap: Float, elapsedMs: Long) {
        for (i in target.indices) {
            val middle = middleOf(scores[i], previous[i], beforePrevious[i])
            target[i] = if (i == LearnedGesture.TONGUE_OUT.ordinal) {
                tongue.update(middle, lipGap, elapsedMs)
            } else {
                ramp(middle, GESTURE_OFF, GESTURE_FULL)
            }
        }
        val recycled = beforePrevious
        beforePrevious = previous
        previous = scores.copyInto(recycled)
    }

    private fun gesture(gesture: LearnedGesture) = mouth[gesture.ordinal]
    private fun shared(score: Float, gesture: LearnedGesture) = maxOf(score, gesture(gesture) * SHARED_GESTURE_GAIN)

    private fun smoothEye(value: Float, target: Float, elapsedMs: Float, smoothingMs: Float) =
        smooth(value, target, elapsedMs, if (target > value) smoothingMs * EYE_CLOSING_SPEEDUP else smoothingMs)

    private fun smooth(value: Float, target: Float, elapsedMs: Float, smoothingMs: Float) =
        value + (target - value) * (1f - exp(-elapsedMs / smoothingMs))

    private fun middleOf(a: Float, b: Float, c: Float) = maxOf(minOf(a, b), minOf(maxOf(a, b), c))
}

internal const val GESTURE_OFF = 0.35f
internal const val GESTURE_FULL = 0.75f
