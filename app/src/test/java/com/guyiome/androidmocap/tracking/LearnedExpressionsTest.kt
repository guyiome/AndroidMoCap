package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Couvre [LearnedExpressions] -- pur, testable en JVM. Une image toutes les 33 ms. */
class LearnedExpressionsTest {

    private val delta = 0.01f
    private val expressions = LearnedExpressions()

    private fun shapes(vararg scores: Pair<String, Float>): List<BlendshapeScore> {
        val given = scores.toMap()
        return BlendshapeCatalog.all.map { it.second }.filter { it != "tongueOut" }.map { BlendshapeScore(it, given[it] ?: 0f) }
    }

    private fun gestures(vararg scores: Pair<LearnedGesture, Float>) =
        FloatArray(LearnedGesture.entries.size).also { all -> scores.forEach { (gesture, score) -> all[gesture.ordinal] = score } }

    /** Tient la même expression [frames] images, et rend les blendshapes de la dernière. */
    private fun hold(
        frames: Int,
        mouth: FloatArray? = gestures(),
        leftEye: Float = 0f,
        rightEye: Float = 0f,
        blendshapes: List<BlendshapeScore> = shapes(),
        seen: SeenAngles = SeenAngles.FACING,
        smoothing: Int = DEFAULT_EYE_SMOOTHING_LEVEL,
        // MediaPipe voit un signe dès que l'oeil est fermé, sauf mention contraire.
        blinkLeft: Float = if (leftEye > 0.5f) 0.6f else 0.05f,
        blinkRight: Float = if (rightEye > 0.5f) 0.6f else 0.05f,
        lipGap: Float = 0.2f,
        gaze: FloatArray? = null,
    ): Map<String, Float> {
        var result = emptyList<BlendshapeScore>()
        repeat(frames) {
            val scores = LearnedFaceScores(leftEye, rightEye, blinkLeft, blinkRight, mouth, gaze)
            result = expressions.apply(scores, blendshapes, seen, lipGap, 33L, smoothing)
        }
        return result.associate { it.name to it.score }
    }

    @Test
    fun `joues gonflees -- une seule suffit`() {
        assertEquals(1f, hold(30, gestures(LearnedGesture.RIGHT_CHEEK to 0.9f)).getValue("cheekPuff"), delta)
        expressions.reset()
        assertEquals(1f, hold(30, gestures(LearnedGesture.LEFT_CHEEK to 0.9f)).getValue("cheekPuff"), delta)
    }

    @Test
    fun `cheekPuff de MediaPipe est ignore -- il ne bouge pas`() {
        assertEquals(0f, hold(30, blendshapes = shapes("cheekPuff" to 0.6f)).getValue("cheekPuff"), delta)
    }

    @Test
    fun `une reponse isolee ne declenche rien, deux de suite si`() {
        hold(5)
        val out = gestures(LearnedGesture.LEFT_CHEEK to 1f)
        assertEquals(0f, hold(1, out).getValue("cheekPuff"), 0f)
        assertEquals(0f, hold(5).getValue("cheekPuff"), 0f)
        val cheek = hold(2, out).getValue("cheekPuff")
        assertTrue("joue a $cheek", cheek > 0.3f)
    }

    @Test
    fun `sans nouvelle reponse pour la bouche, le geste en cours continue`() {
        hold(10, gestures(LearnedGesture.TONGUE_OUT to 1f))
        assertEquals(1f, hold(30, mouth = null).getValue("tongueOut"), delta)
    }

    @Test
    fun `gestes que MediaPipe voit aussi -- le plus fort des deux gagne`() {
        val net = gestures(LearnedGesture.SMILE to 1f, LearnedGesture.PUCKER to 1f, LearnedGesture.MOUTH_LEFT to 1f)
        val helped = hold(30, net, blendshapes = shapes("mouthSmileLeft" to 0.95f, "mouthSmileRight" to 0.1f, "mouthPucker" to 0.2f))
        assertEquals("deja plus fort", 0.95f, helped.getValue("mouthSmileLeft"), delta)
        assertEquals("aide par le reseau, sans aller au bout", 0.8f, helped.getValue("mouthSmileRight"), delta)
        assertEquals("la moue va jusqu'au bout", 1f, helped.getValue("mouthPucker"), delta)
        assertEquals("bouche vers la gauche de la personne", 0.8f, helped.getValue("mouthLeft"), delta)
        assertEquals(0f, helped.getValue("mouthRight"), delta)
    }

    @Test
    fun `clin d'oeil -- l'oeil ouvert ne suit pas, meme si MediaPipe le croit a moitie ferme`() {
        val seen = hold(30, leftEye = 0.98f, rightEye = 0.02f, blendshapes = shapes("eyeBlinkLeft" to 0.74f, "eyeBlinkRight" to 0.1f))
        assertEquals(1f, seen.getValue("eyeBlinkLeft"), delta)
        assertEquals(0.05f, seen.getValue("eyeBlinkRight"), delta)
    }

    @Test
    fun `paupieres mi-closes et yeux plisses -- pareil des deux cotes, d'apres l'oeil le plus ouvert`() {
        val seen = hold(
            30,
            blendshapes = shapes("eyeBlinkLeft" to 0.74f, "eyeBlinkRight" to 0.5f, "eyeSquintLeft" to 0.45f, "eyeSquintRight" to 0.16f),
        )
        assertEquals(0.25f, seen.getValue("eyeBlinkLeft"), delta)
        assertEquals(0.25f, seen.getValue("eyeBlinkRight"), delta)
        assertEquals(0.16f, seen.getValue("eyeSquintLeft"), delta)
        assertEquals(0.16f, seen.getValue("eyeSquintRight"), delta)
    }

