package com.guyiome.androidmocap.tracking

/**
 * Regard des deux yeux, chaque direction étant l'écart entre deux blendshapes opposés, de -1 à 1 : horizontal puis vertical de
 * l'oeil gauche, puis de l'oeil droit. Positif vers la gauche de la personne et vers le haut.
 */
private val GAZE_PAIRS = listOf(
    "eyeLookOutLeft" to "eyeLookInLeft",
    "eyeLookUpLeft" to "eyeLookDownLeft",
    "eyeLookInRight" to "eyeLookOutRight",
    "eyeLookUpRight" to "eyeLookDownRight",
)

internal fun gazeOf(blendshapes: List<BlendshapeScore>): FloatArray {
    val scores = blendshapes.associate { it.name to it.score }
    return FloatArray(GAZE_PAIRS.size) { i -> (scores[GAZE_PAIRS[i].first] ?: 0f) - (scores[GAZE_PAIRS[i].second] ?: 0f) }
}

/** Les mêmes blendshapes, dans le même ordre, avec ce regard. Ce que deux directions opposées ont en commun est gardé. */
internal fun withGaze(blendshapes: List<BlendshapeScore>, gaze: FloatArray): List<BlendshapeScore> {
    val scores = blendshapes.associate { it.name to it.score }
    val replaced = HashMap<String, Float>()
    GAZE_PAIRS.forEachIndexed { i, (positive, negative) ->
        val common = minOf(scores[positive] ?: 0f, scores[negative] ?: 0f)
        replaced[positive] = (common + gaze[i].coerceAtLeast(0f)).coerceAtMost(1f)
        replaced[negative] = (common + (-gaze[i]).coerceAtLeast(0f)).coerceAtMost(1f)
    }
    return blendshapes.map { shape -> replaced[shape.name]?.let { shape.copy(score = it) } ?: shape }
}

/** Les angles des yeux d'après les blendshapes corrigés : ceux de [FaceLandmarkerHelper] viennent des blendshapes bruts. */
internal fun withGazeAngles(face: FaceTrackingResult): FaceTrackingResult {
    if (face.blendshapes.isEmpty()) return face
    val (left, right) = FaceLandmarkerHelper.computeEyeGazeDegrees(face.blendshapes)
    return face.copy(leftEyeEulerDegrees = left, rightEyeEulerDegrees = right)
}
