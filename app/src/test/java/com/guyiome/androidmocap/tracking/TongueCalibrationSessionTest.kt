package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [TongueCalibrationSession] -- pur, JVM. Les courses entre threads sont rejouées sur un seul, au moment exact où elles gênent. */
class TongueCalibrationSessionTest {

    private val frameMs = 33L
    private val recordingMs = 1000L

    /** Fait défiler les images jusqu'à la fin de la dernière pose. Un exemple différent par pose, sauf si [usable] dit non. */
    private fun TongueCalibrationSession.runToTheEnd(fromMs: Long = 0L, usable: Boolean = true): TongueCalibrationRecordingState {
        var state = start()
        var now = fromMs
        while (state.phase != TongueCalibrationPhase.DONE) {
            now += frameMs
            val sample = floatArrayOf(if (state.phase == TongueCalibrationPhase.RECORDING_TONGUE_OUT) 1f else 0f, state.elapsedMsInPhase / 1000f)
            state = tick(now, recordingMs) { sample.takeIf { usable } }!!
        }
        return state
    }

    @Test
    fun `une calibration complete donne un modele et revient au repos`() {
        val session = TongueCalibrationSession()
        assertNotNull(session.finish(session.runToTheEnd())!!.classifier)
        assertFalse(session.isActive)
    }

    @Test
    fun `sans image exploitable, la fin est annoncee sans modele`() {
        val session = TongueCalibrationSession()
        assertNull(session.finish(session.runToTheEnd(usable = false))!!.classifier)
        assertFalse(session.isActive)
    }

    @Test
    fun `annulee pendant le calcul d'une image, elle ne repart pas -- non-regression`() {
        val session = TongueCalibrationSession()
        session.start()
        assertNull(session.tick(0L, recordingMs) { session.cancel(); floatArrayOf(1f) })
        assertFalse(session.isActive)
        assertNull(session.tick(frameMs, recordingMs) { error("plus rien ne doit etre calcule") })
    }

    @Test
    fun `relancee pendant le calcul d'une image, seul le nouveau depart compte`() {
        val session = TongueCalibrationSession()
        session.start()
        var restarted: TongueCalibrationRecordingState? = null
        assertNull(session.tick(0L, recordingMs) { restarted = session.start(); floatArrayOf(1f) })
        assertTrue(session.isCurrent(restarted!!))
    }

    @Test
    fun `annulee pendant l'apprentissage, elle ne garde rien -- non-regression`() {
        val session = TongueCalibrationSession()
        val done = session.runToTheEnd()
        session.cancel()
        assertNull(session.finish(done))
    }

    @Test
    fun `une nouvelle calibration ne compte pas le temps passe depuis la precedente`() {
        val session = TongueCalibrationSession()
        session.finish(session.runToTheEnd())
        session.start()
        val first = session.tick(3_600_000L, recordingMs) { null }!!
        assertEquals(TongueCalibrationPhase.PREPARE_TONGUE_OUT, first.phase)
        assertEquals(0L, first.elapsedMsInPhase)
    }

    @Test
    fun `rien ne tourne avant le depart`() {
        val session = TongueCalibrationSession()
        assertFalse(session.isActive)
        assertNull(session.tick(0L, recordingMs) { error("rien ne doit etre calcule") })
    }
}
