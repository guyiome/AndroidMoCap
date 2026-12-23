package com.guyiome.androidmocap.tracking

/** Part de l'intervalle visé qu'une image peut avoir d'avance tout en étant acceptée. */
private const val EARLY_FRAME_TOLERANCE = 0.25f

/**
 * `true` si assez de temps a passé depuis la dernière image traitée pour tenir [targetFps] -- commun aux
 * deux sources caméra (`CameraController`, `ArCoreHeadPoseTracker`).
 *
 * La tolérance n'est pas du confort : une caméra à 30 images/s en livre une toutes les 33,3 ms, à
 * quelques millisecondes près. Exiger 33 ms pile, comme avant le 23 décembre 2026, rejetait celles
 * arrivées un peu tôt et faisait attendre la suivante -- jusqu'à diviser la cadence par deux quand la
 * caméra tourne justement à la cadence visée.
 */
internal fun isFrameDue(elapsedSinceLastMs: Long, targetFps: Int): Boolean =
    elapsedSinceLastMs >= 1000f / targetFps.coerceAtLeast(1) * (1f - EARLY_FRAME_TOLERANCE)

/** Cadence demandée à la caméra, quel que soit le palier : celui-ci ne fait que trier ensuite. */
internal const val CAMERA_FRAME_RATE = 30

/**
 * Cadence qu'un palier visant [targetFps] atteint vraiment : la caméra n'en livre pas plus de
 * [CAMERA_FRAME_RATE]. Base de la réduction en cas de chauffe : sans cette borne, la moitié des 60 du
 * palier OPTIMAL vaut la cadence de la caméra, et plus aucune image n'est sautée.
 */
internal fun achievableFrameRate(targetFps: Int): Int = targetFps.coerceAtMost(CAMERA_FRAME_RATE)

/**
 * Plage de cadence à demander à la caméra parmi [supported] (minimum, maximum) : celle qui atteint
 * [CAMERA_FRAME_RATE] en descendant le moins, idéalement 30 fixe. `null` si aucune ne l'atteint
 * exactement -- on laisse alors le choix à CameraX.
 *
 * Par défaut, CameraX retient une plage large (10 à 30) : en lumière faible, la caméra allonge la pose
 * et ralentit d'elle-même. Mesuré le 23 décembre 2026 sur un capteur placé sous l'écran (RedMagic 11
 * Pro) : 14 à 17 images/s dans une pièce ordinaire, avec d'autant plus de flou de bougé. L'image
 * est un peu plus sombre ou bruitée à cadence fixe ; pour suivre un visage, c'est le bon échange.
 */
internal fun steadyFrameRate(supported: Collection<Pair<Int, Int>>): Pair<Int, Int>? =
    supported.filter { (_, max) -> max == CAMERA_FRAME_RATE }.maxByOrNull { (min, _) -> min }
