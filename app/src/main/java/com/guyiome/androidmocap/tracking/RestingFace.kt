package com.guyiome.androidmocap.tracking

/** Durée de la mesure, en images : une seconde. Assez pour qu'un clignement ou un mot n'y change rien. */
internal const val REST_FRAMES = 30

/** Au-delà, ce n'est plus un visage au repos : retirer davantage effacerait l'expression. */
private const val MAX_REST = 0.5f

/** Le regard dépend de ce qu'on regarde, pas du visage : pas de repos à retirer. */
private const val GAZE_PREFIX = "eyeLook"

/** [value] sans ce qu'il vaut au repos, toujours de 0 à 1. */
internal fun withoutRest(value: Float, rest: Float): Float {
    val removed = rest.coerceIn(0f, MAX_REST)
    return ((value - removed) / (1f - removed)).coerceIn(0f, 1f)
}

/**
 * Ce que valent [count] mesures au repos : la valeur du milieu sur les [REST_FRAMES] images qui suivent [start]. [start] vient de
 * n'importe quel fil, [observe] du seul fil d'analyse.
 */
internal class RestMeter(private val count: Int) {
    @Volatile private var requested = false
    private var measuring = false
    private val samples = ArrayList<FloatArray>(REST_FRAMES)

    /** `null` tant qu'aucune mesure n'est finie. Une nouvelle mesure ne remplace l'ancienne qu'une fois terminée. */
    var rest: FloatArray? = null
        private set

    fun start() {
        requested = true
    }

    fun observe(values: FloatArray) {
        if (requested) {
            requested = false
            measuring = true
            samples.clear()
        }
        if (!measuring) return
        samples += values.copyOf()
        if (samples.size < REST_FRAMES) return
        rest = FloatArray(count) { i -> samples.map { it[i] }.sorted()[samples.size / 2] }
        measuring = false
        samples.clear()
    }
}

/**
 * Visage au repos, retenu à la « Mise à zéro » et retiré ensuite de chaque blendshape : détendu, l'avatar l'est aussi, et ses deux
 * côtés partent du même point.
 *
 * Un visage détendu ne vaut jamais zéro pour MediaPipe, ni la même chose des deux côtés : il voit toujours l'oeil gauche plus fermé
 * et plus plissé, même dans une image en miroir (`eyeSquint` 43 contre 28, dont 8 de sa part et 6 du visage filmé, mesuré le
 * 25 décembre 2026).
 */
internal class RestingFace {
    private var names = emptyList<String>()
    private var meter = RestMeter(0)
    @Volatile private var requested = false

    /** À appeler visage détendu, regard droit devant. */
    fun measure() {
        requested = true
    }

    /** Les mêmes blendshapes, dans le même ordre, sans leur valeur au repos. Inchangés tant que rien n'est mesuré. */
    fun apply(blendshapes: List<BlendshapeScore>): List<BlendshapeScore> {
        if (blendshapes.isEmpty()) return blendshapes // visage perdu : le repos retenu servira à son retour
        if (blendshapes.size != names.size) {
            names = blendshapes.map { it.name }
            meter = RestMeter(names.size)
        }
        if (requested) {
            requested = false
            meter.start()
        }
        meter.observe(FloatArray(blendshapes.size) { blendshapes[it].score })
        val rest = meter.rest ?: return blendshapes
        return blendshapes.mapIndexed { i, shape ->
            if (shape.name.startsWith(GAZE_PREFIX)) shape else shape.copy(score = withoutRest(shape.score, rest[i]))
        }
    }
}
