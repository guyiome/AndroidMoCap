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
 * appris. Réponses attendues calculées par PyTorch les 24 et 25 décembre 2026 sur des images fabriquées par une formule ([pattern]) :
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
                0.05928f, 0.58715f, 0.59151f, 0.69629f, 0.06090f, 0.41797f, 0.12032f, 0.05890f, 0.05175f, 0.09060f, 0.06678f,
            ),
            50 to floatArrayOf(
                0.08750f, 0.77544f, 0.73894f, 0.38589f, 0.04083f, 0.18640f, 0.20203f, 0.06527f, 0.03982f, 0.05087f, 0.08914f,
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
