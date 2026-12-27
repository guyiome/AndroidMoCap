package com.guyiome.androidmocap.tracking

import android.content.Context
import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val EYE_SIZE_PX = 32
private const val LOWER_FACE_SIZE_PX = 64

/** Un oeil en gris ; en plus, les deux clignements vus par MediaPipe et l'angle du visage. */
internal fun eyeNet(weights: FloatArray) = SmallConvNet(
    weights, EYE_SIZE_PX, channels = intArrayOf(1, 16, 32, 48, 48), extraInputs = 4, dense = intArrayOf(24, 1),
)

/** Le bas du visage en couleur ; une réponse par [LearnedGesture]. */
internal fun mouthNet(weights: FloatArray) = SmallConvNet(
    weights, LOWER_FACE_SIZE_PX, channels = intArrayOf(3, 16, 32, 48, 48, 48), extraInputs = 0,
    dense = intArrayOf(LearnedGesture.entries.size),
)

/** Au-delà de cette durée de calcul, le bas du visage n'est lu qu'une image sur deux. */
private const val SLOW_MOUTH_MS = 10f

/**
 * Lit les yeux et le bas du visage dans l'image de la caméra, avec deux petits réseaux ([SmallConvNet]) appris sur des poses
 * filmées, et corrige les blendshapes de MediaPipe ([LearnedExpressions]). Sert ce qu'il voit mal ou pas du tout : clins
 * d'oeil, clignements tête tournée, joues gonflées, langue.
 *
 * Les yeux sont lus tout de suite, sur le fil d'analyse. Le bas du visage, plus de deux fois plus de calcul à lui seul, est
 * découpé tout de suite (l'image n'est valable que pendant l'appel) mais lu sur son propre fil : sa réponse sert à une image
 * suivante, et le suivi ne ralentit pas. Mesuré le 24 décembre 2026 : 7 ms de plus par image sur un ROG Phone II, 3 sur un
 * RedMagic 11 Pro.
 *
 * Glue Android, non testée en JVM : le calcul est dans [SmallConvNet], la géométrie dans [faceRegions].
 */
internal class LearnedFaceTracker(eyeWeights: FloatArray, mouthWeights: FloatArray, gazeWeights: FloatArray?) {
    private val eyeNet = eyeNet(eyeWeights)
    private val gazeNet = gazeWeights?.let { LearnedGazeNet(it) }
    private val mouthNet = mouthNet(mouthWeights)
    private val mouthThread = Executors.newSingleThreadExecutor()
    private val mouthBusy = AtomicBoolean(false)
    private val mouthScores = AtomicReference<FloatArray?>(null)
    @Volatile private var mouthMs = 0f
    private var skipMouth = false
    private val expressions = LearnedExpressions()

    /** Depuis n'importe quel fil, voir [LearnedExpressions.measureRest]. */
    fun measureRest() = expressions.measureRest()

    /**
     * Sur le fil d'analyse. [measured] : blendshapes déjà corrigés ([correctEyeBlinkScores]), ceux sur lesquels les réseaux ont
     * appris. [face] : les mêmes sans le visage au repos ([RestingFace]), avant le mode miroir. Rendu tel quel sans visage, ou sans
     * [image] (déjà recyclée).
     */
    fun track(
        image: Bitmap?,
        measured: List<BlendshapeScore>,
        face: FaceTrackingResult,
        elapsedMs: Long,
        eyeSmoothingLevel: Int,
    ): FaceTrackingResult {
        if (!face.faceDetected) {
            expressions.reset()
            mouthScores.set(null)
        }
        val scores = image?.takeIf { face.faceDetected }?.let { read(it, measured, face) } ?: return face
        return face.copy(
            blendshapes = expressions.apply(
                scores = scores,
                blendshapes = face.blendshapes,
                seen = face.seenAngles,
                lipGap = lipGap(face.faceLandmarks, face.imageWidthPx, face.imageHeightPx) ?: 1f,
                elapsedMs = elapsedMs,
                eyeSmoothingLevel = eyeSmoothingLevel,
            ),
        )
    }

