package com.guyiome.androidmocap.settings

import com.guyiome.androidmocap.logging.AppLog
import com.guyiome.androidmocap.tracking.TongueClassifier
import java.io.File
import java.util.Locale

/**
 * Stockage du modèle appris à la calibration (étage 3 de la cascade langue tirée) -- `filesDir`
 * plutôt que DataStore (pensé pour des préférences scalaires, pas des
 * tableaux de floats). Encodage CSV texte (une ligne de poids, une ligne pour le biais, valeurs séparées par des
 * virgules, `"%.8f"`) plutôt que binaire : un embedding MobileNetV3 fait au plus quelques Ko en
 * texte, largement en dessous de tout souci de taille -- le texte reste inspectable à l'œil (ouvrir
 * le fichier suffit à vérifier que la calibration n'est pas vide/corrompue), même arbitrage
 * simplicité > compacité que le reste du stockage `filesDir` de ce projet (`AppLog`, texte plat).
 * Pas de JSON malgré kotlinx.serialization déjà présent ailleurs dans le projet : un tableau de floats et un nombre
 * ne justifient pas cet overhead ici, le CSV est strictement plus simple pour ce cas précis. Suit
 * exactement le patron `AppLog.init(filesDir)` : `File` brut, `runCatching`, aucune exception ne
 * doit remonter jusqu'à l'appelant.
 */
internal class TongueCalibrationStore(private val filesDir: File) {

    private companion object {
        private const val TAG = "TongueCalibrationStore"

        // ⚠️ À changer dès que l'image analysée change (recadrage, orientation, modèle) : un
        // classement appris sur l'ancienne image se relirait sans erreur et donnerait des résultats
        // faux. "_v2" depuis le 23 décembre 2026 (recadrage aligné sur le visage, voir
        // LipLandmarks.kt).
        private const val FILE_NAME = "tongue_calibration_v2.csv"
        private const val OBSOLETE_FILE_NAME = "tongue_calibration.csv"
    }

    /** `null` si jamais calibré, fichier absent, d'un ancien format, ou corrompu -- traité comme "jamais
     *  calibré" plutôt que de planter, cohérent avec la discipline "honnêteté du signal" du reste
     *  de la cascade : mieux vaut repartir de zéro que d'utiliser une référence à moitié lue. */
    fun load(): TongueClassifier? = runCatching {
        File(filesDir, OBSOLETE_FILE_NAME).delete()
        val file = File(filesDir, FILE_NAME)
        if (!file.exists()) return null
        val lines = file.readLines()
        if (lines.size < 2) return null
        val weights = lines[0].split(",").map { it.toFloat() }.toFloatArray()
        val bias = lines[1].split(",").map { it.toFloat() }.singleOrNull() ?: return null
        TongueClassifier(weights, bias)
    }.onFailure {
        AppLog.w(TAG, "Échec lecture calibration langue, traitée comme absente", it)
    }.getOrNull()

    fun save(classifier: TongueClassifier) {
        runCatching {
            filesDir.mkdirs()
            val file = File(filesDir, FILE_NAME)
            // Locale.ROOT explicite, pas la locale par défaut de l'appareil -- "%.8f" en français
            // écrit une virgule décimale ("-0,00334370"), qui collisionne avec le séparateur CSV et
            // coupe chaque nombre en deux à la relecture. Bug réel trouvé sur device le 11 août 2026 :
            // un vecteur de ~1024 valeurs se relisait à 2048, la comparaison de similarité tombait à
            // 0.0 en permanence (incompatibilité de taille au moment du classement) -- silencieux, sans
            // exception, donc jamais détecté par `load()`. Voir TongueCalibrationStoreTest pour le
            // test de non-régression sous locale française.
            val text = buildString {
                appendLine(classifier.weights.joinToString(",") { "%.8f".format(Locale.ROOT, it) })
                appendLine("%.8f".format(Locale.ROOT, classifier.bias))
            }
            file.writeText(text)
        }.onFailure {
            AppLog.e(TAG, "Échec écriture calibration langue", it)
        }
    }

    fun clear() {
        runCatching { File(filesDir, FILE_NAME).delete() }
            .onFailure { AppLog.w(TAG, "Échec suppression calibration langue", it) }
    }
}
