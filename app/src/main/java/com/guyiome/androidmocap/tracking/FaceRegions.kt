package com.guyiome.androidmocap.tracking

import kotlin.math.PI
import kotlin.math.atan2

private const val CHIN = 152

private const val EYE_CROP_RATIO = 0.5f
private const val LOWER_FACE_CROP_RATIO = 1.7f
private const val LOWER_FACE_TOP_RATIO = 0.12f

/**
 * Carrés que lisent les réseaux de [LearnedFaceTracker], gauche et droite de la personne.
 * ⚠️ Mêmes découpages que pendant l'apprentissage : les changer oblige à réapprendre les poids.
 */
internal class FaceRegions(val leftEye: FaceCrop, val rightEye: FaceCrop, val lowerFace: FaceCrop)

/** `null` si le visage n'est pas exploitable, voir [faceFrame]. */
internal fun faceRegions(landmarks: List<Pair<Float, Float>>, imageWidthPx: Int, imageHeightPx: Int): FaceRegions? {
    val left = EyeLandmarkIndices.LEFT_EYE
    val right = EyeLandmarkIndices.RIGHT_EYE
    if (landmarks.size <= maxOf(left.maxIndex, right.maxIndex)) return null
    val frame = faceFrame(landmarks, imageWidthPx, imageHeightPx) ?: return null
    val toPx = pixelMapper(landmarks, imageWidthPx, imageHeightPx)

    val eyeSide = frame.scale * EYE_CROP_RATIO
    fun eye(corners: EyeIndices) =
        frame.square(midpoint(toPx(corners.cornerNear), toPx(corners.cornerFar)), top = -eyeSide / 2f, side = eyeSide)

    return FaceRegions(
        leftEye = eye(left),
        rightEye = eye(right),
        // Des pommettes à sous le menton : une langue tirée et des joues gonflées y tiennent entières.
        lowerFace = frame.square(
            midpoint(toPx(right.cornerNear), toPx(left.cornerNear)),
            top = frame.scale * LOWER_FACE_TOP_RATIO,
            side = frame.scale * LOWER_FACE_CROP_RATIO,
        ),
    )
}

/**
 * Orientation du visage telle que la caméra le voit, en degrés, sans calibration ni compensation du téléphone.
 * [yaw] : positif quand l'oeil gauche de la personne est le plus loin. [pitch] : négatif quand la caméra voit d'en dessous.
 */
data class SeenAngles(val yaw: Float, val pitch: Float) {
    companion object {
        val FACING = SeenAngles(0f, 0f)
    }
}

/** [depth] : profondeur d'un point, à la même échelle que x (`landmark.z()` de MediaPipe). */
internal fun seenAngles(
    landmarks: List<Pair<Float, Float>>,
    depth: (Int) -> Float,
    imageWidthPx: Int,
    imageHeightPx: Int,
): SeenAngles {
    val leftEye = EyeLandmarkIndices.LEFT_EYE.cornerNear
    val rightEye = EyeLandmarkIndices.RIGHT_EYE.cornerNear
    if (landmarks.size <= maxOf(leftEye, rightEye, CHIN)) return SeenAngles.FACING
    val toPx = pixelMapper(landmarks, imageWidthPx, imageHeightPx)
    fun angle(from: Int, to: Int) =
        atan2((depth(to) - depth(from)) * imageWidthPx, distance(toPx(from), toPx(to))) * 180f / PI.toFloat()
    return SeenAngles(yaw = angle(rightEye, leftEye), pitch = angle(LipLandmarkIndices.FOREHEAD_TOP, CHIN))
}
