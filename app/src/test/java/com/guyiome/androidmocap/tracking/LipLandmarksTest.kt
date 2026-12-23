package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Couvre [mouthOpennessRatio] et [mouthCrop] -- purs, testables en JVM.
 *
 * Les landmarks viennent du visage de référence officiel de MediaPipe (`canonical_face_model.obj`, en
 * cm, y vers le haut), projeté dans l'image avec l'inclinaison voulue -- pas de coordonnées inventées
 * à partir des constantes de [LipLandmarkIndices]. C'est ce qui manquait à la version précédente de ces
 * tests : ils plaçaient les "coins de bouche" d'après les constantes elles-mêmes, et passaient donc
 * aussi bien avec des indices inversés.
 */
class LipLandmarksTest {

    private val delta = 0.01f

    private val canonicalFaceCm = mapOf(
        0 to (0.000f to -3.406f), // lèvre supérieure, bord externe
        2 to (0.000f to -2.089f), // base du nez
        10 to (0.000f to 8.262f), // haut du front
        13 to (0.000f to -3.994f), // lèvre supérieure, bord interne
        14 to (0.000f to -4.542f), // lèvre inférieure, bord interne
        17 to (0.000f to -5.365f), // lèvre inférieure, bord externe
        33 to (-4.446f to 2.664f), // coin externe de l'œil
        61 to (-2.456f to -4.343f), // coin de bouche
        152 to (0.000f to -9.403f), // menton
        263 to (4.446f to 2.664f), // coin externe de l'œil
        291 to (2.456f to -4.343f), // coin de bouche
    )

    /** Projection visage (cm) -> image (px), et son inverse pour lire un recadrage en cm. */
    private class Pose(
        val rollDegrees: Float,
        val imageWidthPx: Int = 480,
        val imageHeightPx: Int = 640,
        val pxPerCm: Float = 12f,
        val centerX: Float = imageWidthPx / 2f,
        val centerY: Float = imageHeightPx / 2f,
    ) {
        private val c = cos(Math.toRadians(rollDegrees.toDouble())).toFloat()
        private val s = sin(Math.toRadians(rollDegrees.toDouble())).toFloat()

        fun toImagePx(cm: Pair<Float, Float>): Pair<Float, Float> {
            val x = cm.first * pxPerCm
            val y = -cm.second * pxPerCm
            return (centerX + x * c - y * s) to (centerY + x * s + y * c)
        }

        fun toFaceCm(px: Pair<Float, Float>): Pair<Float, Float> {
            val dx = px.first - centerX
            val dy = px.second - centerY
            return ((dx * c + dy * s) / pxPerCm) to (-(-dx * s + dy * c) / pxPerCm)
        }
    }

    private fun landmarks(pose: Pose, face: Map<Int, Pair<Float, Float>> = canonicalFaceCm): List<Pair<Float, Float>> {
        val list = MutableList(478) { 0f to 0f }
        face.forEach { (index, cm) ->
            val (x, y) = pose.toImagePx(cm)
            list[index] = (x / pose.imageWidthPx) to (y / pose.imageHeightPx)
        }
        return list
    }

    private fun crop(pose: Pose, face: Map<Int, Pair<Float, Float>> = canonicalFaceCm): MouthCrop? =
        mouthCrop(landmarks(pose, face), pose.imageWidthPx, pose.imageHeightPx)

    private fun assertFramesMouthAndTongue(pose: Pose) {
        val crop = crop(pose)
        assertNotNull("recadrage attendu pour une inclinaison de ${pose.rollDegrees} degres", crop)
        val (left, top) = pose.toFaceCm(crop!!.topLeft)
        val (right, topRightY) = pose.toFaceCm(crop.topRight)
        val (bottomLeftX, bottom) = pose.toFaceCm(crop.bottomLeft)

        assertEquals("bord superieur parallele a la ligne des yeux", top, topRightY, delta)
        assertEquals("bord gauche parallele a l'axe du visage", left, bottomLeftX, delta)
        assertTrue("sous le nez mais au-dessus de la levre superieure, obtenu $top cm", top < -2.089f && top > -3.406f + 0.5f)
        assertTrue("jusqu'au menton : une langue tiree tient dans le cadre, obtenu $bottom cm", bottom < -9.403f)
        assertTrue("coin gauche avec de la marge, obtenu $left cm", left < -2.456f - 0.5f)
        assertTrue("coin droit avec de la marge, obtenu $right cm", right > 2.456f + 0.5f)
        assertEquals("centre sur la bouche", 0f, (left + right) / 2f, delta)
    }

    @Test
    fun `mouthCrop cadre du nez au menton, telephone en portrait`() {
        assertFramesMouthAndTongue(Pose(rollDegrees = 0f))
    }

