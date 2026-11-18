package com.guyiome.androidmocap.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Couvre [CameraController.rotatedDimensions] et [CameraController.expiredFrameTimestamps]
 * (extraits en fonctions pures, sans dépendance android.graphics) -- le reste de la logique de
 * rotation (Matrix/Canvas/Bitmap) et le pool lui-même ont besoin d'Android et ne sont pas couverts
 * par des tests JVM purs, voir docs/AndroidMoCap_unit_tests_FR.md.
 */
class CameraControllerTest {

    @Test
    fun `rotation 0 degre -- dimensions inchangees`() {
        val (width, height) = CameraController.rotatedDimensions(1280, 720, 0)
        assertEquals(1280, width)
        assertEquals(720, height)
    }

    @Test
    fun `rotation 180 degres -- dimensions inchangees`() {
        val (width, height) = CameraController.rotatedDimensions(1280, 720, 180)
        assertEquals(1280, width)
        assertEquals(720, height)
    }

    @Test
    fun `rotation 90 degres -- dimensions inversees`() {
        val (width, height) = CameraController.rotatedDimensions(1280, 720, 90)
        assertEquals(720, width)
        assertEquals(1280, height)
    }

    @Test
    fun `rotation 270 degres -- dimensions inversees`() {
        val (width, height) = CameraController.rotatedDimensions(1280, 720, 270)
        assertEquals(720, width)
        assertEquals(1280, height)
    }

    // --- Récupération des frames abandonnées par MediaPipe (revue de code du 16 novembre 2026,
    // point 4.1) : avant ce correctif, trois frames jetées sans résultat gelaient le tracking
    // jusqu'au redémarrage. Les clés du pool sont des instants uptimeMillis, l'âge se lit
    // directement dessus. ---

    @Test
    fun `aucune frame en vol -- rien a recuperer`() {
        assertTrue(CameraController.expiredFrameTimestamps(emptyList(), nowMs = 10_000L).isEmpty())
    }

    @Test
    fun `frames recentes -- rien a recuperer`() {
        val now = 10_000L
        val inFlight = listOf(now - 10L, now - 500L, now - 1_999L)
        assertTrue(CameraController.expiredFrameTimestamps(inFlight, now).isEmpty())
    }

    @Test
    fun `seule la frame plus vieille que le seuil est recuperee`() {
        val now = 10_000L
        val fresh = now - 100L
        val stale = now - 5_000L
        assertEquals(listOf(stale), CameraController.expiredFrameTimestamps(listOf(fresh, stale), now))
    }

    @Test
    fun `frame pile a la limite -- pas encore perimee`() {
        // Strictement plus vieille que le seuil : à exactement maxAgeMs, elle reste en vol.
        val now = 10_000L
        val atLimit = now - CameraController.IN_FLIGHT_MAX_AGE_MS
        assertTrue(CameraController.expiredFrameTimestamps(listOf(atLimit), now).isEmpty())
        assertEquals(listOf(atLimit - 1L), CameraController.expiredFrameTimestamps(listOf(atLimit - 1L), now))
    }

    @Test
    fun `toutes les frames en vol peuvent perimer en meme temps`() {
        // Le cas qui gelait le tracking : MAX_TRACKED_BITMAPS frames sans réponse.
        val now = 60_000L
        val inFlight = listOf(now - 3_000L, now - 4_000L, now - 5_000L)
        assertEquals(inFlight, CameraController.expiredFrameTimestamps(inFlight, now))
    }

    @Test
    fun `le seuil est parametrable`() {
        val now = 10_000L
        val frame = now - 300L
        assertTrue(CameraController.expiredFrameTimestamps(listOf(frame), now, maxAgeMs = 500L).isEmpty())
        assertEquals(listOf(frame), CameraController.expiredFrameTimestamps(listOf(frame), now, maxAgeMs = 200L))
    }
}
