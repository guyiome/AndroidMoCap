package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Le téléphone bouge, la tête non. Tout part d'orientations physiques posées à la main (téléphone et
 * tête dans le repère du monde, z vers le haut), jamais de l'implémentation.
 */
class DeviceMotionCompensationTest {

    private val delta = 0.05f

    private fun rotation(axis: Char, degrees: Double): FloatArray {
        val c = cos(Math.toRadians(degrees)).toFloat()
        val s = sin(Math.toRadians(degrees)).toFloat()
        return when (axis) {
            'x' -> floatArrayOf(1f, 0f, 0f, 0f, c, -s, 0f, s, c)
            'y' -> floatArrayOf(c, 0f, s, 0f, 1f, 0f, -s, 0f, c)
            else -> floatArrayOf(c, -s, 0f, s, c, 0f, 0f, 0f, 1f)
        }
    }

    private fun product(vararg matrices: FloatArray): FloatArray = matrices.reduce(RotationMath::multiply)

    /** Téléphone debout face à la personne, tourné de [roll] comme un volant, incliné en arrière de [recline]. */
    private fun phone(roll: Double, recline: Double = 0.0): FloatArray =
        product(rotation('x', 90.0 - recline), rotation('z', roll))

    // Repère Android du téléphone : x à droite et y en haut de l'écran, z sort de l'écran, vers la
    // personne. Caméra avant, image non mirrorée : ce qui est à droite de l'écran est à gauche dans
    // l'image, et elle regarde vers la personne. Ses axes sont donc -x, y et -z de ceux du téléphone.
    private val cameraAxesInDevice = floatArrayOf(-1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, -1f)

    /** Ce que MediaPipe voit (tête -> caméra), exact tant que le téléphone ne tourne que dans son plan. */
    private fun headSeenByCamera(deviceToWorld: FloatArray, headToWorld: FloatArray): FloatArray =
        product(RotationMath.transpose(product(deviceToWorld, cameraAxesInDevice)), headToWorld)

    @Test
    fun `telephone tourne comme un volant, la tete ne bouge pas -- non-regression`() {
        // Tête de face, légèrement tournée et penchée : aucune symétrie ne doit aider le calcul.
        val head = product(phone(0.0), cameraAxesInDevice, rotation('y', 12.0), rotation('x', -7.0))
        for (start in listOf(0.0, 90.0, -90.0)) for (turn in listOf(5.0, 20.0, -35.0, 90.0, 180.0)) {
            val before = phone(start)
            val after = phone(start + turn)
            val result = RotationMath.composeCalibratedEuler(
                headRotationMatrix = headSeenByCamera(after, head),
                phoneRollDegrees = RotationMath.screenRollDegrees(before, after),
                headRotationReference = headSeenByCamera(before, head),
            )
            for (angle in result) assertEquals("depart $start, tourne de $turn : ${result.toList()}", 0f, angle, delta)
        }
    }

    private fun assertNothingToCancel(before: FloatArray, after: FloatArray) =
        assertEquals(0f, RotationMath.screenRollDegrees(before, after), delta)

    @Test
    fun `telephone bascule ou pivote, rien n'est annule -- MediaPipe ne le voit presque pas`() {
        for (roll in listOf(0.0, 90.0, -90.0)) {
            assertNothingToCancel(phone(roll), phone(roll, recline = 25.0))
            assertNothingToCancel(phone(roll, recline = 30.0), phone(roll, recline = -10.0))
            assertNothingToCancel(phone(roll, recline = 20.0), product(rotation('z', 25.0), phone(roll, recline = 20.0)))
        }
    }

    @Test
    fun `le capteur qui oublie son cap en revenant dans l'appli ne fait pas tourner la tete -- non-regression`() {
        val still = phone(90.0, recline = 35.0)
        for (heading in listOf(28.0, -120.0, 180.0)) assertNothingToCancel(still, product(rotation('z', heading), still))
    }

    @Test
    fun `support qui glisse dans tous les sens a la fois, seul le volant compte`() {
        val slipped = product(rotation('z', 9.0), phone(94.0, recline = 26.0))
        assertEquals(4f, RotationMath.screenRollDegrees(phone(90.0, recline = 20.0), slipped), delta)
    }

    @Test
    fun `telephone a plat, sans verticale dans l'ecran, on suit sa rotation sur la table`() {
        assertEquals(30f, RotationMath.screenRollDegrees(rotation('z', 10.0), rotation('z', 40.0)), delta)
    }

    @Test
    fun `l'angle prend toujours le chemin le plus court`() {
        assertEquals(20f, RotationMath.screenRollDegrees(phone(170.0), phone(-170.0)), delta)
        assertEquals(-20f, RotationMath.screenRollDegrees(phone(-170.0), phone(170.0)), delta)
    }

    /** Où pointe le haut d'une tête droite et de face dans l'image tournée de [quarterTurns] : à droite, puis en haut. */
    private fun faceTopInTurnedImage(deviceToWorld: FloatArray, quarterTurns: Int): Pair<Float, Float> {
        val head = headSeenByCamera(deviceToWorld, product(phone(0.0), cameraAxesInDevice))
        val turned = product(rotation('z', -90.0 * quarterTurns), head)
        return turned[1] to turned[4]
    }

    @Test
    fun `l'image est tournee pour que le visage y soit droit, quelle que soit la tenue -- non-regression`() {
        // Affichage tourné, comme sur une tablette : CameraX a déjà tourné l'image d'autant dans le sens horaire.
        for (roll in listOf(0.0, 90.0, 180.0, -90.0)) for (recline in listOf(0.0, 40.0, -20.0)) for (image in 0..3) for (current in 0..3) {
            val held = phone(roll, recline)
            val turns = RotationMath.uprightQuarterTurns(held, image, current)
            val context = "tenue $roll/$recline, image deja tournee de $image, depuis $current : $turns quarts de tour"
            val (right, up) = faceTopInTurnedImage(held, image + turns)
            assertTrue(context, turns in 0..3)
            assertEquals(context, 0f, right, delta)
            assertTrue("visage a l'envers : $context", up > 0.7f)
        }
    }

    @Test
    fun `une tenue entre deux ne fait pas hesiter le sens de l'image`() {
        for (side in listOf(1, -1)) {
            fun turns(roll: Double, current: Int) = RotationMath.uprightQuarterTurns(phone(side * roll), imageRotation = 0, current)
            val landscape = turns(90.0, current = 0)
            assertEquals(0, turns(50.0, current = 0))
            assertEquals(landscape, turns(60.0, current = 0))
            assertEquals(landscape, turns(40.0, current = landscape))
            assertEquals(0, turns(30.0, current = landscape))
        }
    }

    @Test
    fun `telephone presque a plat, le sens de l'image ne change plus`() {
        for (current in 0..3) for (roll in listOf(0.0, 90.0)) {
            assertEquals(current, RotationMath.uprightQuarterTurns(phone(roll, recline = 85.0), imageRotation = 0, current))
        }
    }
}
