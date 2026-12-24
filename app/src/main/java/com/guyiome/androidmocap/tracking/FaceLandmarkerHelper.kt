package com.guyiome.androidmocap.tracking

import android.content.Context
import android.os.SystemClock
import com.google.mediapipe.framework.MediaPipeException
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import com.guyiome.androidmocap.R
import com.guyiome.androidmocap.logging.AppLog

/**
 * Enrobe MediaPipe Face Landmarker.
 *
 * Tente d'abord le délégué GPU si le [TierConfig] le préfère ; en cas d'échec (device sans
 * délégué GPU compatible), retombe automatiquement sur CPU plutôt que de planter -- c'est la
 * mécanique de repli qui garantit que l'app reste fonctionnelle sur tous les paliers.
 *
 * **Mode `VIDEO`, une image à la fois sur le fil de [worker], et non `LIVE_STREAM`** (23 décembre 2026). Le suivi est
 * le même, mais `LIVE_STREAM` rend avec chaque résultat une copie de l'image dont l'app ne fait rien (35 Mo/s de
 * mémoire brassée), et jette sans prévenir les images qu'il n'a pas le temps de traiter. Il n'est plus rapide que
 * sur processeur poussé à fond (27 images/s au lieu de 23 sur un ROG Phone II), pas à la cadence du palier
 * COMPATIBLE.
 */
