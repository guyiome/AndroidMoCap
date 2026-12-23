package com.guyiome.androidmocap.tracking

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/** Couvre [trainTongueClassifier], [TongueClassifier.score] et [classifyTongueScore] -- purs, JVM. */
class TongueEmbeddingClassifierTest {

    private val delta = 0.001f
    private val dimension = 256

    /**
     * Embeddings artificiels qui reproduisent ce qui a été mesuré sur device : l'ouverture de la bouche
     * domine largement, la langue laisse une trace bien plus faible, le tout noyé dans du bruit.
     */
    private inner class FakeMouth(seed: Int) {
        private val random = Random(seed)
        private val common = direction()
        private val openness = direction()
        private val tongue = direction()

        private fun direction() = FloatArray(dimension) { random.nextFloat() - 0.5f }

        fun embedding(open: Float, tongueOut: Boolean): FloatArray = FloatArray(dimension) { i ->
            3f * common[i] + 2f * open * openness[i] + (if (tongueOut) 0.6f * tongue[i] else 0f) + 0.3f * (random.nextFloat() - 0.5f)
        }

        fun samples(count: Int, open: ClosedFloatingPointRange<Float>, tongueOut: Boolean): List<FloatArray> = List(count) {
            embedding(open.start + (open.endInclusive - open.start) * random.nextFloat(), tongueOut)
        }
    }

    private fun train(mouth: FakeMouth) = trainTongueClassifier(
        tongueOut = mouth.samples(150, 0.3f..0.8f, tongueOut = true),
        tongueIn = mouth.samples(150, 0f..0.3f, tongueOut = false),
        mouthOpen = mouth.samples(150, 0.5f..1f, tongueOut = false),
    )

    private fun TongueClassifier.classify(embedding: FloatArray) = classifyTongueScore(score(embedding))

    @Test
    fun `bouche tres ouverte sans langue n'est pas prise pour une langue -- non-regression`() {
        repeat(5) { seed ->
            val mouth = FakeMouth(seed)
            val classifier = train(mouth)
            assertNotNull(classifier)
            mouth.samples(40, 0.8f..1.1f, tongueOut = false).forEach {
                assertEquals(TongueEmbeddingClassification.TONGUE_IN, classifier!!.classify(it))
            }
        }
    }

    @Test
    fun `langue dehors est reconnue bouche peu ou tres ouverte`() {
        repeat(5) { seed ->
            val mouth = FakeMouth(seed)
            val classifier = train(mouth)!!
            mouth.samples(40, 0.2f..0.9f, tongueOut = true).forEach {
                assertEquals(TongueEmbeddingClassification.TONGUE_OUT, classifier.classify(it))
            }
        }
    }

    @Test
    fun `une phase plus fournie ne pese pas plus -- la repeter donne exactement le meme modele`() {
        val mouth = FakeMouth(1)
        val out = mouth.samples(20, 0.3f..0.8f, tongueOut = true)
        val inside = mouth.samples(20, 0f..0.3f, tongueOut = false)
        val open = mouth.samples(20, 0.5f..1f, tongueOut = false)
        val once = trainTongueClassifier(out, inside, open)!!
        val repeated = trainTongueClassifier(out, inside + inside + inside, open)!!
        assertArrayEquals(once.weights, repeated.weights, 1e-6f)
        assertEquals(once.bias, repeated.bias, 1e-5f)
    }

    /** Juste assez d'exemples par phase, assez différents pour apprendre quelque chose. */
    private fun enough(value: Float) = List(MIN_TRAINING_SAMPLES_PER_PHASE) { floatArrayOf(value, it.toFloat()) }

    @Test
    fun `trainTongueClassifier refuse une phase trop peu fournie, quelle qu'elle soit`() {
        val full = enough(1f)
        val short = full.drop(1)
        assertNotNull(trainTongueClassifier(full, enough(0f), enough(0f)))
        assertNull(trainTongueClassifier(short, full, full))
        assertNull(trainTongueClassifier(full, short, full))
        assertNull(trainTongueClassifier(full, full, short))
        assertNull(trainTongueClassifier(full, full, emptyList()))
    }

    @Test
    fun `trainTongueClassifier refuse des tailles differentes`() {
        assertNull(trainTongueClassifier(enough(1f), enough(0f), enough(0f).drop(1) + floatArrayOf(1f, 2f, 3f)))
    }

    @Test
    fun `trainTongueClassifier refuse une valeur non finie plutot que de la repandre dans le modele`() {
        for (broken in listOf(Float.NaN, Float.POSITIVE_INFINITY)) {
            assertNull(trainTongueClassifier(enough(1f), enough(0f), enough(0f).drop(1) + floatArrayOf(broken, 0f)))
        }
    }

    @Test
    fun `trainTongueClassifier renvoie null si tous les exemples sont identiques`() {
        val same = List(MIN_TRAINING_SAMPLES_PER_PHASE) { floatArrayOf(0.5f, 0.25f) }
        assertNull(trainTongueClassifier(same, same, same))
    }

    @Test
    fun `score applique poids et biais, null si la taille ne correspond pas`() {
        val classifier = TongueClassifier(floatArrayOf(2f, -1f), bias = 0.5f)
        assertEquals(2f * 3f - 4f + 0.5f, classifier.score(floatArrayOf(3f, 4f))!!, delta)
        assertNull(classifier.score(floatArrayOf(1f)))
    }

    @Test
    fun `classifyTongueScore ne tranche qu'au-dela de la marge, et jamais sans score`() {
        assertEquals(TongueEmbeddingClassification.TONGUE_OUT, classifyTongueScore(0.31f, margin = 0.3f))
        assertEquals(TongueEmbeddingClassification.TONGUE_IN, classifyTongueScore(-0.31f, margin = 0.3f))
        assertEquals(TongueEmbeddingClassification.UNDECIDED, classifyTongueScore(0.3f, margin = 0.3f))
        assertEquals(TongueEmbeddingClassification.UNDECIDED, classifyTongueScore(-0.3f, margin = 0.3f))
        assertEquals(TongueEmbeddingClassification.UNDECIDED, classifyTongueScore(null))
    }
}
