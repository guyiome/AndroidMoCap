package com.guyiome.androidmocap.tracking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Couvre [LatestFrameWorker] : aucune dépendance Android, de vrais fils d'exécution. */
class LatestFrameWorkerTest {

    private val processed = CopyOnWriteArrayList<Int>()
    private val dropped = CopyOnWriteArrayList<Int>()

    /** Retient l'image [BLOCKING] jusqu'à [release], pour simuler un calcul en cours. */
    private val started = CountDownLatch(1)
    private val release = CountDownLatch(1)

    private val worker = LatestFrameWorker<Int>(
        process = {
            if (it == BLOCKING) {
                started.countDown()
                release.await(WAIT_S, TimeUnit.SECONDS)
            }
            processed += it
        },
        onDropped = { dropped += it },
    )

    @After
    fun stop() {
        release.countDown()
        worker.close()
    }

    private fun startBlockingFrame() {
        worker.submit(BLOCKING)
        assertTrue("l'image n'est jamais arrivée", started.await(WAIT_S, TimeUnit.SECONDS))
    }

    private fun finish() {
        release.countDown()
        assertTrue(worker.close())
    }

    @Test
    fun `une image est traitee, sur un autre fil`() {
        val done = CountDownLatch(1)
        var threadName = ""
        val other = LatestFrameWorker<Int>(
            process = { threadName = Thread.currentThread().name; done.countDown() },
            onDropped = {},
        )
        other.submit(1)
        assertTrue(done.await(WAIT_S, TimeUnit.SECONDS))
        assertTrue(other.close())
        assertFalse(threadName == Thread.currentThread().name)
    }

    @Test
    fun `occupe, il ne garde que l'image la plus recente et rend les autres tout de suite`() {
        startBlockingFrame()
        worker.submit(1)
        worker.submit(2)
        worker.submit(3)
        // Rendues pendant le calcul, sans attendre sa fin : leur mémoire sert déjà à l'image suivante.
        assertEquals(listOf(1, 2), dropped)
        release.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
        while (processed.size < 2 && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(listOf(BLOCKING, 3), processed)
        assertEquals(listOf(1, 2), dropped)
    }

    @Test
    fun `fermer attend la fin de l'image en cours`() {
        startBlockingFrame()
        thread { Thread.sleep(50); release.countDown() }
        assertTrue(worker.close())
        assertEquals(listOf(BLOCKING), processed)
    }

    @Test
    fun `fermer rend l'image en attente au lieu de la traiter`() {
        startBlockingFrame()
        worker.submit(1)
        thread { Thread.sleep(50); release.countDown() }
        assertTrue(worker.close())
        assertEquals(listOf(BLOCKING), processed)
        assertEquals(listOf(1), dropped)
    }

    @Test
    fun `apres la fermeture, une image est rendue et jamais traitee`() {
        assertTrue(worker.close())
        worker.submit(1)
        assertEquals(listOf(1), dropped)
        assertTrue(processed.isEmpty())
    }

    @Test
    fun `fermer dit quand le calcul est encore en cours`() {
        startBlockingFrame()
        assertFalse(worker.close(timeoutMs = 20))
        finish()
    }

    @Test
    fun `chaque image finit une seule fois, traitee ou rendue`() {
        // Plusieurs fils et une fermeture au milieu : c'est ce qui se passe quand on quitte l'app.
        val submitters = List(4) { t -> thread { repeat(FRAMES_PER_THREAD) { worker.submit(t * FRAMES_PER_THREAD + it) } } }
        Thread.sleep(5)
        assertTrue(worker.close())
        submitters.forEach { it.join() }
        assertEquals((0 until 4 * FRAMES_PER_THREAD).toList(), (processed + dropped).sorted())
    }

    private companion object {
        const val BLOCKING = -1
        const val WAIT_S = 5L
        const val FRAMES_PER_THREAD = 5_000
    }
}
