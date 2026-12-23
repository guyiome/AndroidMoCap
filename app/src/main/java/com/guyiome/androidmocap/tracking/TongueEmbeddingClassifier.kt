package com.guyiome.androidmocap.tracking

import kotlin.math.sqrt

/**
 * Étage 3 de la cascade de détection de la langue tirée : classement de l'image de la bouche par un
 * petit modèle linéaire, appris sur les exemples de la calibration personnelle. Pur -- ne connaît ni
 * `ImageEmbedder` ni `Bitmap`, prend un `FloatArray` déjà calculé en entrée.
 *
 * ⚠️ **Remplace le 23 décembre 2026 la comparaison à deux moyennes** ("langue dehors"/"langue
 * rentrée", similarité cosinus). Une moyenne garde ce qui domine dans l'image, c'est-à-dire
 * l'ouverture de la bouche, pas la langue : bouche grande ouverte sans langue, le score montait
 * **avec** l'ouverture (mesuré sur device). Le modèle linéaire, lui, voit des bouches ouvertes des deux
 * côtés et apprend ce qui les sépare.
 */
internal enum class TongueEmbeddingClassification { TONGUE_OUT, TONGUE_IN, UNDECIDED }

/** Modèle appris par [trainTongueClassifier] : `score = weights · embedding + bias`. */
internal class TongueClassifier(val weights: FloatArray, val bias: Float)

/**
 * Score d'un embedding : vers +1 langue dehors, vers -1 langue rentrée. `null` si la taille ne
 * correspond pas à celle apprise -- fonction totale, appelée dans le chemin de tracking, ne doit
 * jamais faire planter le pipeline.
 */
internal fun TongueClassifier.score(embedding: FloatArray): Float? {
    if (embedding.size != weights.size) return null
    var sum = bias
    for (i in embedding.indices) sum += weights[i] * embedding[i]
    return sum
}

/** Score minimal, dans un sens ou dans l'autre, pour trancher plutôt que renvoyer `UNDECIDED`. Au milieu
 *  de la plage (0,2 à 0,3) sans aucune fausse détection sur les calibrations qui ont servi à régler [RIDGE]. */
internal const val DEFAULT_CLASSIFICATION_MARGIN = 0.25f

/** Un score ambigu ou absent ne force jamais une classe -- même discipline que le reste de la cascade. */
internal fun classifyTongueScore(score: Float?, margin: Float = DEFAULT_CLASSIFICATION_MARGIN): TongueEmbeddingClassification = when {
    score == null -> TongueEmbeddingClassification.UNDECIDED
    score > margin -> TongueEmbeddingClassification.TONGUE_OUT
    score < -margin -> TongueEmbeddingClassification.TONGUE_IN
    else -> TongueEmbeddingClassification.UNDECIDED
}

/**
 * Exemples gardés par phase, répartis sur toute sa durée : des images successives se ressemblent, en
 * garder plus n'apprend rien et l'entraînement coûte le cube de leur nombre.
 */
internal const val MAX_TRAINING_SAMPLES_PER_PHASE = 80

/**
 * En dessous, la pose est refusée : chaque phase pèse autant qu'une autre, donc quelques images prises au
 * mauvais moment suffiraient à fausser le modèle. Une pose bien cadrée en donne une centaine ; il n'en
 * reste que quelques-unes quand le visage sort de l'image ([mouthCrop]).
 */
internal const val MIN_TRAINING_SAMPLES_PER_PHASE = 15

/**
 * Force de la régularisation, en proportion de la dispersion des exemples -- indépendante de
 * l'échelle des embeddings. Empêche le modèle d'apprendre par cœur l'éclairage du moment : il y a bien
 * plus de dimensions (~1000) que d'exemples. Choisie le 23 décembre 2026 sur deux calibrations réelles du
 * même utilisateur, en apprenant sur l'une et en vérifiant sur l'autre : à force égale de détection,
 * c'est celle qui prend le moins souvent une langue rentrée pour une langue (0,003 et 0,01 en laissent
 * passer).
 */
private const val RIDGE = 0.03

/** Dispersion, relative à la moyenne, sous laquelle les exemples sont considérés identiques. */
private const val MIN_RELATIVE_SPREAD = 1e-9

