package com.guyiome.androidmocap.tracking

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint

/** Côté de l'image rendue -- l'entrée de `image_embedder.tflite`, pour ne redimensionner qu'une fois. */
internal const val MOUTH_BITMAP_SIZE_PX = 224

/**
 * Découpe [crop] dans [source] et le redresse : nez en haut, menton en bas, quelle que soit la tenue
 * du téléphone. Lissé (`isFilterBitmap`), contrairement aux rotations par quarts de tour de
 * `CameraController`/`ArCoreHeadPoseTracker` : l'angle est ici quelconque et l'image agrandie. Ce qui
 * dépasse du cadre reste noir ([mouthCrop] garantit que ce n'est jamais la bouche ni la langue).
 *
 * Glue Android non testée en JVM (accès direct à un `Bitmap`) -- toute la géométrie est dans
 * [mouthCrop], pure et testée.
 */
internal fun renderMouthBitmap(source: Bitmap, crop: MouthCrop, sizePx: Int = MOUTH_BITMAP_SIZE_PX): Bitmap {
    val size = sizePx.toFloat()
    val matrix = Matrix().apply {
        // Trois points suffisent à une transformation affine (rotation + échelle + translation).
        setPolyToPoly(
            floatArrayOf(
                crop.topLeft.first, crop.topLeft.second,
                crop.topRight.first, crop.topRight.second,
                crop.bottomLeft.first, crop.bottomLeft.second,
            ),
            0,
            floatArrayOf(0f, 0f, size, 0f, 0f, size),
            0,
            3,
        )
    }
    val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    Canvas(output).drawBitmap(source, matrix, Paint().apply { isFilterBitmap = true })
    return output
}
