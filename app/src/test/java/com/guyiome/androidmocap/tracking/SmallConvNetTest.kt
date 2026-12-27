package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Couvre [SmallConvNet] avec les vrais poids livrés dans l'app : le calcul en Kotlin doit rendre ce que rend PyTorch, qui les a
 * appris. Réponses attendues calculées par PyTorch du 24 au 27 décembre 2026 sur des images fabriquées par une formule ([pattern]) :
 * aucune photo de visage dans le dépôt. ⚠️ À recalculer si les poids changent.
 */
class SmallConvNetTest {

    private val delta = 0.001f

    private fun weights(name: String): FloatArray {
        val floats = ByteBuffer.wrap(File("src/main/assets/$name").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(floats.remaining()).also { floats.get(it) }
    }

    private fun pattern(size: Int, stripe: Int) = FloatArray(size) { i -> ((i * 37 + i / stripe * 11) % 256).toFloat() }

    @Test
    fun `reseau des yeux -- memes reponses que PyTorch`() {
        val net = eyeNet(weights("learned_eyes.bin"))
        mapOf(7 to 0.51461f, 50 to 0.46446f).forEach { (stripe, expected) ->
            val image = pattern(32 * 32, stripe).also { SmallConvNet.normalize(it, channels = 1) }
            assertEquals(expected, net.run(image, floatArrayOf(0.2f, 0.1f, -0.3f, 0.4f)).single(), delta)
        }
    }

    @Test
    fun `reseau de la bouche -- memes reponses que PyTorch`() {
        val net = mouthNet(weights("learned_mouth.bin"))
        mapOf(
            7 to floatArrayOf(
                0.17610f, 0.72565f, 0.69265f, 0.41119f, 0.08315f, 0.19196f, 0.09522f, 0.03856f, 0.05731f, 0.07862f, 0.02844f,
            ),
            50 to floatArrayOf(
                0.08039f, 0.89943f, 0.93428f, 0.54452f, 0.07179f, 0.11060f, 0.04266f, 0.02936f, 0.03298f, 0.06568f, 0.01626f,
            ),
        ).forEach { (stripe, expected) ->
            val image = pattern(64 * 64 * 3, stripe).also { SmallConvNet.normalize(it, channels = 3) }
            assertArrayEquals(expected, net.run(image), delta)
        }
    }

    @Test
    fun `des poids d'une autre version sont refuses`() {
        assertThrows(IllegalArgumentException::class.java) { eyeNet(weights("learned_mouth.bin")) }
    }

    @Test
    fun `normalize -- plus de lumiere ne change rien, canal par canal`() {
        val image = pattern(64 * 3, 7)
        val brighter = FloatArray(image.size) { i -> image[i] + if (i % 3 == 0) 40f else 0f }
        SmallConvNet.normalize(image, channels = 3)
        SmallConvNet.normalize(brighter, channels = 3)
        assertArrayEquals(image, brighter, delta)
        for (c in 0 until 3) assertEquals("moyenne du canal $c", 0f, (c until image.size step 3).map { image[it] }.average().toFloat(), delta)
    }

    @Test
    fun `normalize -- une image unie reste unie au lieu de devenir du bruit`() {
        val image = FloatArray(64) { 128f + it % 2 }
        SmallConvNet.normalize(image, channels = 1)
        image.forEach { assertEquals(0f, it, 0.15f) }
    }
}
