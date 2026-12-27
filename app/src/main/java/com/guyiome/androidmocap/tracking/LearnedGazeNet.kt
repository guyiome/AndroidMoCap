package com.guyiome.androidmocap.tracking

import kotlin.math.exp

private const val SIDE = 32
private val CHANNELS = intArrayOf(1, 16, 32, 48, 48)
private const val SEEN = 4 * 4 * 48
private const val EYE_FEATURES = 40
private const val HIDDEN = 40

/** Le réseau parle en dizaines de degrés, les blendshapes du regard valent 1 pour 30°. */
private const val BLENDSHAPE_PER_TEN_DEGREES = 1f / 3f

/**
 * Le regard, lu dans les deux vignettes des yeux et corrigé de celui de MediaPipe. Les reflets d'une lampe ou d'un écran dans des
 * lunettes décalent celui-ci de 5 à 13°, et il ne suit qu'un quart du mouvement en hauteur.
 *
 * Appris sur la vraie position d'un point que la personne suit des yeux, quatre caméras, lampe allumée ou non, avec et sans lunettes
 * (27 décembre 2026). Sur une étape jamais vue, avec lunettes et lampe : ROG Phone II 6,5/6,1 → 4,1/2,5° d'erreur (horizontal/vertical),
 * RedMagic sous l'écran 8,1/6,6 → 4,1/3,7°.
 *
 * ⚠️ Un seul visage, et une caméra placée autrement gagne moins. Les deux yeux vont ensemble : on ne peut plus loucher exprès.
 */
internal class LearnedGazeNet(private val weights: FloatArray) {
    private val convolutionWeights = CHANNELS.toList().zipWithNext { a, b -> (9 * a + 1) * b }.sum()
    private val eyeLayer = convolutionWeights
    private val hiddenLayer = eyeLayer + (SEEN + 1) * EYE_FEATURES
    private val outputLayer = hiddenLayer + (2 * EYE_FEATURES + 6 + 1) * HIDDEN
    private val gain = outputLayer + (HIDDEN + 1) * 3
    private val convolutions: SmallConvNet

    init {
        require(weights.size == gain + 2) { "${weights.size} poids au lieu de ${gain + 2}" }
        convolutions = SmallConvNet(weights.copyOfRange(0, convolutionWeights), SIDE, CHANNELS, extraInputs = 0, dense = intArrayOf())
    }

    /**
     * Vignettes normalisées, la gauche en miroir. [leftExtra] et [rightExtra] : les mêmes que pour le réseau des paupières.
     * [measured] : regard de MediaPipe, voir [gazeOf]. Rend le regard des deux yeux : vers la gauche de la personne, vers le haut.
     */
    fun run(left: FloatArray, right: FloatArray, leftExtra: FloatArray, rightExtra: FloatArray, measured: FloatArray): FloatArray {
        val leftSeen = positive(layer(convolutions.features(left), eyeLayer, EYE_FEATURES))
        val rightSeen = positive(layer(convolutions.features(right), eyeLayer, EYE_FEATURES))
        val toLeft = (measured[0] + measured[2]) / 2 / BLENDSHAPE_PER_TEN_DEGREES
        val up = (measured[1] + measured[3]) / 2 / BLENDSHAPE_PER_TEN_DEGREES
        // Chaque oeil se lit vers l'extérieur du visage : à gauche pour l'oeil gauche, à droite pour le droit.
        val byLeft = answer(leftSeen, rightSeen, leftExtra, toLeft, up)
        val byRight = answer(rightSeen, leftSeen, rightExtra, -toLeft, up)
        // L'oeil le plus sûr compte davantage : un reflet n'en gêne parfois qu'un.
        val leftTrust = exp(-2 * byLeft[2].coerceIn(-3f, 2f))
        val rightTrust = exp(-2 * byRight[2].coerceIn(-3f, 2f))
        val scale = BLENDSHAPE_PER_TEN_DEGREES / (leftTrust + rightTrust)
        return floatArrayOf(
            (byLeft[0] * leftTrust - byRight[0] * rightTrust) * scale,
            (byLeft[1] * leftTrust + byRight[1] * rightTrust) * scale,
        )
    }

    private fun answer(own: FloatArray, other: FloatArray, extra: FloatArray, outward: Float, up: Float): FloatArray {
        val hidden = positive(layer(own + other + extra + floatArrayOf(outward, up), hiddenLayer, HIDDEN))
        val y = layer(hidden, outputLayer, 3)
        y[0] += outward * weights[gain]
        y[1] += up * weights[gain + 1]
        return y
    }

    /** Couche dense : poids [entrée][sortie] à partir de [start], puis un biais par sortie. */
    private fun layer(x: FloatArray, start: Int, size: Int): FloatArray {
        val bias = start + x.size * size
        val y = weights.copyOfRange(bias, bias + size)
        for (i in x.indices) {
            val a = x[i]
            if (a != 0f) for (j in 0 until size) y[j] += a * weights[start + i * size + j]
        }
        return y
    }

    private fun positive(x: FloatArray) = x.also { for (i in it.indices) if (it[i] < 0f) it[i] = 0f }
}
