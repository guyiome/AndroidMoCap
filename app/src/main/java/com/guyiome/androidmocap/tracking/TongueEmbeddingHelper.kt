package com.guyiome.androidmocap.tracking

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.MediaPipeException
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import com.guyiome.androidmocap.R
import com.guyiome.androidmocap.logging.AppLog

/**
 * Enrobe MediaPipe Image Embedder pour l'étage 3 de la cascade de détection de la langue tirée
 * -- même mécanique de repli GPU->CPU que [FaceLandmarkerHelper], mais en [RunningMode.IMAGE] : l'embedding
 * ne tourne que sur de rares frames déjà filtrées par les étages 1+2 (quelques Hz au plus), sans lien
 * entre elles, pas sur le flux du tracking.
 *
 * Le modèle (`image_embedder.tflite`, MobileNetV3-small) est appliqué sur le recadrage buccal --
 * une image très différente de ce sur quoi ce modèle a été entraîné (photos naturelles). Ce n'est
 * pas un problème : la calibration personnelle ne dépend pas de ce que l'embedding "signifie"
 * sémantiquement, seulement qu'il soit cohérent entre "langue dehors" et "langue rentrée" pour ce
 * recadrage précis, cette caméra précise, cet utilisateur précis. Ne pas prendre ce choix de modèle
 * pour un bug si les embeddings bruts semblent "n'importe quoi" pris isolément.
 *
 * Instancié uniquement quand `tongueOutDetectionEnabled` est actif (voir `MainViewModel`) -- pas de
 * façon inconditionnelle comme [FaceLandmarkerHelper], pour ne pas charger un second modèle ni
 * réserver de délégué GPU/CPU pour les utilisateurs qui ne touchent jamais cette fonctionnalité
 * expérimentale.
 */
class TongueEmbeddingHelper(
    private val context: Context,
    private val tierConfig: TierConfig,
    private val forceGpuUnavailable: Boolean = false,
    private val onError: (String) -> Unit,
) {
    companion object {
        private const val TAG = "TongueEmbeddingHelper"

        /** Doit être téléchargé manuellement et placé dans app/src/main/assets -- voir le README. */
        private const val MODEL_ASSET_PATH = "image_embedder.tflite"

        /** Nom de son fichier dans le cache GPU, voir [gpuOptionsWithKernelCache]. */
        private const val KERNEL_CACHE_NAME = "image_embedder"
    }

    private var imageEmbedder: ImageEmbedder? = null

    /** Délégué effectivement actif après création. */
    var activeDelegateIsGpu: Boolean = false
        private set

    /**
     * Renvoie `true` si un embedder utilisable a été créé (GPU ou CPU), `false` si les deux ont
     * échoué -- cas typique : [MODEL_ASSET_PATH] absent des assets.
     *
     * Ce retour existe parce que l'appelant DOIT pouvoir distinguer succès et échec : signaler
     * l'échec uniquement via [onError] ne suffisait pas, et `MainViewModel` mémorisait puis
     * annonçait comme initialisée une instance qui ne l'était pas (voir son
     * `ensureTongueEmbeddingHelper()`).
     */
    fun setup(): Boolean {
        if (tierConfig.preferGpuDelegate && !forceGpuUnavailable) {
            // Second essai sans le cache, même raison que dans FaceLandmarkerHelper.setup().
            val gpuOk = tryCreateEmbedder(Delegate.GPU, gpuOptionsWithKernelCache(context, KERNEL_CACHE_NAME)) ||
                tryCreateEmbedder(Delegate.GPU)
            if (gpuOk) {
                activeDelegateIsGpu = true
                return true
            }
            AppLog.w(TAG, "Délégué GPU indisponible sur cet appareil, repli sur CPU.")
        }
        val cpuOk = tryCreateEmbedder(Delegate.CPU)
        activeDelegateIsGpu = false
        if (!cpuOk) {
            onError(context.getString(R.string.error_tongue_embedder_init_failed))
        }
        return cpuOk
    }

    private fun tryCreateEmbedder(delegate: Delegate, gpuOptions: BaseOptions.DelegateOptions? = null): Boolean {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET_PATH)
                .setDelegate(delegate)
                .apply { if (gpuOptions != null) setDelegateOptions(gpuOptions) }
                .build()

            val options = ImageEmbedder.ImageEmbedderOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                // L2-normalisé, et à garder ainsi : le modèle appris à la calibration dépend de
                // l'échelle des embeddings. Retirer la normalisation fausserait, sans aucune erreur,
                // toutes les calibrations déjà enregistrées.
                .setL2Normalize(true)
                // Embeddings flottants, pas quantifiés -- classifyTongueScore (TongueEmbeddingClassifier.kt)
                // travaille sur FloatArray, un embedding quantifié demanderait une comparaison différente.
                .setQuantize(false)
                .build()

            imageEmbedder?.close()
            imageEmbedder = ImageEmbedder.createFromOptions(context, options)
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Échec de création de l'ImageEmbedder avec delegate=$delegate, cache=${gpuOptions != null}", e)
            false
        }
    }

    /**
     * Calcule l'embedding de [bitmap] (image de la bouche déjà découpée et redressée, voir
     * [renderMouthBitmap]) -- appel synchrone, à ne faire que sur des frames candidates déjà filtrées
     * par les étages 1+2, jamais en continu. `null` en cas d'échec (embedder pas prêt, image
     * invalide, aucun embedding renvoyé) plutôt qu'une exception -- même contrat que
     * `sampleMouthTonguePixelRatio` (MainViewModel.kt) dans le même genre de situation.
     */
    @Synchronized
    fun embed(bitmap: Bitmap): FloatArray? {
        val embedder = imageEmbedder ?: return null
        return try {
            val mpImage = BitmapImageBuilder(bitmap).build()
            val embeddings = embedder.embed(mpImage).embeddingResult().embeddings()
            if (embeddings.isEmpty()) null else embeddings[0].floatEmbedding()
        } catch (e: Exception) {
            AppLog.e(TAG, "Échec du calcul d'embedding langue", e)
            null
        }
    }

    /**
     * Attend la fin d'un [embed] en cours (`@Synchronized` sur les deux) : le réglage peut être éteint pendant
     * qu'il calcule sur un autre fil, et fermer MediaPipe à ce moment-là fait planter l'app.
     */
    @Synchronized
    fun close() {
        try {
            imageEmbedder?.close()
        } catch (e: MediaPipeException) {
            // Même cas que dans FaceLandmarkerHelper.close().
            AppLog.w(TAG, "Erreur à la fermeture de l'ImageEmbedder", e)
        }
        imageEmbedder = null
    }
}
