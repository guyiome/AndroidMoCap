package com.guyiome.androidmocap.tracking

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Traite les images une par une sur un seul fil, en ne gardant que la plus récente de celles arrivées
 * pendant qu'il était occupé : en temps réel, une image en retard ne vaut plus rien.
 *
 * Chaque image soumise finit dans [process] ou dans [onDropped], une seule fois : qui l'a fournie sait
 * toujours quand reprendre sa mémoire. Aucune dépendance Android.
 */
internal class LatestFrameWorker<T : Any>(
    private val process: (T) -> Unit,
    private val onDropped: (T) -> Unit,
) {
    companion object {
        /** Bien plus qu'une image : sert seulement à ne jamais bloquer l'appelant pour de bon. */
        private const val CLOSE_TIMEOUT_MS = 2_000L
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val pending = AtomicReference<T?>(null)

    /** Rend la main tout de suite. */
    fun submit(frame: T) {
        pending.getAndSet(frame)?.let(onDropped)
        try {
            // Une tâche par image, mais chacune prend la plus récente : les suivantes ne trouvent rien.
            executor.execute { pending.getAndSet(null)?.let(process) }
        } catch (e: RejectedExecutionException) {
            dropPending() // fermé entre-temps
        }
    }

    /**
     * Refuse les images suivantes et attend la fin de celle en cours. `true` : c'est fait, [process] ne sera
     * plus jamais appelé. `false` : il travaille encore après [timeoutMs].
     */
    fun close(timeoutMs: Long = CLOSE_TIMEOUT_MS): Boolean {
        executor.shutdown()
        dropPending()
        return executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun dropPending() {
        pending.getAndSet(null)?.let(onDropped)
    }
}