    @Test
    fun `lissage -- plus le cran est haut, plus l'oeil est lent, et il se ferme plus vite qu'il ne s'ouvre`() {
        val closing = (1..EYE_SMOOTHING_MS.size).map { level ->
            expressions.reset()
            hold(1, leftEye = 1f, rightEye = 1f, smoothing = level).getValue("eyeBlinkLeft")
        }
        assertEquals("de plus en plus lent", closing.sortedDescending(), closing)
        assertEquals("tous differents", closing.size, closing.distinct().size)

        expressions.reset()
        hold(20, leftEye = 1f, rightEye = 1f)
        // La valeur du milieu de trois images : l'oeil commence à s'ouvrir à la deuxième.
        hold(1)
        val opened = 1f - hold(1).getValue("eyeBlinkLeft")
        assertTrue("ouvert de $opened, ferme de ${closing[1]} en une image", closing[1] > opened)
    }

    @Test
    fun `lissage -- un cran inconnu prend le plus proche`() {
        val highest = hold(1, leftEye = 1f, rightEye = 1f, smoothing = EYE_SMOOTHING_MS.size)
        expressions.reset()
        assertEquals(highest, hold(1, leftEye = 1f, rightEye = 1f, smoothing = 99))
    }

    @Test
    fun `mise a zero -- un reseau qui repond trop fort les yeux ouverts est ramene a zero`() {
        val dim = 0.4f
        hold(REST_FRAMES, leftEye = dim, rightEye = dim, blinkLeft = 0.3f, blinkRight = 0.3f)
        assertEquals("ouverts", 0f, hold(20, leftEye = dim, rightEye = dim, blinkLeft = 0.3f, blinkRight = 0.3f).getValue("eyeBlinkLeft"), delta)
        assertEquals("fermes", 1f, hold(20, leftEye = 0.95f, rightEye = 0.95f, blinkLeft = 0.8f, blinkRight = 0.8f).getValue("eyeBlinkLeft"), delta)
    }

    @Test
    fun `seuls les blendshapes prevus changent, dans le meme ordre, et la langue s'ajoute a la fin`() {
        val before = shapes(*BlendshapeCatalog.all.map { it.second to 0.4f }.toTypedArray())
        val after = hold(30, FloatArray(LearnedGesture.entries.size) { 1f }, leftEye = 1f, rightEye = 1f, blendshapes = before)
        assertEquals(before.map { it.name } + "tongueOut", after.keys.toList())
        assertEquals(
            setOf(
                "eyeBlinkLeft", "eyeBlinkRight", "cheekPuff", "mouthPucker", "mouthSmileLeft", "mouthSmileRight", "mouthLeft",
                "mouthRight", "mouthRollLower",
            ),
            before.filter { after.getValue(it.name) != it.score }.map { it.name }.toSet(),
        )
    }

    @Test
    fun `l'avertissement leve ne concerne que des blendshapes peu fiables chez MediaPipe`() {
        assertTrue(BlendshapeCatalog.unreliable.containsAll(LEARNED_RELIABLE_BLENDSHAPES))
    }

    @Test
    fun `un clin d'oeil ne fait pas loucher`() {
        hold(20)
        val away = listOf("eyeLookInLeft", "eyeLookOutRight", "eyeLookDownLeft", "eyeLookDownRight")
        val shown = hold(30, leftEye = 1f, blendshapes = shapes(*away.map { it to 0.4f }.toTypedArray()))
        assertEquals(1f, shown.getValue("eyeBlinkLeft"), delta)
        away.forEach { assertEquals(it, 0f, shown.getValue(it), delta) }
    }

    @Test
    fun `le regard appris remplace celui de MediaPipe, et la mise a zero le recentre`() {
        val measured = shapes("eyeLookInLeft" to 0.5f, "eyeLookOutRight" to 0.5f)
        val seen = hold(30, blendshapes = measured, gaze = floatArrayOf(0.3f, -0.2f))
        mapOf(
            "eyeLookOutLeft" to 0.3f, "eyeLookInRight" to 0.3f, "eyeLookDownLeft" to 0.2f, "eyeLookDownRight" to 0.2f, "eyeLookUpLeft" to 0f,
        ).forEach { (name, expected) -> assertEquals(name, expected, seen.getValue(name), delta) }

        expressions.measureRest()
        hold(REST_FRAMES, blendshapes = measured, gaze = floatArrayOf(0.3f, -0.2f))
        val centered = hold(30, blendshapes = measured, gaze = floatArrayOf(0.4f, -0.2f))
        assertEquals(0.1f, centered.getValue("eyeLookOutLeft"), delta)
        assertEquals(0f, centered.getValue("eyeLookDownLeft"), delta)
    }

    @Test
    fun `levres fermees, la langue demande un reseau vraiment sur`() {
        val likely = gestures(LearnedGesture.TONGUE_OUT to 0.85f)
        assertEquals(0f, hold(30, likely, lipGap = 0.01f).getValue("tongueOut"), 0f)
        assertEquals(1f, hold(30, likely).getValue("tongueOut"), delta)
    }

    @Test
    fun `visage perdu -- rien ne ressurgit a son retour`() {
        hold(30, FloatArray(LearnedGesture.entries.size) { 1f }, leftEye = 1f, rightEye = 1f)
        expressions.reset()
        val back = hold(1, mouth = null)
        listOf("eyeBlinkLeft", "eyeBlinkRight", "cheekPuff", "mouthPucker", "tongueOut").forEach { assertEquals(it, 0f, back.getValue(it), 0f) }
    }
}
