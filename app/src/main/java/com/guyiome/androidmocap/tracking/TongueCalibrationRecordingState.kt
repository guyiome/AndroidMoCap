package com.guyiome.androidmocap.tracking

/** Publique (pas `internal`) : exposée dans `MainUiState`, elle-même publique -- même précédent que
 *  `TrackingTier`. Déclarées dans l'ordre où elles s'enchaînent, voir [tick]. */
enum class TongueCalibrationPhase {
    IDLE,
    PREPARE_TONGUE_OUT,
    RECORDING_TONGUE_OUT,
    PREPARE_TONGUE_IN,
    RECORDING_TONGUE_IN,
    PREPARE_MOUTH_OPEN,
    RECORDING_MOUTH_OPEN,
    DONE,
}

/** Pause laissée pour prendre la pose, sans enregistrement. */
internal val TongueCalibrationPhase.isPreparation: Boolean
    get() = this == TongueCalibrationPhase.PREPARE_TONGUE_OUT ||
        this == TongueCalibrationPhase.PREPARE_TONGUE_IN ||
        this == TongueCalibrationPhase.PREPARE_MOUTH_OPEN

/** Issue d'une calibration -- l'écran doit annoncer ce qui s'est vraiment passé, pas le déduire d'une
 *  calibration précédente. Publique pour la même raison que [TongueCalibrationPhase]. */
enum class TongueCalibrationOutcome {
    SAVED,

    /** Pas assez d'images exploitables : visage hors champ, en pratique. L'ancienne calibration reste en place. */
    FAILED,

    /** Modèle d'image non chargé : poser ne servirait à rien, et mieux se cadrer non plus. */
    UNAVAILABLE,
}

/** Calibration en cours, pause comprise. */
internal val TongueCalibrationPhase.isActive: Boolean
    get() = this != TongueCalibrationPhase.IDLE && this != TongueCalibrationPhase.DONE

/**
 * Machine à état pure pilotant l'enregistrement d'une calibration de l'étage 3 -- même famille que
 * `CalibrationAnomalyState`/`ThermalThrottleState`, aucune dépendance Android, pilotée tick par tick
 * (temps écoulé + embedding optionnel de la frame) depuis `MainViewModel`.
 *
 * Trois poses, chacune précédée d'une pause pour la prendre (rien n'est enregistré pendant une pause :
 * une transition mal classée fausserait l'apprentissage) :
 *
 * 1. langue dehors, en la bougeant et en ouvrant plus ou moins la bouche ;
 * 2. langue rentrée, bouche en usage normal (parler, sourire, lèvre mordue) ;
 * 3. **bouche grande ouverte, langue rentrée** -- ajoutée le 23 décembre 2026. Demandée jusque-là en
 *    passant dans la pose 2, elle y manquait en pratique (mesuré sur device : bouche ouverte moins de
 *    deux secondes sur six), et "bouche ouverte" devenait alors le signe même d'une langue tirée.
 */
internal data class TongueCalibrationRecordingState(
    val phase: TongueCalibrationPhase = TongueCalibrationPhase.IDLE,
    val tongueOutSamples: List<FloatArray> = emptyList(),
    val tongueInSamples: List<FloatArray> = emptyList(),
    val mouthOpenSamples: List<FloatArray> = emptyList(),
    val elapsedMsInPhase: Long = 0L,
)

/** Unité de base réglable (panneau debug, `AppSettingsStore.tongueCalibrationRecordingDurationMs`) ;
 *  la durée réelle d'un enregistrement en est le multiple [CALIBRATION_RECORDING_MULTIPLIER]. */
internal const val DEFAULT_CALIBRATION_RECORDING_DURATION_MS = 3000L

/** Commun aux trois poses : chacune doit laisser le temps de varier le geste, pas juste de le tenir. */
internal const val CALIBRATION_RECORDING_MULTIPLIER = 2L

/**
 * Part du début de chaque enregistrement qui n'est pas retenue (1,5 s sur 6) : la consigne vient de
 * changer à l'écran, la pose n'est pas encore prise. Mesuré le 23 décembre 2026 sur une vraie
 * calibration : la langue était encore dehors pendant la première seconde de "langue rentrée", de quoi
 * apprendre l'inverse de ce qu'il faut. L'écarter fait passer la séparation des poses (AUC, sur des
 * exemples non appris) de 0,73 à 0,97.
 */
internal const val CALIBRATION_SETTLING_FRACTION = 0.25f

/** Durée de chaque pause de préparation -- valeur demandée par l'utilisateur (13 août 2026). */
internal const val DEFAULT_CALIBRATION_PREPARE_DURATION_MS = 3000L

/** Démarre par la première pause. Nommée différemment de `MainViewModel.startTongueCalibration()`,
 *  qui l'appelle, pour ne pas boucler sur la méthode membre. */
internal fun newTongueCalibrationRecording(): TongueCalibrationRecordingState =
    TongueCalibrationRecordingState(phase = TongueCalibrationPhase.PREPARE_TONGUE_OUT)

/**
 * Avance la machine de [elapsedMs]. [embedding] est ajouté aux exemples de la pose en cours, ignoré
 * pendant une pause et au début d'une pose ([CALIBRATION_SETTLING_FRACTION]), et peut être `null` (visage
 * perdu le temps d'une frame) : le temps s'écoule alors sans lui. Passe à la phase suivante une fois sa durée atteinte ou dépassée (`>=` : robuste à un pas
 * qui saute la frontière). No-op si déjà `IDLE` ou `DONE`.
 */
internal fun TongueCalibrationRecordingState.tick(
    elapsedMs: Long,
    embedding: FloatArray?,
    recordingDurationMs: Long = DEFAULT_CALIBRATION_RECORDING_DURATION_MS * CALIBRATION_RECORDING_MULTIPLIER,
    prepareDurationMs: Long = DEFAULT_CALIBRATION_PREPARE_DURATION_MS,
): TongueCalibrationRecordingState {
    if (!phase.isActive) return this
    val nextElapsed = elapsedMsInPhase + elapsedMs
    val recorded = if (embedding == null || nextElapsed < recordingDurationMs * CALIBRATION_SETTLING_FRACTION) {
        this
    } else {
        when (phase) {
            TongueCalibrationPhase.RECORDING_TONGUE_OUT -> copy(tongueOutSamples = tongueOutSamples + embedding)
            TongueCalibrationPhase.RECORDING_TONGUE_IN -> copy(tongueInSamples = tongueInSamples + embedding)
            TongueCalibrationPhase.RECORDING_MOUTH_OPEN -> copy(mouthOpenSamples = mouthOpenSamples + embedding)
            else -> this
        }
    }
    val phaseDurationMs = if (phase.isPreparation) prepareDurationMs else recordingDurationMs
    return if (nextElapsed >= phaseDurationMs) {
        recorded.copy(phase = TongueCalibrationPhase.entries[phase.ordinal + 1], elapsedMsInPhase = 0L)
    } else {
        recorded.copy(elapsedMsInPhase = nextElapsed)
    }
}

/** Modèle appris -- non-null seulement une fois `DONE`, avec assez d'exemples dans les trois poses. */
internal fun TongueCalibrationRecordingState.result(): TongueClassifier? =
    if (phase != TongueCalibrationPhase.DONE) null else trainTongueClassifier(tongueOutSamples, tongueInSamples, mouthOpenSamples)
