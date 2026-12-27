package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Couvre [gazeOf], [withGaze] et [withGazeAngles] -- purs, testables en JVM. */
class GazeTest {
    private val delta = 0.0001f
    private val names = listOf("Left", "Right").flatMap { side -> listOf("Out", "In", "Up", "Down").map { "eyeLook$it$side" } }

    private fun shapes(vararg scores: Pair<String, Float>): List<BlendshapeScore> {
        val given = scores.toMap()
        return (listOf("jawOpen") + names).map { BlendshapeScore(it, given[it] ?: 0f) }
    }

    private fun face(blendshapes: List<BlendshapeScore>) = FaceTrackingResult(
        faceDetected = blendshapes.isNotEmpty(),
        blendshapes = blendshapes,
        inferenceTimeMs = 0L,
        timestampMs = 0L,
        headEulerDegrees = FloatArray(3),
    )

    @Test
    fun `positif vers la gauche de la personne et vers le haut, pour les deux yeux`() {
        val left = shapes("eyeLookOutLeft" to 0.4f, "eyeLookInRight" to 0.3f, "eyeLookUpLeft" to 0.2f, "eyeLookDownRight" to 0.1f)
        assertArrayEquals(floatArrayOf(0.4f, 0.2f, 0.3f, -0.1f), gazeOf(left), delta)
    }

    @Test
    fun `le regard ecrit se relit, le reste ne bouge pas`() {
        val gaze = floatArrayOf(-0.4f, 0.2f, 0.3f, -0.1f)
        val written = withGaze(shapes("jawOpen" to 0.6f, "eyeLookOutLeft" to 0.9f), gaze)
        assertArrayEquals(gaze, gazeOf(written), delta)
        assertEquals(0.6f, written.first { it.name == "jawOpen" }.score, 0f)
        assertEquals((listOf("jawOpen") + names), written.map { it.name })
    }

    @Test
    fun `sans changement de regard, les blendshapes restent les memes`() {
        val shown = shapes("eyeLookUpLeft" to 0.3f, "eyeLookDownLeft" to 0.1f, "eyeLookInRight" to 0.5f)
        val written = withGaze(shown, gazeOf(shown))
        shown.zip(written).forEach { (a, b) -> assertEquals(a.name, a.score, b.score, delta) }
    }

    @Test
    fun `les angles des yeux suivent les blendshapes corriges`() {
        val face = withGazeAngles(face(shapes("eyeLookUpLeft" to 0.5f, "eyeLookOutRight" to 0.2f)))
        assertArrayEquals(floatArrayOf(15f, 0f, 0f), face.leftEyeEulerDegrees, delta)
        assertArrayEquals(floatArrayOf(0f, -6f, 0f), face.rightEyeEulerDegrees, delta)
        val lost = face(emptyList())
        assertSame(lost, withGazeAngles(lost))
    }
}
