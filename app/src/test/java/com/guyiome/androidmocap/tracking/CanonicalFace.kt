package com.guyiome.androidmocap.tracking

import kotlin.math.cos
import kotlin.math.sin

/**
 * Visage de référence officiel de MediaPipe (`canonical_face_model.obj`, en cm, y vers le haut), projeté
 * dans l'image avec l'inclinaison voulue -- pas de coordonnées inventées à partir des constantes de l'app.
 * C'est ce qui manquait aux premiers tests de [mouthCrop] : ils plaçaient les "coins de bouche" d'après
 * les constantes elles-mêmes, et passaient donc aussi bien avec des indices inversés.
 *
 * x positif = côté gauche de la personne.
 */
internal val canonicalFaceCm = mapOf(
    0 to (0.000f to -3.406f), // lèvre supérieure, bord externe
    2 to (0.000f to -2.089f), // base du nez
    10 to (0.000f to 8.262f), // haut du front
    13 to (0.000f to -3.994f), // lèvre supérieure, bord interne
    14 to (0.000f to -4.542f), // lèvre inférieure, bord interne
    17 to (0.000f to -5.365f), // lèvre inférieure, bord externe
    33 to (-4.446f to 2.664f), // coin externe de l'œil droit
    61 to (-2.456f to -4.343f), // coin de bouche
    133 to (-1.856f to 2.585f), // coin interne de l'œil droit
    152 to (0.000f to -9.403f), // menton
    263 to (4.446f to 2.664f), // coin externe de l'œil gauche
    291 to (2.456f to -4.343f), // coin de bouche
    362 to (1.856f to 2.585f), // coin interne de l'œil gauche
)

/** Projection visage (cm) -> image (px), et son inverse pour lire un recadrage en cm. */
internal class Pose(
    val rollDegrees: Float,
    val imageWidthPx: Int = 480,
    val imageHeightPx: Int = 640,
    val pxPerCm: Float = 12f,
    val centerX: Float = imageWidthPx / 2f,
    val centerY: Float = imageHeightPx / 2f,
) {
    private val c = cos(Math.toRadians(rollDegrees.toDouble())).toFloat()
    private val s = sin(Math.toRadians(rollDegrees.toDouble())).toFloat()

    fun toImagePx(cm: Pair<Float, Float>): Pair<Float, Float> {
        val x = cm.first * pxPerCm
        val y = -cm.second * pxPerCm
        return (centerX + x * c - y * s) to (centerY + x * s + y * c)
    }

    fun toFaceCm(px: Pair<Float, Float>): Pair<Float, Float> {
        val dx = px.first - centerX
        val dy = px.second - centerY
        return ((dx * c + dy * s) / pxPerCm) to (-(-dx * s + dy * c) / pxPerCm)
    }
}

/** Landmarks normalisés, comme ceux de MediaPipe. */
internal fun canonicalLandmarks(
    pose: Pose,
    face: Map<Int, Pair<Float, Float>> = canonicalFaceCm,
): List<Pair<Float, Float>> {
    val list = MutableList(478) { 0f to 0f }
    face.forEach { (index, cm) ->
        val (x, y) = pose.toImagePx(cm)
        list[index] = (x / pose.imageWidthPx) to (y / pose.imageHeightPx)
    }
    return list
}
