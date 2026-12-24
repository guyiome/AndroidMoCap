package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [mouthOpennessRatio] et [mouthCrop] -- purs, testables en JVM. Visage : [canonicalFaceCm]. */
class LipLandmarksTest {

    private val delta = 0.01f

    private fun crop(pose: Pose, face: Map<Int, Pair<Float, Float>> = canonicalFaceCm): FaceCrop? =
        mouthCrop(canonicalLandmarks(pose, face), pose.imageWidthPx, pose.imageHeightPx)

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
        assertNull(mouthCrop(canonicalLandmarks(Pose(0f)), 0, 640))
        assertNull(mouthCrop(canonicalLandmarks(Pose(0f)), 480, 0))
    }

    @Test
    fun `mouthOpennessRatio rapporte l'ecart des levres a la largeur de bouche`() {
        val pose = Pose(rollDegrees = 0f)
        val ratio = mouthOpennessRatio(canonicalLandmarks(pose), pose.imageWidthPx, pose.imageHeightPx)
        assertEquals((4.542f - 3.994f) / (2f * 2.456f), ratio, delta)
    }

    @Test
    fun `mouthOpennessRatio est le meme en portrait et en paysage malgre une image non carree`() {
        val open = canonicalFaceCm + (14 to (0f to -7f))
        fun ratio(pose: Pose) = mouthOpennessRatio(canonicalLandmarks(pose, open), pose.imageWidthPx, pose.imageHeightPx)
        assertEquals(ratio(Pose(0f)), ratio(Pose(-90f)), delta)
        assertEquals(ratio(Pose(0f)), ratio(Pose(30f)), delta)
    }

    @Test
    fun `mouthOpennessRatio renvoie zero sans mesure possible`() {
        assertEquals(0f, mouthOpennessRatio(emptyList(), 480, 640), delta)
        assertEquals(0f, mouthOpennessRatio(List(10) { 0f to 0f }, 480, 640), delta)
        assertEquals(0f, mouthOpennessRatio(List(478) { 0.5f to 0.5f }, 480, 640), delta)
        assertEquals(0f, mouthOpennessRatio(canonicalLandmarks(Pose(0f)), 0, 640), delta)
    }
}
