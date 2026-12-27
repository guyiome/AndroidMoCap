package com.guyiome.androidmocap.tracking

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Petit réseau de convolution, calculé en Kotlin pur : 40 000 à 63 000 poids ne justifient ni bibliothèque ni délégué GPU.
 *
 * [channels] : canaux de l'image, puis ceux que rend chaque convolution 3x3. Chacune est suivie d'une réduction par deux, sauf
 * la dernière. L'image est ensuite résumée en quatre quarts, complétée par [extraInputs] valeurs, et passe dans les couches
 * [dense]. Ordre des poids : convolutions `[dy][dx][entrée][sortie]` puis biais, couches denses `[entrée][sortie]` puis biais.
 *
 * Les boucles internes ajoutent des multiples d'un tableau à un autre, la forme qu'Android sait vectoriser. Pas utilisable
 * depuis plusieurs fils à la fois : les tampons sont partagés.
 */
internal class SmallConvNet(
    private val weights: FloatArray,
    private val side: Int,
    private val channels: IntArray,
    private val extraInputs: Int,
    private val dense: IntArray,
) {
    private val layers = channels.size - 1
    private val outputs = Array(layers) { i -> FloatArray((side shr i) * (side shr i) * channels[i + 1]) }
    private val pooled = Array(layers - 1) { i ->
        FloatArray((side shr (i + 1)) * (side shr (i + 1)) * channels[i + 1])
    }

    // Entrées non nulles autour d'un point : leur valeur, et où commencent leurs poids.
    private val inputs = FloatArray(9 * channels.max())
    private val offsets = IntArray(9 * channels.max())

    private val convolutionWeights = (0 until layers).sumOf { (9 * channels[it] + 1) * channels[it + 1] }

    init {
        var expected = convolutionWeights
        var size = channels.last() * 4 + extraInputs
        for (d in dense) {
            expected += (size + 1) * d
            size = d
        }
        require(weights.size == expected) { "${weights.size} poids au lieu de $expected" }
    }

    /**
     * [image] : ligne par ligne, canaux entrelacés, déjà normalisée ([normalize]). Rend des valeurs entre 0 et 1.
     */
    fun run(image: FloatArray, extra: FloatArray = FloatArray(0)): FloatArray {
        require(extra.size == extraInputs)
        var values = quarters(features(image), side shr (layers - 1), channels.last(), extra)
        var p = convolutionWeights
        for ((i, size) in dense.withIndex()) {
            val bias = p + values.size * size
            val y = weights.copyOfRange(bias, bias + size)
            for (v in values.indices) add(y, 0, p + v * size, values[v], size)
            p = bias + size
            for (s in y.indices) y[s] = if (i < dense.lastIndex) maxOf(0f, y[s]) else 1f / (1f + exp(-y[s]))
            values = y
        }
        return values
    }

    /**
     * Ce que voit la dernière convolution de cette [image] : ligne par ligne, canaux entrelacés. Le tableau est réutilisé à l'appel
     * suivant.
     */
    fun features(image: FloatArray): FloatArray {
        require(image.size == side * side * channels[0])
        var x = image
        var n = side
        var p = 0
        for (i in 0 until layers) {
            convolve(x, n, channels[i], channels[i + 1], p, outputs[i])
            p += (9 * channels[i] + 1) * channels[i + 1]
            x = outputs[i]
            if (i < layers - 1) {
                maxPool(x, n, channels[i + 1], pooled[i])
                x = pooled[i]
                n /= 2
            }
        }
        return x
    }

    /** 3x3, bords à zéro, puis partie positive. Les entrées nulles, la moitié environ, sont sautées ; les autres vont par quatre. */
    private fun convolve(x: FloatArray, n: Int, cIn: Int, cOut: Int, p: Int, y: FloatArray) {
        val bias = p + 9 * cIn * cOut
        for (py in 0 until n) for (px in 0 until n) {
            var count = 0
            for (dy in -1..1) {
                val sy = py + dy
                if (sy < 0 || sy >= n) continue
                for (dx in -1..1) {
                    val sx = px + dx
                    if (sx < 0 || sx >= n) continue
                    val start = (sy * n + sx) * cIn
                    var k = p + ((dy + 1) * 3 + dx + 1) * cIn * cOut
                    for (c in start until start + cIn) {
                        val a = x[c]
                        if (a != 0f) {
                            inputs[count] = a
                            offsets[count++] = k
                        }
                        k += cOut
                    }
                }
            }
            val o = (py * n + px) * cOut
            System.arraycopy(weights, bias, y, o, cOut)
            var i = 0
            while (i + 4 <= count) {
                addFour(y, o, i, cOut)
                i += 4
            }
            while (i < count) {
                add(y, o, offsets[i], inputs[i], cOut)
                i++
            }
            for (c in o until o + cOut) if (y[c] < 0f) y[c] = 0f
        }
    }

    private fun addFour(y: FloatArray, o: Int, first: Int, n: Int) {
        val w = weights
        val a0 = inputs[first]
        val a1 = inputs[first + 1]
        val a2 = inputs[first + 2]
        val a3 = inputs[first + 3]
        val k0 = offsets[first]
        val k1 = offsets[first + 1]
        val k2 = offsets[first + 2]
        val k3 = offsets[first + 3]
        for (i in 0 until n) y[o + i] = y[o + i] + a0 * w[k0 + i] + a1 * w[k1 + i] + a2 * w[k2 + i] + a3 * w[k3 + i]
    }

    private fun add(y: FloatArray, o: Int, k: Int, a: Float, n: Int) {
        val w = weights
        for (i in 0 until n) y[o + i] += a * w[k + i]
    }

    /** Le plus grand de chaque carré de 2x2. */
    private fun maxPool(x: FloatArray, n: Int, c: Int, y: FloatArray) {
        val half = n / 2
        for (py in 0 until half) for (px in 0 until half) {
            val top = (py * 2 * n + px * 2) * c
            val bottom = top + n * c
            val o = (py * half + px) * c
            for (i in 0 until c) {
                y[o + i] = maxOf(maxOf(x[top + i], x[top + c + i]), maxOf(x[bottom + i], x[bottom + c + i]))
            }
        }
    }

    /** Moyenne de chaque quart de l'image, canal par canal, puis les valeurs en plus. */
    private fun quarters(x: FloatArray, n: Int, c: Int, extra: FloatArray): FloatArray {
        val half = n / 2
        val y = FloatArray(c * 4 + extra.size)
        for (i in 0 until c) for (q in 0 until 4) {
            var sum = 0f
            for (py in 0 until half) for (px in 0 until half) {
                sum += x[(((q / 2) * half + py) * n + (q % 2) * half + px) * c + i]
            }
            y[i * 4 + q] = sum / (half * half)
        }
        extra.copyInto(y, c * 4)
        return y
    }

    companion object {
        /** Même moyenne et même contraste pour chaque canal : l'éclairage et la teinte de la caméra ne comptent plus. */
        fun normalize(image: FloatArray, channels: Int) {
            val n = image.size / channels
            for (c in 0 until channels) {
                var sum = 0.0
                for (i in 0 until n) sum += image[i * channels + c]
                val mean = sum / n
                var squares = 0.0
                for (i in 0 until n) {
                    val d = image[i * channels + c] - mean
                    squares += d * d
                }
                // + 4 : une image presque unie ne doit pas devenir du bruit amplifié.
                val scale = (1.0 / (sqrt(squares / (n - 1)) + 4.0)).toFloat()
                for (i in 0 until n) image[i * channels + c] = (image[i * channels + c] - mean.toFloat()) * scale
            }
        }
    }
}
