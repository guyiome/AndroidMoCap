package com.guyiome.androidmocap.tracking

import android.content.Context
import com.google.mediapipe.tasks.core.BaseOptions.DelegateOptions
import java.io.File

/**
 * Réglages GPU qui gardent, d'un lancement à l'autre, les programmes compilés pour la carte graphique du
 * téléphone. Mesuré sur un ROG Phone II : 0,5 à 0,7 s de chargement au lieu de 3,6. Sans effet là où le
 * pilote ne s'y prête pas (aucun fichier créé sur un RedMagic 11 Pro, déjà rapide).
 *
 * `codeCacheDir` : Android le vide à chaque mise à jour de l'app ou du système. Un fichier abîmé, ou
 * fait par un autre pilote graphique, est ignoré par TensorFlow Lite puis refait.
 *
 * ⚠️ En revanche, si le fichier ne peut pas être **écrit** (disque plein), MediaPipe refuse de créer le
 * modèle sur GPU. L'appelant doit donc réessayer sans ce cache avant de se rabattre sur le processeur.
 *
 * [modelName] distingue les fichiers : deux modèles ne doivent pas partager le même.
 */
internal fun gpuOptionsWithKernelCache(context: Context, modelName: String): DelegateOptions.GpuOptions {
    val directory = File(context.codeCacheDir, "mediapipe_gpu").apply { mkdirs() }
    return DelegateOptions.GpuOptions.builder()
        .setCachedKernelPath(directory.path)
        .setModelToken(modelName)
        .build()
}