    @Test
    fun `mouthCrop cadre du nez au menton, telephone en paysage -- visage couche dans l'image`() {
        // Non-régression du 23 décembre 2026 : l'ancien recadrage, aligné sur l'image, s'arrêtait à
        // 0,25 cm sous la lèvre dans cette tenue et ne renvoyait rien en portrait.
        assertFramesMouthAndTongue(Pose(rollDegrees = -90f))
        assertFramesMouthAndTongue(Pose(rollDegrees = 90f))
    }

    @Test
    fun `mouthCrop suit une tete penchee ou un telephone a l'envers`() {
        listOf(-30f, 15f, 45f, 180f).forEach { assertFramesMouthAndTongue(Pose(rollDegrees = it)) }
    }

    @Test
    fun `mouthCrop garde la meme taille quand la bouche s'ouvre`() {
        val pose = Pose(rollDegrees = 0f)
        val jawDropCm = 3f
        val openMouth = canonicalFaceCm.mapValues { (index, cm) ->
            when (index) {
                14, 17, 152 -> cm.first to cm.second - jawDropCm
                61, 291 -> cm.first * 0.85f to cm.second - jawDropCm / 2f
                else -> cm
            }
        }
        val closed = crop(pose)
        val open = crop(pose, openMouth)
        assertEquals(closed!!.sizePx, open!!.sizePx, delta)
        // La lèvre inférieure, descendue avec la mâchoire, garde de la place pour la langue dessous.
        val bottom = pose.toFaceCm(open.bottomLeft).second
        assertTrue("obtenu $bottom cm pour une levre a ${-5.365f - jawDropCm} cm", bottom < -5.365f - jawDropCm - 2.5f)
    }

    @Test
    fun `mouthCrop garde sa taille quand la tete tourne -- ecart des yeux raccourci`() {
        val pose = Pose(rollDegrees = 0f)
        val turned = canonicalFaceCm.mapValues { (_, cm) -> cm.first * 0.7f to cm.second }
        assertEquals(crop(pose)!!.sizePx, crop(pose, turned)!!.sizePx, 0.5f)
    }

    @Test
    fun `mouthCrop renvoie null si la bouche ou la zone de la langue sort de l'image`() {
        // Bouche au ras du bas de l'image : lèvres visibles, mais plus de place pour une langue.
        assertNull(crop(Pose(rollDegrees = 0f, centerY = 640f - 6f * 12f)))
        assertNull(crop(Pose(rollDegrees = 0f, centerX = 5f)))
    }

    @Test
    fun `mouthCrop renvoie null si le visage est trop loin`() {
        assertNull(crop(Pose(rollDegrees = 0f, pxPerCm = 3f)))
        assertNotNull(crop(Pose(rollDegrees = 0f, pxPerCm = 6f)))
    }

    @Test
    fun `mouthCrop renvoie null si la liste est trop courte, vide de sens ou si l'image est inconnue`() {
        assertNull(mouthCrop(emptyList(), 480, 640))
        assertNull(mouthCrop(List(10) { 0f to 0f }, 480, 640))
        assertNull(mouthCrop(List(478) { 0.5f to 0.5f }, 480, 640))
        assertNull(mouthCrop(landmarks(Pose(0f)), 0, 640))
        assertNull(mouthCrop(landmarks(Pose(0f)), 480, 0))
    }

    @Test
    fun `mouthOpennessRatio rapporte l'ecart des levres a la largeur de bouche`() {
        val pose = Pose(rollDegrees = 0f)
        val ratio = mouthOpennessRatio(landmarks(pose), pose.imageWidthPx, pose.imageHeightPx)
        assertEquals((4.542f - 3.994f) / (2f * 2.456f), ratio, delta)
    }

    @Test
    fun `mouthOpennessRatio est le meme en portrait et en paysage malgre une image non carree`() {
        val open = canonicalFaceCm + (14 to (0f to -7f))
        fun ratio(pose: Pose) = mouthOpennessRatio(landmarks(pose, open), pose.imageWidthPx, pose.imageHeightPx)
        assertEquals(ratio(Pose(0f)), ratio(Pose(-90f)), delta)
        assertEquals(ratio(Pose(0f)), ratio(Pose(30f)), delta)
    }

    @Test
    fun `mouthOpennessRatio renvoie zero sans mesure possible`() {
        assertEquals(0f, mouthOpennessRatio(emptyList(), 480, 640), delta)
        assertEquals(0f, mouthOpennessRatio(List(10) { 0f to 0f }, 480, 640), delta)
        assertEquals(0f, mouthOpennessRatio(List(478) { 0.5f to 0.5f }, 480, 640), delta)
        assertEquals(0f, mouthOpennessRatio(landmarks(Pose(0f)), 0, 640), delta)
    }
}