/**
 * Apprend à séparer [tongueOut] de tout le reste ([tongueIn] et [mouthOpen], langue rentrée dans les
 * deux cas) : régression linéaire régularisée, résolue sur les exemples (forme duale) plutôt que sur
 * les dimensions. Chaque camp pèse autant, et chaque phase autant dans son camp : une phase plus longue
 * ou plus riche en images ne tire pas la décision vers elle.
 *
 * `null` si une phase a trop peu d'exemples ([MIN_TRAINING_SAMPLES_PER_PHASE]) : sans bouche ouverte
 * langue rentrée, par exemple, le modèle retomberait dans le défaut qu'il corrige.
 */
internal fun trainTongueClassifier(
    tongueOut: List<FloatArray>,
    tongueIn: List<FloatArray>,
    mouthOpen: List<FloatArray>,
): TongueClassifier? {
    if (listOf(tongueOut, tongueIn, mouthOpen).any { it.size < MIN_TRAINING_SAMPLES_PER_PHASE }) return null
    val dimension = tongueOut.first().size
    if (dimension == 0 || (tongueOut + tongueIn + mouthOpen).any { it.size != dimension }) return null

    val samples = mutableListOf<FloatArray>()
    val targets = mutableListOf<Double>()
    val sampleWeights = mutableListOf<Double>()
    fun add(phase: List<FloatArray>, target: Double, phaseWeight: Double) {
        val kept = phase.spreadSample(MAX_TRAINING_SAMPLES_PER_PHASE)
        kept.forEach {
            samples += it
            targets += target
            sampleWeights += phaseWeight / kept.size
        }
    }
    add(tongueOut, target = 1.0, phaseWeight = 0.5)
    add(tongueIn, target = -1.0, phaseWeight = 0.25)
    add(mouthOpen, target = -1.0, phaseWeight = 0.25)
    val count = samples.size

    // Moyenne pondérée retirée partout ; celle des cibles est nulle par construction des poids.
    val mean = DoubleArray(dimension)
    for (s in 0 until count) for (d in 0 until dimension) mean[d] += sampleWeights[s] * samples[s][d]
    val centered = Array(count) { s -> DoubleArray(dimension) { d -> samples[s][d] - mean[d] } }

    val gram = Array(count) { DoubleArray(count) }
    var spread = 0.0
    for (i in 0 until count) {
        for (j in 0..i) {
            var dot = 0.0
            for (d in 0 until dimension) dot += centered[i][d] * centered[j][d]
            gram[i][j] = dot
            gram[j][i] = dot
        }
        spread += sampleWeights[i] * gram[i][i]
    }
    // Relatif à la taille des embeddings : des exemples tous identiques laissent un résidu d'arrondi,
    // jamais un zéro exact. Écrit à l'envers pour refuser aussi une valeur non finie, qui se propagerait à
    // tout le modèle.
    val meanEnergy = mean.sumOf { it * it }
    if (!(spread > MIN_RELATIVE_SPREAD * meanEnergy)) return null
    for (i in 0 until count) gram[i][i] += RIDGE * spread / sampleWeights[i]

    val dual = solveSymmetricPositive(gram, targets.toDoubleArray()) ?: return null
    val weights = DoubleArray(dimension)
    for (s in 0 until count) for (d in 0 until dimension) weights[d] += dual[s] * centered[s][d]
    var bias = 0.0
    for (d in 0 until dimension) bias -= weights[d] * mean[d]
    return TongueClassifier(FloatArray(dimension) { weights[it].toFloat() }, bias.toFloat())
}

/** Au plus [max] éléments, pris à intervalle régulier sur toute la liste. */
private fun <T> List<T>.spreadSample(max: Int): List<T> =
    if (size <= max) this else List(max) { this[it * size / max] }

/** Résout `matrix · x = target` par Cholesky ; `null` si la matrice n'est pas définie positive. */
private fun solveSymmetricPositive(matrix: Array<DoubleArray>, target: DoubleArray): DoubleArray? {
    val n = target.size
    val lower = Array(n) { DoubleArray(n) }
    for (i in 0 until n) {
        for (j in 0..i) {
            var sum = matrix[i][j]
            for (k in 0 until j) sum -= lower[i][k] * lower[j][k]
            if (i == j) {
                if (!(sum > 0.0)) return null
                lower[i][i] = sqrt(sum)
            } else {
                lower[i][j] = sum / lower[j][j]
            }
        }
    }
    val x = target.copyOf()
    for (i in 0 until n) {
        for (k in 0 until i) x[i] -= lower[i][k] * x[k]
        x[i] /= lower[i][i]
    }
    for (i in n - 1 downTo 0) {
        for (k in i + 1 until n) x[i] -= lower[k][i] * x[k]
        x[i] /= lower[i][i]
    }
    return x
}