    private fun read(image: Bitmap, measured: List<BlendshapeScore>, face: FaceTrackingResult): LearnedFaceScores? {
        val regions = faceRegions(face.faceLandmarks, face.imageWidthPx, face.imageHeightPx) ?: return null
        val blinkLeft = measured.firstOrNull { it.name == "eyeBlinkLeft" }?.score ?: 0f
        val blinkRight = measured.firstOrNull { it.name == "eyeBlinkRight" }?.score ?: 0f
        val yaw = face.seenAngles.yaw / 45f
        val pitch = face.seenAngles.pitch / 30f
        // Un seul réseau pour les deux yeux : le gauche est lu en miroir. Aucun côté n'est donc mieux appris que l'autre.
        val leftImage = eyeImage(image, regions.leftEye, mirrored = true)
        val rightImage = eyeImage(image, regions.rightEye, mirrored = false)
        val leftExtra = floatArrayOf(blinkLeft, blinkRight, -yaw, pitch)
        val rightExtra = floatArrayOf(blinkRight, blinkLeft, yaw, pitch)
        val left = eyeNet.run(leftImage, leftExtra)[0]
        val right = eyeNet.run(rightImage, rightExtra)[0]
        val gaze = gazeNet?.run(leftImage, rightImage, leftExtra, rightExtra, gazeOf(measured))

        skipMouth = mouthMs > SLOW_MOUTH_MS && !skipMouth
        if (!skipMouth && mouthBusy.compareAndSet(false, true)) readMouthLater(image, regions.lowerFace)
        return LearnedFaceScores(left, right, blinkLeft, blinkRight, mouthScores.getAndSet(null), gaze)
    }

    private fun eyeImage(image: Bitmap, crop: FaceCrop, mirrored: Boolean): FloatArray {
        val pixels = pixelsOf(image, crop, EYE_SIZE_PX)
        val gray = FloatArray(pixels.size)
        for (y in 0 until EYE_SIZE_PX) for (x in 0 until EYE_SIZE_PX) {
            val pixel = pixels[y * EYE_SIZE_PX + if (mirrored) EYE_SIZE_PX - 1 - x else x]
            gray[y * EYE_SIZE_PX + x] =
                0.299f * (pixel shr 16 and 255) + 0.587f * (pixel shr 8 and 255) + 0.114f * (pixel and 255)
        }
        SmallConvNet.normalize(gray, channels = 1)
        return gray
    }

    private fun readMouthLater(image: Bitmap, crop: FaceCrop) {
        val pixels = pixelsOf(image, crop, LOWER_FACE_SIZE_PX)
        val job = Runnable {
            try {
                val start = System.nanoTime()
                // Bleu, vert, rouge : l'ordre des images d'apprentissage.
                val colors = FloatArray(pixels.size * 3)
                for (i in pixels.indices) {
                    colors[3 * i] = (pixels[i] and 255).toFloat()
                    colors[3 * i + 1] = (pixels[i] shr 8 and 255).toFloat()
                    colors[3 * i + 2] = (pixels[i] shr 16 and 255).toFloat()
                }
                SmallConvNet.normalize(colors, channels = 3)
                mouthScores.set(mouthNet.run(colors))
                mouthMs += ((System.nanoTime() - start) / 1e6f - mouthMs) * 0.05f
            } finally {
                mouthBusy.set(false)
            }
        }
        try {
            mouthThread.execute(job)
        } catch (e: RejectedExecutionException) {
            // Réglage éteint pendant cette image : close() est passé entre-temps.
            mouthBusy.set(false)
        }
    }

    private fun pixelsOf(image: Bitmap, crop: FaceCrop, sizePx: Int): IntArray {
        val bitmap = renderFaceCrop(image, crop, sizePx)
        return IntArray(sizePx * sizePx).also { bitmap.getPixels(it, 0, sizePx, 0, 0, sizePx, sizePx) }
    }

    /** Depuis n'importe quel fil. Une image en cours de lecture se termine normalement. */
    fun close() = mouthThread.shutdown()

    companion object {
        /** Lecture de fichiers : à appeler hors du fil principal. */
        fun load(context: Context) = LearnedFaceTracker(
            eyeWeights = readWeights(context, "learned_eyes.bin"),
            mouthWeights = readWeights(context, "learned_mouth.bin"),
            // Absent, le regard reste celui de MediaPipe.
            gazeWeights = runCatching { readWeights(context, "learned_gaze.bin") }.getOrNull(),
        )

        private fun readWeights(context: Context, asset: String): FloatArray {
            val bytes = context.assets.open(asset).use { it.readBytes() }
            val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(floats.remaining()).also { floats.get(it) }
        }
    }
}