class FaceLandmarkerHelper(
    private val context: Context,
    private val tierConfig: TierConfig,
    /**
     * Mock de debug (panneau caché de `AdvancedSettingsScreen`, voir `AppSettingsStore.debugForceGpuUnavailable`)
     * : force le repli CPU même si [TierConfig.preferGpuDelegate] est
     * vrai -- réutilise le chemin de repli CPU déjà existant dans [setup] sans le modifier.
     */
    private val forceGpuUnavailable: Boolean = false,
    /**
     * De combien de quarts de tour horaires tourner l'image pour que le visage y soit droit, lu à chaque image.
     *
     * MediaPipe trouve mal un visage couché : téléphone à l'horizontale, il le perdait et le reprenait plusieurs
     * fois par seconde dès que la tête se tournait (73 pertes en 30 s sur un ROG Phone II, aucune une fois
     * le sens indiqué, 23 décembre 2026). Les points et la pose restent dans le repère de l'image reçue.
     */
    private val uprightQuarterTurns: () -> Int = { 0 },
    private val onResult: (FaceTrackingResult) -> Unit,
    /**
     * Appelé quand une image ne sert plus, avec le timestamp passé à [detectAsync] pour elle.
     *
     * **Toutes les images y passent, une seule fois** : analysées ou écartées, avec ou sans visage, même après
     * une erreur. La caméra compte dessus pour réutiliser leurs bitmaps, voir
     * `CameraController.releaseFrame()` : une image jamais rendue serait une place perdue pour de bon.
     */
    private val onFrameProcessed: (frameTimeMs: Long) -> Unit = {},
    private val onError: (String) -> Unit,
) {
    companion object {
        private const val TAG = "FaceLandmarkerHelper"

        /** Doit être téléchargé manuellement et placé dans app/src/main/assets -- voir le README. */
        private const val MODEL_ASSET_PATH = "face_landmarker.task"

        /** Nom de son fichier dans le cache GPU, voir [gpuOptionsWithKernelCache]. */
        private const val KERNEL_CACHE_NAME = "face_landmarker"

        /**
         * Le regard des yeux (direction du globe oculaire) n'est pas fourni directement par
         * MediaPipe -- seuls les blendshapes eyeLookUp/Down/In/Out (intensité 0-1) le sont. On les
         * convertit ici en un angle approximatif [pitch, yaw, 0] par œil, envoyé dans les champs
         * rightEye#/leftEye# du protocole iFacialMocap (distinct des blendshapes eux-mêmes, qui
         * sont envoyés en plus). Extrait en fonction pure (`internal`, aucune dépendance MediaPipe
         * ni Android) pour être testable en JVM -- une conversion de nom/signe erronée ici cause le
         * même genre de bug silencieux déjà rencontré avec le nommage des blendshapes eyeSquint.
         *
         * Convention : yaw positif = regard vers la gauche du sujet, pitch positif = regard vers le haut.
         * Angle max arbitraire (30°) à ajuster selon le rendu observé.
         *
         * Les 8 scores nécessaires sont cherchés une fois via une `Map` construite en tête de
         * fonction (relecture globale du 7 août 2026) plutôt que par 8 scans linéaires
         * successifs de [blendshapes] (`firstOrNull`, jusqu'à ~52 entrées chacun) -- même valeurs
         * lues, coût O(1) par lookup au lieu de O(n).
         */
        internal fun computeEyeGazeDegrees(blendshapes: List<BlendshapeScore>): Pair<FloatArray, FloatArray> {
            val scoresByName = blendshapes.associate { it.name to it.score }
            fun score(name: String) = scoresByName[name] ?: 0f
            val maxAngle = 30f

            val leftPitch = (score("eyeLookUpLeft") - score("eyeLookDownLeft")) * maxAngle
            val leftYaw = (score("eyeLookOutLeft") - score("eyeLookInLeft")) * maxAngle
            val rightPitch = (score("eyeLookUpRight") - score("eyeLookDownRight")) * maxAngle
            val rightYaw = (score("eyeLookInRight") - score("eyeLookOutRight")) * maxAngle

            return floatArrayOf(leftPitch, leftYaw, 0f) to floatArrayOf(rightPitch, rightYaw, 0f)
        }
    }

    private class Frame(val image: MPImage, val timeMs: Long, val quarterTurns: Int)

    /** Un réglage par sens d'image, voir [uprightQuarterTurns]. */
    private val imageOptions = List(4) { ImageProcessingOptions.builder().setRotationDegrees(it * 90).build() }

    /**
     * Le seul fil qui utilise MediaPipe. La caméra prépare ainsi l'image
     * suivante pendant le calcul, et [close] sait attendre la fin de celui-ci.
     */
    private val worker = LatestFrameWorker<Frame>(process = ::detect, onDropped = { onFrameProcessed(it.timeMs) })

    private var faceLandmarker: FaceLandmarker? = null

    /** Délégué effectivement actif après création (utile pour l'indicateur de palier dans l'UI). */
    var activeDelegateIsGpu: Boolean = false
        private set

    fun setup() {
        if (tierConfig.preferGpuDelegate && !forceGpuUnavailable) {
            // Second essai sans le cache : MediaPipe refuse le GPU s'il ne peut pas écrire son fichier.
            val gpuOk = tryCreateLandmarker(Delegate.GPU, gpuOptionsWithKernelCache(context, KERNEL_CACHE_NAME)) ||
                tryCreateLandmarker(Delegate.GPU)
            if (gpuOk) {
                activeDelegateIsGpu = true
                return
            }
            AppLog.w(TAG, "Délégué GPU indisponible sur cet appareil, repli sur CPU.")
        }
        val cpuOk = tryCreateLandmarker(Delegate.CPU)
        activeDelegateIsGpu = false
        if (!cpuOk) {
            onError(context.getString(R.string.error_mediapipe_init_failed))
        }
    }

    private fun tryCreateLandmarker(delegate: Delegate, gpuOptions: BaseOptions.DelegateOptions? = null): Boolean {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET_PATH)
                .setDelegate(delegate)
                .apply { if (gpuOptions != null) setDelegateOptions(gpuOptions) }
                .build()

            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.VIDEO)
                .setNumFaces(1)
                .setMinFaceDetectionConfidence(0.5f)
                .setMinFacePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setOutputFaceBlendshapes(true)
                .setOutputFacialTransformationMatrixes(true)
                .build()

            faceLandmarker?.close()
            faceLandmarker = FaceLandmarker.createFromOptions(context, options)
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Échec de création du FaceLandmarker avec delegate=$delegate, cache=${gpuOptions != null}", e)
            false
        }
    }

    /** À appeler pour chaque image caméra, depuis n'importe quel fil. Rend la main tout de suite. */
    fun detectAsync(image: MPImage, frameTimeMs: Long) = worker.submit(Frame(image, frameTimeMs, uprightQuarterTurns()))

    /** Sur le fil de [worker]. */
    private fun detect(frame: Frame) {
        try {
            faceLandmarker?.detectForVideo(frame.image, imageOptions[frame.quarterTurns], frame.timeMs)
                ?.let { publish(it, frame.image) }
        } catch (e: MediaPipeException) {
            onError(e.message ?: context.getString(R.string.error_mediapipe_unknown))
        } finally {
            onFrameProcessed(frame.timeMs)
        }
    }

    /**
     * Attend la fin de l'image en cours : fermer MediaPipe pendant qu'il calcule fait planter l'app. Au retour,
     * `onResult` n'est plus jamais appelé.
     */
    fun close() {
        if (!worker.close()) {
            AppLog.w(TAG, "MediaPipe calcule encore, modèle laissé ouvert plutôt que de risquer un plantage")
            return
        }
        try {
            faceLandmarker?.close()
        } catch (e: MediaPipeException) {
            // MediaPipe redonne ici une erreur survenue pendant le suivi : elle ne doit pas empêcher de quitter.
            AppLog.w(TAG, "Erreur à la fermeture du FaceLandmarker", e)
        }
        faceLandmarker = null
    }

    private fun publish(result: FaceLandmarkerResult, input: MPImage) {
        val blendshapesOptional = result.faceBlendshapes()
        val blendshapes = if (blendshapesOptional.isPresent && blendshapesOptional.get().isNotEmpty()) {
            blendshapesOptional.get()[0].map { category ->
                BlendshapeScore(name = category.categoryName(), score = category.score())
            }
        } else {
            emptyList()
        }

        val matrixOptional = result.facialTransformationMatrixes()
        val headRotationMatrix = if (matrixOptional.isPresent && matrixOptional.get().isNotEmpty()) {
            RotationMath.rotation3x3FromColumnMajor4x4(matrixOptional.get()[0])
        } else {
            RotationMath.IDENTITY_3X3
        }
        val headEuler = RotationMath.toEulerDegrees(headRotationMatrix)

        val (leftEyeEuler, rightEyeEuler) = computeEyeGazeDegrees(blendshapes)

        // Mesh complet (478 points -- surface + iris), coordonnées déjà normalisées [0,1] par
        // MediaPipe -- toujours extrait : au départ réservé à
        // l'overlay optionnel (com.guyiome.androidmocap.ui.FaceMeshOverlay, désactivé par défaut),
        // maintenant aussi consommé par la correction eyeBlink par EAR
        // (tracking/EyeBlinkCorrection.kt), active en permanence. MediaPipe calcule ces points en
        // interne de toute façon dès que les blendshapes sont demandés -- cette liste ne fait que
        // copier un sous-ensemble déjà calculé, coût négligeable même au palier COMPATIBLE.
        val landmarksOptional = result.faceLandmarks()
        val landmarks = if (landmarksOptional.isNotEmpty()) {
            landmarksOptional[0].map { landmark -> landmark.x() to landmark.y() }
        } else {
            emptyList()
        }

        onResult(
            FaceTrackingResult(
                faceDetected = blendshapes.isNotEmpty(),
                blendshapes = blendshapes,
                inferenceTimeMs = SystemClock.uptimeMillis() - result.timestampMs(),
                timestampMs = result.timestampMs(),
                headEulerDegrees = headEuler,
                headRotationMatrix = headRotationMatrix,
                leftEyeEulerDegrees = leftEyeEuler,
                rightEyeEulerDegrees = rightEyeEuler,
                faceLandmarks = landmarks,
                // Dimensions de l'image réellement analysée (espace de normalisation de
                // faceLandmarks) -- permet à LandmarkProjection de reproduire le recadrage centré
                // de PreviewView plutôt qu'un étirement naïf.
                imageWidthPx = input.width,
                imageHeightPx = input.height,
                seenAngles = seenAngles(landmarks, { landmarksOptional[0][it].z() }, input.width, input.height),
            )
        )
    }
}
