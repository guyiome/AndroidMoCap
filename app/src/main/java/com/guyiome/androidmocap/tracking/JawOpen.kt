package com.guyiome.androidmocap.tracking

/** Écart des lèvres, en tailles de visage ([FaceFrame.scale]), sous lequel la bouche est fermée. */
private const val CLOSED_LIPS_GAP = 0.015f
private const val JAW_OPEN_PER_GAP = 2.06f

/** Écart des lèvres rapporté à la taille du visage, `null` sans visage. */
internal fun lipGap(landmarks: List<Pair<Float, Float>>, imageWidthPx: Int, imageHeightPx: Int): Float? {
    val frame = faceFrame(landmarks, imageWidthPx, imageHeightPx) ?: return null
    val toPx = pixelMapper(landmarks, imageWidthPx, imageHeightPx)
    return distance(toPx(LipLandmarkIndices.UPPER_LIP_INNER), toPx(LipLandmarkIndices.LOWER_LIP_INNER)) / frame.scale
}

/**
 * `jawOpen` lu sur l'écart entre les lèvres, rapporté à la taille du visage, à la place de celui de MediaPipe.
 *
 * MediaPipe le déduit de points à plat, et le perd quand la tête tourne : bouche grande ouverte, 57 % de face mais 15 % entre
 * 30 et 50°, et presque rien en parlant. Il l'ouvre aussi bouche fermée, joues gonflées ou visage couché dans l'image. Tourner la
 * tête resserre les largeurs, pas les hauteurs : cette mesure-ci reste la même sous tous les angles.
 *
 * Réglé et mesuré le 25 décembre 2026 sur quatre caméras filmant le même instant : accord avec la vue de face 0,79, contre 0,68.
 * ⚠️ Un sourire à pleines dents compte un peu comme une ouverture : les lèvres s'écartent sans la mâchoire.
 *
 * `null` si les landmarks manquent.
 */
internal fun jawOpenFromLips(landmarks: List<Pair<Float, Float>>, imageWidthPx: Int, imageHeightPx: Int): Float? {
    val gap = lipGap(landmarks, imageWidthPx, imageHeightPx) ?: return null
    return ((gap - CLOSED_LIPS_GAP) * JAW_OPEN_PER_GAP).coerceIn(0f, 1f)
}

/** Le même résultat, avec `jawOpen` lu sur les lèvres ([jawOpenFromLips]) ; inchangé si les landmarks manquent. */
internal fun correctJawOpen(face: FaceTrackingResult): FaceTrackingResult {
    val jawOpen = jawOpenFromLips(face.faceLandmarks, face.imageWidthPx, face.imageHeightPx) ?: return face
    return face.copy(blendshapes = face.blendshapes.map { if (it.name == "jawOpen") it.copy(score = jawOpen) else it })
}
