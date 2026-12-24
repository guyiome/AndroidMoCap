package com.guyiome.androidmocap.tracking

/**
 * Indices dans le mesh 478 points de MediaPipe Face Landmarker, repris du modèle officiel
 * (`mediapipe/modules/face_geometry/data/canonical_face_model.obj`, vérifié le 23 décembre 2026) --
 * pas d'une déduction faite sur des coordonnées loggées.
 *
 * ⚠️ **Jusqu'au 23 décembre 2026, coins et milieu des lèvres étaient inversés ici** (0/17 pris pour
 * les coins). L'inversion avait été "confirmée sur device" le 11 août 2026 avec le téléphone tenu en
 * paysage : la rotation caméra étant fixe, le visage arrive alors couché dans l'image, et les coins
 * s'y retrouvent l'un au-dessus de l'autre. Ne jamais déduire un indice de la seule position de ses
 * coordonnées dans l'image sans tenir compte de la tenue du téléphone.
 *
 * "LEFT"/"RIGHT" = côté gauche/droit de l'image quand le visage y est droit et non mirroré.
 */
internal object LipLandmarkIndices {
    const val MOUTH_CORNER_LEFT = 61
    const val MOUTH_CORNER_RIGHT = 291
    const val UPPER_LIP_INNER = 13
    const val LOWER_LIP_INNER = 14

    // Repères d'échelle et d'inclinaison du recadrage : ni les yeux ni le haut du visage ne bougent
    // quand la bouche s'ouvre ou que la langue sort, contrairement à la bouche elle-même.
    const val EYE_OUTER_LEFT = 33
    const val EYE_OUTER_RIGHT = 263
    const val FOREHEAD_TOP = 10
    const val NOSE_BASE = 2

    /** Le plus grand indice référencé -- sert de garde-fou dans les fonctions ci-dessous. */
    val maxIndex: Int = maxOf(
        maxOf(MOUTH_CORNER_LEFT, MOUTH_CORNER_RIGHT, UPPER_LIP_INNER, LOWER_LIP_INNER),
        maxOf(EYE_OUTER_LEFT, EYE_OUTER_RIGHT, FOREHEAD_TOP, NOSE_BASE),
    )
}

/**
 * Côté minimal (px) sous lequel le visage est trop loin pour que la bouche soit lisible. Environ 7 cm
 * sur le visage, donc ~70 px à la distance d'usage normale en 640x480.
 */
internal const val MIN_MOUTH_CROP_SIZE_PX = 32f

// Toutes en proportion de l'écart entre les coins externes des yeux (~8,9 cm sur le visage de
// référence MediaPipe) : le carré va de juste sous le nez jusqu'au menton, avec de la marge de chaque
// côté des lèvres -- une langue tirée y tient entièrement, bouche ouverte comprise.
private const val CROP_SIDE_RATIO = 0.8f
private const val CROP_ABOVE_MOUTH_RATIO = 0.18f

/** Point le plus bas que peut atteindre une langue tirée : doit être dans l'image. */
private const val TONGUE_REACH_RATIO = 0.4f

/**
 * Ratio d'ouverture de bouche : distance entre lèvres internes, rapportée à la largeur de bouche.
 * Diagnostic croisé avec le score `jawOpen` brut de MediaPipe, même esprit que la comparaison EAR
 * géométrique/blendshape des yeux. Mesuré en pixels : les deux distances sont perpendiculaires, donc
 * faussées différemment par des coordonnées normalisées dès que l'image n'est pas carrée. `0f` si
 * les landmarks sont absents/trop courts, si les dimensions image sont inconnues ou si les coins de
 * bouche sont confondus.
 */
internal fun mouthOpennessRatio(
    landmarks: List<Pair<Float, Float>>,
    imageWidthPx: Int,
    imageHeightPx: Int,
): Float {
    if (landmarks.size <= LipLandmarkIndices.maxIndex) return 0f
    if (imageWidthPx <= 0 || imageHeightPx <= 0) return 0f
    val toPx = pixelMapper(landmarks, imageWidthPx, imageHeightPx)
    val mouthWidth = distance(toPx(LipLandmarkIndices.MOUTH_CORNER_LEFT), toPx(LipLandmarkIndices.MOUTH_CORNER_RIGHT))
    if (mouthWidth <= 0f) return 0f
    val lipGap = distance(toPx(LipLandmarkIndices.UPPER_LIP_INNER), toPx(LipLandmarkIndices.LOWER_LIP_INNER))
    return lipGap / mouthWidth
}

/**
 * Calcule le carré à découper autour de la bouche pour la détection de langue tirée, incliné et mis à
 * l'échelle par [FaceFrame] : une calibration faite dans une tenue du téléphone sert dans une autre.
 *
 * Pure -- ne touche à aucun `Bitmap`. `null` si le visage n'est pas exploitable ([faceFrame]), s'il est
 * trop loin ([MIN_MOUTH_CROP_SIZE_PX]) ou si la bouche ou la zone d'une langue tirée sort de l'image :
 * mieux vaut ne rien conclure que de comparer une image à moitié vide.
 */
internal fun mouthCrop(
    landmarks: List<Pair<Float, Float>>,
    imageWidthPx: Int,
    imageHeightPx: Int,
): FaceCrop? {
    val frame = faceFrame(landmarks, imageWidthPx, imageHeightPx) ?: return null
    val side = frame.scale * CROP_SIDE_RATIO
    if (side < MIN_MOUTH_CROP_SIZE_PX) return null

    val toPx = pixelMapper(landmarks, imageWidthPx, imageHeightPx)
    val cornerLeft = toPx(LipLandmarkIndices.MOUTH_CORNER_LEFT)
    val cornerRight = toPx(LipLandmarkIndices.MOUTH_CORNER_RIGHT)
    val mouth = midpoint(cornerLeft, cornerRight)
    val tongueReach = frame.point(mouth, across = 0f, down = frame.scale * TONGUE_REACH_RATIO)
    val visible = listOf(cornerLeft, cornerRight, tongueReach).all { (x, y) ->
        x >= 0f && x <= imageWidthPx && y >= 0f && y <= imageHeightPx
    }
    if (!visible) return null
    return frame.square(mouth, top = -frame.scale * CROP_ABOVE_MOUTH_RATIO, side = side)
}
