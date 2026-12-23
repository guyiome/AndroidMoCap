package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Couvre [newTongueCalibrationRecording], [TongueCalibrationRecordingState.tick] et `.result()` -- purs, JVM. */
class TongueCalibrationRecordingStateTest {

    private val recording = 1000L
    private val prepare = 500L

    private fun TongueCalibrationRecordingState.step(elapsedMs: Long, embedding: FloatArray? = null) =
        tick(elapsedMs, embedding, recordingDurationMs = recording, prepareDurationMs = prepare)

    /** Avance jusqu'au début de [target], sans enregistrer d'exemple en chemin. */
    private fun stateAt(target: TongueCalibrationPhase): TongueCalibrationRecordingState {
        var state = newTongueCalibrationRecording()
        while (state.phase != target) state = state.step(if (state.phase.isPreparation) prepare else recording)
        return state
    }

    @Test
    fun `enchaine les trois poses, chacune precedee d'une pause`() {
        var state = newTongueCalibrationRecording()
        val phases = mutableListOf(state.phase)
        while (state.phase != TongueCalibrationPhase.DONE) {
            state = state.step(if (state.phase.isPreparation) prepare else recording)
            assertEquals(0L, state.elapsedMsInPhase)
            phases += state.phase
        }
        assertEquals(
            listOf(
                TongueCalibrationPhase.PREPARE_TONGUE_OUT,
                TongueCalibrationPhase.RECORDING_TONGUE_OUT,
                TongueCalibrationPhase.PREPARE_TONGUE_IN,
                TongueCalibrationPhase.RECORDING_TONGUE_IN,
                TongueCalibrationPhase.PREPARE_MOUTH_OPEN,
                TongueCalibrationPhase.RECORDING_MOUTH_OPEN,
                TongueCalibrationPhase.DONE,
            ),
            phases,
        )
    }

    @Test
    fun `reste dans la phase juste avant sa frontiere, en pause comme en enregistrement`() {
        val preparing = newTongueCalibrationRecording().step(prepare - 1)
        assertEquals(TongueCalibrationPhase.PREPARE_TONGUE_OUT, preparing.phase)
        assertEquals(prepare - 1, preparing.elapsedMsInPhase)
        val recordingState = stateAt(TongueCalibrationPhase.RECORDING_MOUTH_OPEN).step(recording - 1)
        assertEquals(TongueCalibrationPhase.RECORDING_MOUTH_OPEN, recordingState.phase)
        assertEquals(TongueCalibrationPhase.DONE, recordingState.step(1).phase)
    }

    @Test
    fun `chaque pose range ses exemples a part, une pause n'enregistre rien`() {
        fun counts(phase: TongueCalibrationPhase): List<Int> = stateAt(phase).step(300, floatArrayOf(1f))
            .let { listOf(it.tongueOutSamples.size, it.tongueInSamples.size, it.mouthOpenSamples.size) }
        assertEquals(listOf(1, 0, 0), counts(TongueCalibrationPhase.RECORDING_TONGUE_OUT))
        assertEquals(listOf(0, 1, 0), counts(TongueCalibrationPhase.RECORDING_TONGUE_IN))
        assertEquals(listOf(0, 0, 1), counts(TongueCalibrationPhase.RECORDING_MOUTH_OPEN))
        TongueCalibrationPhase.entries.filter { it.isPreparation }.forEach { assertEquals(listOf(0, 0, 0), counts(it)) }
    }

    @Test
    fun `le debut d'une pose n'est pas retenu, le temps de la prendre`() {
        val settling = stateAt(TongueCalibrationPhase.RECORDING_TONGUE_IN).step(249, floatArrayOf(9f))
        assertEquals(0, settling.tongueInSamples.size)
        assertEquals(1, settling.step(1, floatArrayOf(1f)).tongueInSamples.size)
    }

    @Test
    fun `le dernier exemple d'une pose compte, celui qui la fait finir`() {
        val state = stateAt(TongueCalibrationPhase.RECORDING_TONGUE_OUT).step(recording, floatArrayOf(1f))
        assertEquals(TongueCalibrationPhase.PREPARE_TONGUE_IN, state.phase)
        assertEquals(1, state.tongueOutSamples.size)
    }

    @Test
    fun `sans embedding, le temps avance quand meme`() {
        val state = stateAt(TongueCalibrationPhase.RECORDING_TONGUE_OUT).step(100)
        assertEquals(0, state.tongueOutSamples.size)
        assertEquals(100L, state.elapsedMsInPhase)
    }

    @Test
    fun `tick est sans effet avant le depart et apres la fin`() {
        val idle = TongueCalibrationRecordingState()
        assertSame(idle, idle.step(100, floatArrayOf(1f)))
        val done = stateAt(TongueCalibrationPhase.DONE)
        assertSame(done, done.step(100, floatArrayOf(1f)))
    }

    /** Calibration complète à 20 images/s. [keep] dit si l'image donne un exemple exploitable. */
    private fun fullCalibration(keep: (TongueCalibrationPhase, elapsedMs: Long) -> Boolean = { _, _ -> true }): TongueCalibrationRecordingState {
        var state = newTongueCalibrationRecording()
        while (state.phase != TongueCalibrationPhase.DONE) {
            assertNull(state.result())
            val sample = when (state.phase) {
                TongueCalibrationPhase.RECORDING_TONGUE_OUT -> floatArrayOf(1f, 0f)
                TongueCalibrationPhase.RECORDING_TONGUE_IN -> floatArrayOf(0f, 0f)
                else -> floatArrayOf(0f, 1f)
            }
            state = state.step(50, sample.takeIf { keep(state.phase, state.elapsedMsInPhase) })
        }
        return state
    }

    @Test
    fun `result attend la fin et assez d'exemples dans les trois poses`() {
        assertNotNull(fullCalibration().result())
    }

    @Test
    fun `une pose presque sans image exploitable est refusee, pas apprise -- non-regression`() {
        for (phase in listOf(TongueCalibrationPhase.RECORDING_TONGUE_OUT, TongueCalibrationPhase.RECORDING_TONGUE_IN, TongueCalibrationPhase.RECORDING_MOUTH_OPEN)) {
            assertNull("$phase", fullCalibration { current, elapsedMs -> current != phase || elapsedMs >= recording - 200 }.result())
        }
    }
}
