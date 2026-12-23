package com.guyiome.androidmocap.tracking

import java.util.concurrent.atomic.AtomicReference

/**
 * Calibration en cours, partagée entre deux threads : le principal la lance et l'annule ([start],
 * [cancel]), celui de MediaPipe la fait avancer ([tick], [finish]). Aucune dépendance Android.
 *
 * Règle unique : une annulation ou un nouveau départ l'emporte toujours sur un calcul déjà commencé.
 * Écrasée par lui, une annulation serait perdue, la calibration continuerait en cachette et remplacerait
 * la bonne. D'où l'échange conditionnel plutôt qu'un simple champ.
 */
internal class TongueCalibrationSession {
    private val current = AtomicReference(TongueCalibrationRecordingState())
    private var lastTimestampMs: Long? = null

    val isActive: Boolean get() = current.get().phase.isActive

    /** `true` tant qu'aucune annulation ni aucun nouveau départ n'a remplacé [state]. */
    fun isCurrent(state: TongueCalibrationRecordingState): Boolean = current.get() === state

    fun start(): TongueCalibrationRecordingState {
        // Avant la machine, jamais après : le premier tick peut suivre immédiatement, et un horodatage
        // d'une calibration précédente clôturerait aussitôt la première pause.
        lastTimestampMs = null
        return newTongueCalibrationRecording().also(current::set)
    }

    /** Sans effet s'il n'y a pas de calibration en cours. */
    fun cancel() = current.set(TongueCalibrationRecordingState())

    /**
     * Avance d'une image. [embedding] n'est calculé que si une calibration est en cours. Renvoie le nouvel
     * état, ou `null` s'il n'y a rien à faire avancer, y compris quand la calibration a été annulée ou
     * relancée pendant ce calcul.
     */
    fun tick(timestampMs: Long, recordingDurationMs: Long, embedding: () -> FloatArray?): TongueCalibrationRecordingState? {
        val before = current.get()
        if (!before.phase.isActive) return null
        val elapsedMs = lastTimestampMs?.let { timestampMs - it } ?: 0L
        lastTimestampMs = timestampMs
        val after = before.tick(elapsedMs, embedding(), recordingDurationMs = recordingDurationMs)
        return after.takeIf { current.compareAndSet(before, after) }
    }

    /** [classifier] : `null` si les exemples ne suffisent pas. [idle] : l'état au repos qui suit, voir [isCurrent]. */
    class Result(val classifier: TongueClassifier?, val idle: TongueCalibrationRecordingState)

    /**
     * Apprend le modèle de [done], arrivé en fin de dernière pose, et revient au repos. L'apprentissage
     * prend quelques dizaines de millisecondes, assez pour qu'une annulation tombe pendant : `null` alors,
     * rien ne doit être gardé.
     */
    fun finish(done: TongueCalibrationRecordingState): Result? {
        val classifier = done.result()
        val idle = TongueCalibrationRecordingState()
        return Result(classifier, idle).takeIf { current.compareAndSet(done, idle) }
    }
}
