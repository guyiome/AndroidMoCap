package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [RestingFace], [RestMeter] et [withoutRest] -- purs, testables en JVM. */
class RestingFaceTest {

    private val delta = 0.001f
    private val face = RestingFace()

    private fun shapes(vararg scores: Pair<String, Float>) = scores.map { (name, score) -> BlendshapeScore(name, score) }

    /** Montre le même visage [frames] images, et rend la dernière réponse. */
    private fun show(frames: Int, vararg scores: Pair<String, Float>): Map<String, Float> {
        var result = emptyList<BlendshapeScore>()
        repeat(frames) { result = face.apply(shapes(*scores)) }
        return result.associate { it.name to it.score }
    }

    @Test
    fun `sans mise a zero, rien ne change`() {
        val shown = shapes("eyeSquintLeft" to 0.43f, "eyeSquintRight" to 0.28f)
        repeat(REST_FRAMES * 2) { assertEquals(shown, face.apply(shown)) }
    }

    @Test
    fun `apres la mise a zero, le visage detendu vaut zero des deux cotes`() {
        face.measure()
        val relaxed = show(REST_FRAMES, "eyeSquintLeft" to 0.43f, "eyeSquintRight" to 0.28f)
        assertEquals(0f, relaxed.getValue("eyeSquintLeft"), delta)
        assertEquals(0f, relaxed.getValue("eyeSquintRight"), delta)
    }

    @Test
    fun `une expression complete le reste`() {
        face.measure()
        show(REST_FRAMES, "eyeBlinkLeft" to 0.14f, "browDownLeft" to 0.35f)
        val closed = show(1, "eyeBlinkLeft" to 1f, "browDownLeft" to 1f)
        assertEquals(1f, closed.getValue("eyeBlinkLeft"), delta)
        assertEquals(1f, closed.getValue("browDownLeft"), delta)
    }

    @Test
    fun `un clignement pendant la mesure ne compte pas`() {
        face.measure()
        show(12, "eyeBlinkLeft" to 0.1f)
        show(5, "eyeBlinkLeft" to 0.9f)
        show(REST_FRAMES - 17, "eyeBlinkLeft" to 0.1f)
        assertEquals(0f, show(1, "eyeBlinkLeft" to 0.1f).getValue("eyeBlinkLeft"), delta)
        assertEquals(0.5f, show(1, "eyeBlinkLeft" to 0.55f).getValue("eyeBlinkLeft"), delta)
    }

    @Test
    fun `le regard droit devant devient le centre, dans les deux sens`() {
        face.measure()
        show(REST_FRAMES, "eyeLookUpLeft" to 0f, "eyeLookDownLeft" to 0.4f)
        val center = show(1, "eyeLookUpLeft" to 0f, "eyeLookDownLeft" to 0.4f)
        assertEquals(0f, center.getValue("eyeLookUpLeft"), delta)
        assertEquals(0f, center.getValue("eyeLookDownLeft"), delta)
        assertEquals(0.3f, show(1, "eyeLookUpLeft" to 0f, "eyeLookDownLeft" to 0.1f).getValue("eyeLookUpLeft"), delta)
    }

    @Test
    fun `un regard tres de cote pendant la mesure n'est recentre qu'a moitie`() {
        face.measure()
        show(REST_FRAMES, "eyeLookOutLeft" to 0.9f, "eyeLookInLeft" to 0f)
        assertEquals(0.4f, show(1, "eyeLookOutLeft" to 0.9f, "eyeLookInLeft" to 0f).getValue("eyeLookOutLeft"), delta)
    }

    @Test
    fun `une grimace tenue pendant la mesure n'efface pas l'expression`() {
        face.measure()
        show(REST_FRAMES, "mouthSmileLeft" to 0.9f)
        assertTrue(show(1, "mouthSmileLeft" to 0.9f).getValue("mouthSmileLeft") > 0.7f)
    }

    @Test
    fun `visage perdu un instant -- la mise a zero est gardee`() {
        face.measure()
        show(REST_FRAMES, "eyeSquintLeft" to 0.43f)
        assertEquals(emptyList<BlendshapeScore>(), face.apply(emptyList()))
        assertEquals(0f, show(1, "eyeSquintLeft" to 0.43f).getValue("eyeSquintLeft"), delta)
    }

    @Test
    fun `une nouvelle mise a zero remplace la precedente, une fois finie`() {
        face.measure()
        show(REST_FRAMES, "browDownLeft" to 0.2f)
        face.measure()
        assertEquals("pas encore finie", 0.25f, show(REST_FRAMES - 1, "browDownLeft" to 0.4f).getValue("browDownLeft"), delta)
        assertEquals(0f, show(1, "browDownLeft" to 0.4f).getValue("browDownLeft"), delta)
    }
}
