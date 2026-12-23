package com.guyiome.androidmocap.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.hardware.camera2.CaptureRequest
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.guyiome.androidmocap.R
import com.guyiome.androidmocap.logging.AppLog
import com.guyiome.androidmocap.tracking.isFrameDue
import com.guyiome.androidmocap.tracking.steadyFrameRate
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Pilote la caméra frontale via CameraX et transmet chaque frame (tournée "à l'endroit" par CameraX) au
 * callback [onFrame] pour inférence MediaPipe.
 *
 * Important : on ne mirroir PAS l'image envoyée au modèle (seul le PreviewView affiché à l'écran
 * est mirroré automatiquement par CameraX) -- sinon les blendshapes "Left"/"Right" seraient inversés
 * par rapport à l'anatomie réelle de l'utilisateur.
 */
class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onFrame: (MPImage, frameTimeMs: Long) -> Unit,
    /** Palier courant (voir TierConfig.targetFps) -- les frames en trop sont ignorées avant même
     *  d'allouer quoi que ce soit, voir [processFrame]. Ajustable à chaud via [setTargetFps]. */
    initialTargetFps: Int = 30,
    private val onError: (String) -> Unit = {},
) {
    companion object {
        private const val TAG = "CameraController"

        // Nombre de bitmaps "en vol" toléré (envoyés à MediaPipe, résultat pas encore reçu) avant
        // qu'on se mette à laisser tomber des frames plutôt que d'attendre. Trois, c'est un en cours
        // d'analyse, un en attente et un qu'on remplit (voir LatestFrameWorker).
        private const val MAX_TRACKED_BITMAPS = 3

        // Résolution demandée pour l'analyse ImageAnalysis (donc CameraX/MediaPipe -- n'affecte pas
        // l'aperçu affiché à l'écran, un usage caméra séparé) -- palier STANDARD/COMPATIBLE
        // uniquement (OPTIMAL utilise sa propre capture caméra ARCore,
        // hors de ce fichier). MediaPipe recadre et redimensionne l'image en interne quelle que soit
        // sa résolution d'entrée (doc officielle Face Landmarker) -- au-delà d'un certain point, plus
        // de pixels ne rapporte donc aucune précision de détection en plus, seulement du coût pur
        // (décodage, copie/rotation du bitmap déjà identifiée comme point chaud, mémoire). Valeur
        // volontairement la même pour les deux paliers plutôt que différenciée -- MediaPipe recadrant
        // de toute façon, un chiffre plus petit sur COMPATIBLE ne changerait pas la précision, juste
        // le coût, et une seule valeur reste plus simple. Choix pragmatique : une résolution CameraX
        // courante et clairement généreuse, pas un chiffre "optimal" -- aucune source fiable trouvée
        // pour la taille d'entrée interne exacte du modèle Android utilisé ici. Estimation à ajuster
        // sur device (mesurer le coût par frame avant/après plutôt que deviner plus loin), même
        // traitement que les autres seuils non calés sur device de ce projet.
        private val CAMERA_ANALYSIS_TARGET_RESOLUTION = Size(640, 480)

        /**
         * Dimensions (largeur, hauteur) du bitmap final une fois la rotation caméra appliquée --
         * extrait en fonction pure (aucune dépendance Android) pour être testable en JVM. Ne sert plus
         * qu'à `ArCoreHeadPoseTracker` : ici, CameraX tourne l'image lui-même.
         */
        internal fun rotatedDimensions(width: Int, height: Int, rotationDegrees: Int): Pair<Int, Int> {
            val swapDimensions = rotationDegrees == 90 || rotationDegrees == 270
            return if (swapDimensions) height to width else width to height
        }
    }

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var previewView: PreviewView? = null

    // "ImageAnalysis" (dont MediaPipe a besoin) reste lié en permanence dès le démarrage -- on ne
    // le touche plus jamais lors des bascules du mode économie d'énergie. Une implémentation
    // précédente faisait un unbindAll() + rebind complet à chaque bascule Preview on/off : ça
    // interrompait brièvement TOUT le flux caméra (analyse comprise) le temps de la
    // reconfiguration matérielle, ce qui figeait l'avatar pendant la transition. Seul l'usage
    // "Preview" (l'aperçu affiché à l'écran, le plus coûteux en énergie/chaleur) est désormais
    // ajouté/retiré individuellement via bindPreview()/unbindPreview(), sans jamais toucher à
    // "ImageAnalysis".
    private var imageAnalysis: ImageAnalysis? = null
    private var previewUseCase: Preview? = null
    private var previewEnabled: Boolean = true

    /** Ce dont CameraX a tourné l'image pour suivre l'affichage (`Surface.ROTATION_*`) : 0 en portrait. */
    val imageRotation: Int
        get() = imageAnalysis?.targetRotation ?: Surface.ROTATION_0

    // --- Débit cible (palier) : évite de traiter plus de frames que nécessaire sur les appareils
    // d'entrée de gamme (voir TrackingTierSelector.targetFps, jusqu'ici jamais appliqué nulle
    // part). La frame est ignorée AVANT toute allocation/rotation -- c'est là qu'est le coût réel. ---
    @Volatile private var targetFps: Int = initialTargetFps.coerceAtLeast(1)
    private var lastAcceptedFrameElapsedMs: Long = 0L

    // --- Pool de bitmaps réutilisés pour éviter une allocation à chaque frame (c'était le
    // principal point chaud du pipeline). Un bitmap n'est rendu au pool des "libres" qu'une fois
    // que MediaPipe a fini de le lire (voir releaseFrame(), que FaceLandmarkerHelper appelle pour
    // chaque frame, analysé ou écarté) -- jamais réécrit pendant qu'il est encore en cours
    // d'analyse. Accès protégé par [poolLock] car releaseFrame() est appelé depuis le fil
    // d'analyse, différent de celui de la caméra.
    //
    // ⚠️ Un frame jamais rendu est une place perdue pour de bon : après MAX_TRACKED_BITMAPS, plus
    // aucune image ne passe et le tracking gèle jusqu'au redémarrage, sans erreur, l'aperçu
    // continuant de tourner. C'est arrivé avec le mode LIVE_STREAM de MediaPipe, qui jette des
    // frames sans prévenir (revue de code du 16 novembre 2026, point 4.1). ---
    private val poolLock = Any()
    private val freeBitmaps = ArrayDeque<Bitmap>()
    private val inFlightBitmaps = HashMap<Long, Bitmap>()

    // Bitmap tampon de copyImage() -- écrit puis lu de façon synchrone sur l'unique thread caméra :
    // aucun risque à le réutiliser directement, contrairement aux bitmaps du pool ci-dessus qui
    // partent vers MediaPipe.
    private var paddedScratchBitmap: Bitmap? = null
    private var conversionFailureLogged: Boolean = false

    fun start(previewView: PreviewView) {
        this.previewView = previewView
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            cameraProvider = cameraProviderFuture.get()
            bindImageAnalysis()
            if (previewEnabled) bindPreview()
        }, ContextCompat.getMainExecutor(context))
    }

    /** Ajuste le débit cible à chaud (ex. rétrogradation de palier en cas de throttling thermique). */
    fun setTargetFps(fps: Int) {
        targetFps = fps.coerceAtLeast(1)
    }

    /**
     * Active/désactive l'usage caméra "Preview" à chaud, sans jamais toucher à "ImageAnalysis"
     * (voir commentaire sur les champs ci-dessus) -- le tracking ne connaît donc aucune coupure
     * ni gel pendant la transition.
     */
    fun setPreviewEnabled(enabled: Boolean) {
        if (previewEnabled == enabled) return
        previewEnabled = enabled
        if (enabled) bindPreview() else unbindPreview()
    }

    private fun bindImageAnalysis() {
        val provider = cameraProvider ?: return
        if (imageAnalysis != null) return
        // ResolutionStrategy, pas l'ancien setTargetResolution() (déprécié depuis CameraX 1.3, voir
        // CAMERA_ANALYSIS_TARGET_RESOLUTION) -- FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER accepte la
        // résolution supportée la plus proche dans un sens ou l'autre plutôt que d'exiger une
        // correspondance exacte (rarement disponible telle quelle selon l'appareil).
        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(CAMERA_ANALYSIS_TARGET_RESOLUTION, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            )
            .build()
        val analysis = ImageAnalysis.Builder()
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            // CameraX tourne l'image pendant sa conversion en RGBA, bien plus vite qu'un Canvas ensuite :
            // 1 ms au lieu de 6 sur un ROG Phone II (23 décembre 2026).
            .setOutputImageRotationEnabled(true)
            .setResolutionSelector(resolutionSelector)
            .also { requestSteadyFrameRate(provider, it) }
            .build()
            .also { it.setAnalyzer(cameraExecutor) { imageProxy -> processFrame(imageProxy) } }

        try {
            provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
            imageAnalysis = analysis
            // Résolution réellement retenue par CameraX (peut différer de la cible demandée selon
            // ce que l'appareil supporte, voir FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER ci-dessus) --
            // logué pour vérifier sur device sans deviner.
            AppLog.i(TAG, "ImageAnalysis lié, résolution retenue : ${analysis.resolutionInfo?.resolution}")
        } catch (e: Exception) {
            AppLog.e(TAG, "Échec de bind CameraX (analyse)", e)
            onError(context.getString(R.string.error_camera_analysis_bind_failed, e.message ?: ""))
        }
    }

    /**
     * Demande une cadence stable à la caméra, voir [steadyFrameRate]. Posée sur l'analyse, qui reste
     * liée en permanence, et non sur l'aperçu, retiré en mode économie d'énergie. Facultatif : en cas
     * d'échec, la caméra garde le réglage par défaut de CameraX.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun requestSteadyFrameRate(provider: ProcessCameraProvider, builder: ImageAnalysis.Builder) {
        val supported = runCatching {
            provider.getCameraInfo(CameraSelector.DEFAULT_FRONT_CAMERA).supportedFrameRateRanges.map { it.lower to it.upper }
        }.onFailure { AppLog.w(TAG, "Cadences caméra illisibles, réglage par défaut conservé", it) }.getOrDefault(emptyList())
        val chosen = steadyFrameRate(supported)
        AppLog.i(TAG, "Cadence caméra demandée : $chosen (proposées : $supported)")
        if (chosen == null) return
        Camera2Interop.Extender(builder).setCaptureRequestOption(
            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
            Range(chosen.first, chosen.second),
        )
    }

    private fun bindPreview() {
        val provider = cameraProvider ?: return
        val preview = previewView ?: return
        if (previewUseCase != null) return
        val useCase = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
        try {
            provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, useCase)
            previewUseCase = useCase
        } catch (e: Exception) {
            AppLog.e(TAG, "Échec de bind CameraX (aperçu)", e)
            onError(context.getString(R.string.error_camera_preview_bind_failed, e.message ?: ""))
        }
    }

    private fun unbindPreview() {
        val provider = cameraProvider ?: return
        val useCase = previewUseCase ?: return
        provider.unbind(useCase)
        previewUseCase = null
    }

    private fun processFrame(imageProxy: ImageProxy) {
        imageProxy.use { proxy ->
            val nowElapsed = SystemClock.elapsedRealtime()
            if (!isFrameDue(nowElapsed - lastAcceptedFrameElapsedMs, targetFps)) {
                // Frame ignorée pour respecter le débit cible du palier -- avant toute
                // allocation/rotation, c'est là qu'est le coût réel sur les appareils d'entrée de
                // gamme (voir TrackingTier).
                return
            }
            // Quand sa conversion en RGBA échoue, CameraX livre l'image de la caméra telle quelle.
            if (proxy.format == ImageFormat.YUV_420_888) {
                if (!conversionFailureLogged) AppLog.w(TAG, "Image non convertie par CameraX, ignorée (signalé une fois)")
                conversionFailureLogged = true
                return
            }
            lastAcceptedFrameElapsedMs = nowElapsed

            val target = acquirePooledBitmap(proxy.width, proxy.height)
                // Pool épuisé : MediaPipe a plusieurs frames de retard -- on laisse tomber celle-ci
                // plutôt que d'attendre ou d'allouer indéfiniment.
                ?: return
            copyImage(proxy.planes[0], target)

            val mpImage = BitmapImageBuilder(target).build()
            val frameTimeMs = SystemClock.uptimeMillis()
            synchronized(poolLock) { inFlightBitmaps[frameTimeMs] = target }
            onFrame(mpImage, frameTimeMs)
        }
    }

    /**
     * Copie l'image livrée par CameraX dans [target]. ⚠️ Ses lignes peuvent être plus longues que l'image : 512
     * pixels pour 480 utiles sur un RedMagic 11 Pro, et une copie directe donnerait une image cisaillée.
     */
    private fun copyImage(plane: ImageProxy.PlaneProxy, target: Bitmap) {
        val rowWidth = plane.rowStride / plane.pixelStride
        if (rowWidth == target.width) {
            target.copyPixelsFromBuffer(plane.buffer)
            return
        }
        val padded = paddedScratchBitmap?.takeIf { it.width == rowWidth && it.height == target.height }
            ?: Bitmap.createBitmap(rowWidth, target.height, Bitmap.Config.ARGB_8888)
                .also {
                    it.setHasAlpha(false) // simple copie au dessin, pas de mélange avec l'image d'avant
                    paddedScratchBitmap = it
                }
        padded.copyPixelsFromBuffer(plane.buffer)
        Canvas(target).drawBitmap(padded, 0f, 0f, null)
    }

    /**
     * À appeler une fois que le frame portant ce timestamp ne sert plus, analysé ou écarté (voir
     * [com.guyiome.androidmocap.tracking.FaceLandmarkerHelper], `onFrameProcessed`) -- rend son bitmap
     * réutilisable pour une frame future, sans jamais risquer d'écraser une image encore en cours
     * d'analyse.
     */
    fun releaseFrame(frameTimeMs: Long) {
        val bitmap = synchronized(poolLock) { inFlightBitmaps.remove(frameTimeMs) } ?: return
        synchronized(poolLock) { freeBitmaps.addLast(bitmap) }
    }

    /**
     * Lecture seule d'un bitmap encore "en vol" dans le pool, SANS le retirer (contrairement à
     * [releaseFrame]) -- destiné à un accès pixel synchrone et de courte durée (cascade de
     * détection de la langue tirée, étage 2) pendant la fenêtre garantie
     * où ce frame n'a pas encore été recyclé : `FaceLandmarkerHelper` appelle
     * `onResult(...)` (= `MainViewModel.handleTrackingResult()`) *avant* `onFrameProcessed(...)` (=
     * `releaseFrame()`), de façon synchrone sur le même thread -- appeler exclusivement depuis
     * `handleTrackingResult()`. Ne JAMAIS conserver la référence retournée au-delà de cet appel
     * synchrone (aucune coroutine, aucun état Compose) : le bitmap peut être réécrit dès que
     * `releaseFrame()` a été appelé pour ce timestamp.
     */
    fun peekPooledBitmap(frameTimeMs: Long): Bitmap? = synchronized(poolLock) { inFlightBitmaps[frameTimeMs] }

    private fun acquirePooledBitmap(width: Int, height: Int): Bitmap? = synchronized(poolLock) {
        val match = freeBitmaps.firstOrNull { it.width == width && it.height == height }
        if (match != null) {
            freeBitmaps.remove(match)
            return match
        }
        // Bitmaps libres d'une taille différente (résolution caméra changée en cours de route,
        // cas rare) : on les abandonne plutôt que de les garder indéfiniment en mémoire.
        freeBitmaps.clear()
        if (inFlightBitmaps.size >= MAX_TRACKED_BITMAPS) return null
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    fun stop() {
        // Seulement ses propres usages : unbindAll() couperait aussi la caméra d'une app relancée avant que
        // l'ancienne instance ait fini de se fermer, sans aucune erreur (vu sur un RedMagic 11 Pro).
        cameraProvider?.unbind(imageAnalysis, previewUseCase)
        cameraExecutor.shutdown()
        // Remis à null (relecture globale du 7 août 2026) : sans ça, bindImageAnalysis()/
        // bindPreview() no-opaient silencieusement sur ces références encore non-null si start()
        // était un jour rappelé sur cette même instance après stop() -- dormant aujourd'hui (seul
        // appelant : MainViewModel.onCleared(), jamais suivi d'un nouveau start()), mais un piège
        // latent pour tout futur appelant qui réutiliserait l'instance.
        imageAnalysis = null
        previewUseCase = null
        synchronized(poolLock) {
            freeBitmaps.clear()
            inFlightBitmaps.clear()
        }
    }
}
