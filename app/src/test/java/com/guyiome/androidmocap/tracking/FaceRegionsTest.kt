package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** Couvre [faceRegions] et [seenAngles] -- purs, testables en JVM. Visage : [canonicalFaceCm]. */
class FaceRegionsTest {

    private val delta = 0.01f

    /** Bords d'un découpage, en cm sur le visage : x positif = gauche de la personne, y positif = front. */
    private class Bounds(pose: Pose, crop: FaceCrop) {
        val left = pose.toFaceCm(crop.topLeft).first
        val right = pose.toFaceCm(crop.topRight).first
        val top = pose.toFaceCm(crop.topLeft).second
        val bottom = pose.toFaceCm(crop.bottomLeft).second
        val tilt = pose.toFaceCm(crop.topRight).second - top
    }

    private fun regions(pose: Pose) =
        checkNotNull(faceRegions(canonicalLandmarks(pose), pose.imageWidthPx, pose.imageHeightPx))

    /** Portrait, les deux paysages, téléphone à l'envers, tête penchée. */
    private val poses = listOf(0f, -90f, 90f, 180f, 25f).map { Pose(rollDegrees = it) }

    @Test
    fun `chaque oeil de la personne est entier dans son carre, quelle que soit la tenue du telephone`() {
        poses.forEach { pose ->
            val left = Bounds(pose, regions(pose).leftEye)
            val right = Bounds(pose, regions(pose).rightEye)
            assertTrue("oeil gauche de ${left.left} a ${left.right} cm", left.left in 0f..1.6f && left.right in 4.7f..6f)
            assertTrue("oeil droit de ${right.left} a ${right.right} cm", right.left in -6f..-4.7f && right.right in -1.6f..0f)
            listOf(left, right).forEach {
                assertEquals("centre sur l'oeil en hauteur", 2.625f, (it.top + it.bottom) / 2f, delta)
                assertEquals("aligne sur les yeux", 0f, it.tilt, delta)
                assertEquals("carre", it.right - it.left, it.top - it.bottom, delta)
            }
        }
    }

    @Test
    fun `le bas du visage va de sous les yeux a sous le menton, joues comprises`() {
        poses.forEach { pose ->
            val face = Bounds(pose, regions(pose).lowerFace)
            assertTrue("haut a ${face.top} cm", face.top in 1f..2.3f)
            assertTrue("bas a ${face.bottom} cm, menton a -9,4", face.bottom < -9.403f - 2.5f)
            assertEquals("centre sur le visage", 0f, (face.left + face.right) / 2f, delta)
            assertTrue("largeur ${face.right - face.left} cm", face.right - face.left > 14f)
        }
    }

    @Test
    fun `pas de decoupage sans visage exploitable`() {
        val landmarks = canonicalLandmarks(Pose(0f))
        assertNull(faceRegions(emptyList(), 480, 640))
        assertNull("liste trop courte pour les yeux", faceRegions(landmarks.take(362), 480, 640))
        assertNull(faceRegions(List(478) { 0.5f to 0.5f }, 480, 640))
        assertNull(faceRegions(landmarks, 0, 640))
    }

    /** Profondeur (cm, vers la caméra) des quatre points lus par [seenAngles], même source que [canonicalFaceCm]. */
    private val towardsCameraCm = mapOf(10 to 4.482f, 33 to 3.173f, 152 to 4.264f, 263 to 3.173f)

    /** Tourne la tête, puis la projette. [yaw] : vers la droite de la personne. [pitch] : vers le bas. */
    private fun angles(yaw: Double, pitch: Double, pose: Pose): SeenAngles {
        val (sinYaw, cosYaw) = Math.toRadians(yaw).let { sin(it).toFloat() to cos(it).toFloat() }
        val (sinPitch, cosPitch) = Math.toRadians(pitch).let { sin(it).toFloat() to cos(it).toFloat() }
        val depthCm = mutableMapOf<Int, Float>()
        val turned = towardsCameraCm.mapValues { (index, z) ->
            val (x, y) = canonicalFaceCm.getValue(index)
            val zNodded = y * sinPitch + z * cosPitch
            depthCm[index] = -(zNodded * cosYaw - x * sinYaw)
            (x * cosYaw + zNodded * sinYaw) to (y * cosPitch - z * sinPitch)
        }
        // MediaPipe rend la profondeur à l'échelle de x : divisée par la largeur de l'image.
        return seenAngles(
            canonicalLandmarks(pose, turned),
            depth = { depthCm.getValue(it) * pose.pxPerCm / pose.imageWidthPx },
            pose.imageWidthPx,
            pose.imageHeightPx,
        )
    }

    @Test
    fun `seenAngles -- positif quand l'oeil gauche est le plus loin, quelle que soit la tenue du telephone`() {
        poses.forEach { pose ->
            assertEquals(0f, angles(yaw = 0.0, pitch = 0.0, pose).yaw, 0.1f)
            assertEquals(35f, angles(yaw = 35.0, pitch = 0.0, pose).yaw, 0.1f)
            assertEquals(-20f, angles(yaw = -20.0, pitch = 0.0, pose).yaw, 0.1f)
        }
    }

    @Test
    fun `seenAngles -- negatif quand la camera voit d'en dessous`() {
        poses.forEach { pose ->
            // Au repos, le menton est 2 mm derrière le front : 0,7°.
            assertEquals(0.7f, angles(yaw = 0.0, pitch = 0.0, pose).pitch, 0.1f)
            assertEquals(20.7f, angles(yaw = 0.0, pitch = 20.0, pose).pitch, 0.1f)
            assertEquals(-14.3f, angles(yaw = 0.0, pitch = -15.0, pose).pitch, 0.1f)
        }
    }

    @Test
    fun `seenAngles -- de face sans visage`() {
        assertEquals(SeenAngles.FACING, seenAngles(emptyList(), { 0f }, 480, 640))
    }
}
