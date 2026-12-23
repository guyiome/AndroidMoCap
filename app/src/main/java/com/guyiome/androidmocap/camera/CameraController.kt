package com.guyiome.androidmocap.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.camera2.CaptureRequest
import android.os.SystemClock
import android.util.Range
import android.util.Size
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
 * Pilote la caméra frontale via CameraX et transmet chaque frame (déjà tournée pour être
 * "à l'endroit") au callback [onFrame] pour inférence MediaPipe.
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
        // qu'on se mette à laisser tomber des frames plutôt que d'attendre -- MediaPipe ne devrait
        // quasiment jamais avoir plus d'une frame de retard en LIVE_STREAM, 3 laisse une marge de
        // sécurité sans risquer une file qui grossit indéfiniment si le device peine.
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
         * extrait en fonction pure (aucune dépendance Android) pour être testable en JVM, voir
         * [processFrame] qui en dépend pour dimensionner le bitmap cible.
         */
        internal fun rotatedDimensions(width: Int, height: Int, rotationDegrees: Int): Pair<Int, Int> {
            val swapDimensions = rotationDegrees == 90 || rotationDegrees == 270
            return if (swapDimensions) height to width else width to height
        }

        /**
         * Âge au-delà duquel une frame encore "en vol" (envoyée à MediaPipe, résultat jamais reçu)
         * est considérée comme abandonnée et son bitmap récupérable -- voir [expiredFrameTimestamps]
         * et le commentaire de `inFlightBitmaps`. Dix à quinze fois le seuil où `InferenceLoadMonitor`
         * juge déjà la latence bout-en-bout anormale (4 × le budget d'une frame, soit ~133 à 200 ms
         * selon le palier, 30 à 20 fps) -- un ordre de grandeur de marge, pas deux comme l'affirmait
         * la première version de ce commentaire : une frame qui n'est pas revenue après ça ne
         * reviendra plus, MediaPipe l'a jetée.
         */
        internal const val IN_FLIGHT_MAX_AGE_MS = 2_000L

        /**
         * Parmi des timestamps de frames en vol (clés de `inFlightBitmaps`, qui sont aussi leur
         * instant de soumission en `uptimeMillis`), ceux qui ont dépassé [maxAgeMs] à l'instant
         * [nowMs] -- strictement plus vieux, une frame pile à la limite n'est pas encore périmée.
         * Extrait en fonction pure (aucune dépendance Android, même principe que
         * [rotatedDimensions]) pour être testable en JVM, voir `CameraControllerTest`.
         */
        internal fun expiredFrameTimestamps(
            inFlightFrameTimesMs: Collection<Long>,
            nowMs: Long,
            maxAgeMs: Long = IN_FLIGHT_MAX_AGE_MS,
        ): List<Long> = inFlightFrameTimesMs.filter { nowMs - it > maxAgeMs }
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

    // --- Débit cible (palier) : évite de traiter plus de frames que nécessaire sur les appareils
    // d'entrée de gamme (voir TrackingTierSelector.targetFps, jusqu'ici jamais appliqué nulle
    // part). La frame est ignorée AVANT toute allocation/rotation -- c'est là qu'est le coût réel. ---
    @Volatile private var targetFps: Int = initialTargetFps.coerceAtLeast(1)
    private var lastAcceptedFrameElapsedMs: Long = 0L

    // --- Pool de bitmaps réutilisés pour éviter une allocation à chaque frame (c'était le
    // principal point chaud du pipeline). Un bitmap n'est rendu au pool des "libres" qu'une fois
    // que MediaPipe a fini de le lire (voir releaseFrame(), appelé depuis FaceLandmarkerHelper
    // quand le résultat de CE frame précis arrive) -- jamais réécrit pendant qu'il est encore en
    // cours d'analyse. Accès protégé par [poolLock] car releaseFrame() est appelé depuis le thread
    // de callback de MediaPipe, différent de celui de la caméra.
    //
    // Suivi par timestamp de frame (Long), PAS par l'objet MPImage lui-même : MediaPipe peut très
    // bien convertir/envelopper l'image en interne avant de l'échoir dans le résultat, auquel cas
    // ce n'est plus le même objet et une comparaison par identité ne matche jamais -- observé en
    // pratique : le pool se bloquait après [MAX_TRACKED_BITMAPS] frames (plus aucune ne se
    // libérait), gelant tout le tracking (plus de données envoyées à VBridger/VMC) après un très
    // court instant. Le timestamp, lui, est garanti par l'API LIVE_STREAM d'être renvoyé identique
    // via FaceLandmarkerResult.timestampMs(). ---
    //
    // ⚠️ Récupération des frames abandonnées (revue de code du 16 novembre 2026, point 4.1) : en
    // mode LIVE_STREAM, MediaPipe jette silencieusement les frames qu'il ne peut pas traiter à
    // temps -- aucun callback, aucune erreur, le timestamp ne revient jamais. Avant ce correctif,
    // chaque frame jetée était un slot perdu pour toujours : après MAX_TRACKED_BITMAPS abandons,
    // acquirePooledBitmap() renvoyait null à chaque appel et le tracking était gelé jusqu'au
    // redémarrage de l'app, sans log, l'aperçu caméra continuant de tourner normalement (et entre
    // le deuxième et le troisième abandon, le pipeline dégradait déjà en série sur un seul slot).
    // ArCoreHeadPoseTracker se protégeait déjà de ce cas (purge du plus ancien quand son cache est
    // plein) ; ce fichier non. Le correctif tient à ce que la clé de inFlightBitmaps EST l'instant
    // de soumission (uptimeMillis, voir processFrame) : une entrée plus vieille que
    // IN_FLIGHT_MAX_AGE_MS est récupérée dans freeBitmaps par reclaimExpiredFrames(), appelée sous
    // poolLock à chaque acquisition (et journalisée après, hors verrou). Un résultat qui arriverait quand même très tard pour un tel
    // timestamp tombe sur un releaseFrame()/peekPooledBitmap() à null -- inoffensif.
    private val poolLock = Any()
    private val freeBitmaps = ArrayDeque<Bitmap>()
    private val inFlightBitmaps = HashMap<Long, Bitmap>()
    // Écrits uniquement dans logReclaimedFrames(), HORS poolLock : confinés au thread caméra
    // (acquirePooledBitmap() n'est appelée que depuis processFrame(), sur cameraExecutor à thread
    // unique), donc sans verrou. Le premier abandon est journalisé en WARN pour rester
    // diagnosticable dans le fichier exportable ; les suivants seulement en DEBUG (no-op hors build
    // debug) -- une panne de charge se répète, elle n'a pas à noyer le fichier, même leçon que
    // IFacialMocapSender.startListening().
    private var reclaimedFrameCount: Int = 0
    private var reclaimWarned: Boolean = false

    // Bitmap tampon pour la copie brute (avant rotation) -- purement transitoire, entièrement
    // écrit puis lu de façon synchrone dans processFrame() sur l'unique thread caméra : aucun
    // risque à le réutiliser directement, contrairement aux bitmaps du pool ci-dessus qui partent
    // vers MediaPipe.
    private var rawScratchBitmap: Bitmap? = null
    private var cachedRotationDegrees: Int = Int.MIN_VALUE
    private var cachedRotationMatrix: Matrix? = null
    private val rotationPaint = Paint().apply { isFilterBitmap = false }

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
            lastAcceptedFrameElapsedMs = nowElapsed

            val rotationDegrees = proxy.imageInfo.rotationDegrees
            val (outWidth, outHeight) = rotatedDimensions(proxy.width, proxy.height, rotationDegrees)

            val target = acquirePooledBitmap(outWidth, outHeight)
                // Pool épuisé : MediaPipe a plusieurs frames de retard -- on laisse tomber celle-ci
                // plutôt que d'attendre ou d'allouer indéfiniment.
                ?: return

            if (rotationDegrees == 0) {
                target.copyPixelsFromBuffer(proxy.planes[0].buffer)
            } else {
                val raw = rawScratchBitmap?.takeIf { it.width == proxy.width && it.height == proxy.height }
                    ?: Bitmap.createBitmap(proxy.width, proxy.height, Bitmap.Config.ARGB_8888)
                        .also { rawScratchBitmap = it }
                raw.copyPixelsFromBuffer(proxy.planes[0].buffer)

                // L'angle de rotation caméra est constant pour toute la session (app verrouillée
                // portrait) -- la matrice n'est donc recalculée que si jamais il change.
                if (cachedRotationDegrees != rotationDegrees) {
                    cachedRotationDegrees = rotationDegrees
                    cachedRotationMatrix = Matrix().apply {
                        postRotate(rotationDegrees.toFloat())
                        val bounds = RectF(0f, 0f, proxy.width.toFloat(), proxy.height.toFloat())
                        mapRect(bounds)
                        postTranslate(-bounds.left, -bounds.top)
                    }
                }
                Canvas(target).drawBitmap(raw, cachedRotationMatrix!!, rotationPaint)
            }

            val mpImage = BitmapImageBuilder(target).build()
            val frameTimeMs = SystemClock.uptimeMillis()
            synchronized(poolLock) { inFlightBitmaps[frameTimeMs] = target }
            onFrame(mpImage, frameTimeMs)
        }
    }

    /**
     * À appeler une fois que MediaPipe a terminé de traiter le frame portant ce timestamp (voir
     * [com.guyiome.androidmocap.tracking.FaceLandmarkerHelper], qui le reçoit en écho via
     * `FaceLandmarkerResult.timestampMs()`) -- rend son bitmap réutilisable pour une frame future,
     * sans jamais risquer d'écraser une image encore en cours d'analyse.
     */
    fun releaseFrame(frameTimeMs: Long) {
        val bitmap = synchronized(poolLock) { inFlightBitmaps.remove(frameTimeMs) } ?: return
        synchronized(poolLock) { freeBitmaps.addLast(bitmap) }
    }

    /**
     * Lecture seule d'un bitmap encore "en vol" dans le pool, SANS le retirer (contrairement à
     * [releaseFrame]) -- destiné à un accès pixel synchrone et de courte durée (cascade de
     * détection de la langue tirée, étage 2) pendant la fenêtre garantie
     * où ce frame n'a pas encore été recyclé : `FaceLandmarkerHelper.onLiveStreamResult()` appelle
     * `onResult(...)` (= `MainViewModel.handleTrackingResult()`) *avant* `onFrameProcessed(...)` (=
     * `releaseFrame()`), de façon synchrone sur le même thread -- appeler exclusivement depuis
     * `handleTrackingResult()`. Ne JAMAIS conserver la référence retournée au-delà de cet appel
     * synchrone (aucune coroutine, aucun état Compose) : le bitmap peut être réécrit dès que
     * `releaseFrame()` a été appelé pour ce timestamp.
     */
    fun peekPooledBitmap(frameTimeMs: Long): Bitmap? = synchronized(poolLock) { inFlightBitmaps[frameTimeMs] }

    /**
     * À appeler sous [poolLock]. Rend à [freeBitmaps] les bitmaps des frames dont MediaPipe n'a
     * jamais renvoyé le résultat (voir le commentaire de `inFlightBitmaps`) -- sans quoi le pool
     * s'épuisait définitivement sous charge. Le seuil [IN_FLIGHT_MAX_AGE_MS] rend quasi impossible
     * de récupérer une frame que MediaPipe serait encore en train de lire (simplement en retard,
     * pas jetée) ; si ça arrivait malgré tout, MediaPipe lirait une image partiellement réécrite le
     * temps d'une frame -- une détection bruitée, jamais un plantage (il ne fait que lire l'image).
     *
     * Renvoie le nombre de frames récupérées et ne journalise rien elle-même : le journal est écrit
     * par [logReclaimedFrames], après relâchement du verrou (voir son kdoc).
     */
    private fun reclaimExpiredFrames(): Int {
        if (inFlightBitmaps.isEmpty()) return 0
        val expired = expiredFrameTimestamps(inFlightBitmaps.keys, SystemClock.uptimeMillis())
        for (frameTimeMs in expired) {
            inFlightBitmaps.remove(frameTimeMs)?.let { freeBitmaps.addLast(it) }
        }
        return expired.size
    }

    /**
     * Journalise une récupération de [reclaimExpiredFrames] -- à appeler **hors** [poolLock],
     * depuis le thread caméra uniquement (voir `reclaimedFrameCount`). Hors verrou parce que
     * `AppLog.w()` persiste dans le fichier exportable en le relisant puis en le réécrivant en
     * entier (jusqu'à ~1,5 Mo) : sous poolLock, ce serait autant de temps pendant lequel
     * `releaseFrame()`, sur le thread de callback MediaPipe, resterait bloqué (relecture du
     * 18 novembre 2026 du correctif 4.1).
     */
    private fun logReclaimedFrames(count: Int) {
        reclaimedFrameCount += count
        if (!reclaimWarned) {
            reclaimWarned = true
            AppLog.w(
                TAG,
                "MediaPipe a abandonné $count frame(s) sans résultat (charge), slot(s) du pool " +
                    "récupéré(s) après ${IN_FLIGHT_MAX_AGE_MS} ms -- avertissement émis une seule fois, " +
                    "les récupérations suivantes ne sont tracées qu'en debug",
            )
        } else {
            AppLog.d(TAG, "Frames abandonnées récupérées : +$count (total $reclaimedFrameCount)")
        }
    }

    private fun acquirePooledBitmap(width: Int, height: Int): Bitmap? {
        var reclaimed = 0
        val bitmap = synchronized(poolLock) {
            reclaimed = reclaimExpiredFrames()
            val match = freeBitmaps.firstOrNull { it.width == width && it.height == height }
            if (match != null) {
                freeBitmaps.remove(match)
                return@synchronized match
            }
            // Bitmaps libres d'une taille différente (résolution caméra changée en cours de route,
            // cas rare) : on les abandonne plutôt que de les garder indéfiniment en mémoire.
            freeBitmaps.clear()
            if (inFlightBitmaps.size >= MAX_TRACKED_BITMAPS) return@synchronized null
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        if (reclaimed > 0) logReclaimedFrames(reclaimed)
        return bitmap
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
