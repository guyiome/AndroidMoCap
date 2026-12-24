package com.guyiome.androidmocap.tracking

import kotlin.math.hypot

/** Rapport écart des yeux / hauteur front-nez sur le visage de référence. */
private const val EYE_SPAN_TO_FOREHEAD_NOSE = 0.86f

/**
 * Carré à découper dans l'image, **aligné sur le visage et non sur l'image** : [topLeft] et [topRight] sont du côté du front,
 * [bottomLeft] du côté du menton, quelle que soit l'inclinaison de la tête ou la tenue du téléphone. En pixels image ; les
 * coins peuvent déborder du cadre. Le quatrième coin se déduit des trois autres.
 */
internal data class FaceCrop(
    val topLeft: Pair<Float, Float>,
    val topRight: Pair<Float, Float>,
    val bottomLeft: Pair<Float, Float>,
    val sizePx: Float,
)

/**
 * Inclinaison et taille du visage dans l'image, pour y découper des carrés ([FaceCrop]).
 *
 * - **Inclinaison** : celle de la ligne des yeux. Le découpage est donc le même en portrait, en paysage ou tête penchée :
 *   ce qui a été appris dans une tenue du téléphone sert dans une autre.
 * - **Échelle** ([scale], en pixels) : le plus grand de l'écart des yeux (se resserre quand la tête tourne) et de la hauteur
 *   front-nez (se resserre quand elle se baisse), jamais la taille de la bouche, qui change avec les gestes à lire.
 */
internal class FaceFrame(private val acrossX: Float, private val acrossY: Float, val scale: Float) {

    /** Point à [across] de [anchor] le long des yeux, et à [down] vers le menton. */
    fun point(anchor: Pair<Float, Float>, across: Float, down: Float): Pair<Float, Float> =
        // Vers le menton = le long des yeux, tourné d'un quart de tour horaire (y vers le bas dans une image).
        (anchor.first + acrossX * across - acrossY * down) to (anchor.second + acrossY * across + acrossX * down)

    /** Carré de côté [side], centré en largeur sur [anchor], dont le haut est à [top] vers le menton. */
    fun square(anchor: Pair<Float, Float>, top: Float, side: Float) = FaceCrop(
        topLeft = point(anchor, across = -side / 2f, down = top),
        topRight = point(anchor, across = side / 2f, down = top),
        bottomLeft = point(anchor, across = -side / 2f, down = top + side),
        sizePx = side,
    )
}

/** `null` si les landmarks sont absents ou trop courts, les dimensions inconnues ou les yeux confondus. */
internal fun faceFrame(landmarks: List<Pair<Float, Float>>, imageWidthPx: Int, imageHeightPx: Int): FaceFrame? {
    if (landmarks.size <= LipLandmarkIndices.maxIndex) return null
    if (imageWidthPx <= 0 || imageHeightPx <= 0) return null
    val toPx = pixelMapper(landmarks, imageWidthPx, imageHeightPx)
    val eyeLeft = toPx(LipLandmarkIndices.EYE_OUTER_LEFT)
    val eyeRight = toPx(LipLandmarkIndices.EYE_OUTER_RIGHT)
    val eyeSpan = distance(eyeLeft, eyeRight)
    if (eyeSpan <= 0f) return null
    val foreheadToNose = distance(toPx(LipLandmarkIndices.FOREHEAD_TOP), toPx(LipLandmarkIndices.NOSE_BASE))
    return FaceFrame(
        acrossX = (eyeRight.first - eyeLeft.first) / eyeSpan,
        acrossY = (eyeRight.second - eyeLeft.second) / eyeSpan,
        scale = maxOf(eyeSpan, foreheadToNose * EYE_SPAN_TO_FOREHEAD_NOSE),
    )
}

/** Des landmarks normalisés aux pixels : les distances sont faussées par une image qui n'est pas carrée. */
internal fun pixelMapper(
    landmarks: List<Pair<Float, Float>>,
    imageWidthPx: Int,
    imageHeightPx: Int,
): (Int) -> Pair<Float, Float> = { index ->
    val (x, y) = landmarks[index]
    (x * imageWidthPx) to (y * imageHeightPx)
}

internal fun distance(a: Pair<Float, Float>, b: Pair<Float, Float>): Float = hypot(a.first - b.first, a.second - b.second)

internal fun midpoint(a: Pair<Float, Float>, b: Pair<Float, Float>): Pair<Float, Float> =
    (a.first + b.first) / 2f to (a.second + b.second) / 2f
