package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Couvre [LearnedGazeNet] avec les vrais poids livrés dans l'app. Réponses attendues calculées par PyTorch le 27 décembre 2026 sur des
 * images fabriquées par une formule : aucune photo de visage dans le dépôt. ⚠️ À recalculer si les poids changent.
 */
class LearnedGazeNetTest {
    private val delta = 0.0002f
    private val weights = ByteBuffer.wrap(File("src/main/assets/learned_gaze.bin").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        .asFloatBuffer().let { floats -> FloatArray(floats.remaining()).also { floats.get(it) } }
    private val net = LearnedGazeNet(weights)
    private val leftExtra = floatArrayOf(0.2f, 0.1f, -0.3f, 0.4f)
    private val rightExtra = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f)

    private fun eye(stripe: Int) = FloatArray(32 * 32) { i -> ((i * 37 + i / stripe * 11) % 256).toFloat() }
        .also { SmallConvNet.normalize(it, channels = 1) }

    private fun measured(toLeft: Float, up: Float) = floatArrayOf(toLeft / 3, up / 3, toLeft / 3, up / 3)

    @Test
    fun `memes reponses que PyTorch`() {
        assertArrayEquals(floatArrayOf(0.049206f, -0.163377f), net.run(eye(7), eye(50), leftExtra, rightExtra, measured(0.5f, -0.4f)), delta)
        assertArrayEquals(floatArrayOf(0.253415f, -0.169535f), net.run(eye(50), eye(7), leftExtra, rightExtra, measured(0.5f, -0.4f)), delta)
    }

    @Test
    fun `un visage en miroir donne un regard en miroir`() {
        val (toLeft, up) = net.run(eye(7), eye(50), leftExtra, rightExtra, measured(0.5f, -0.4f))
        assertArrayEquals(floatArrayOf(-toLeft, up), net.run(eye(50), eye(7), rightExtra, leftExtra, measured(-0.5f, -0.4f)), delta)
    }

    @Test
    fun `des poids d'une autre version sont refuses`() {
        assertThrows(IllegalArgumentException::class.java) { LearnedGazeNet(weights.copyOf(weights.size - 1)) }
    }
}
