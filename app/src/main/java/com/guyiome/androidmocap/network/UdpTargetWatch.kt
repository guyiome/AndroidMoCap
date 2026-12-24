package com.guyiome.androidmocap.network

private const val RETRY_DELAY_MS = 3_000L

/** La sonde de [startUdpLivenessProbe] passe une fois par seconde : un refus arrive au plus tard dans ce délai. */
private const val CONFIRM_DELAY_MS = 1_500L

/**
 * Suit si quelqu'un écoute au bout d'un envoi UDP, pour [VmcOscSender].
 *
 * UDP ne dit jamais « bien reçu », seulement, parfois, « personne n'écoute ici ». La cible est donc supposée à l'écoute au
 * départ, et déclarée revenue quand aucun refus n'a suivi les envois pendant [CONFIRM_DELAY_MS].
 *
 * Pur, sans horloge ni fil à lui : l'appelant donne l'heure, toujours depuis le même fil.
 */
internal class UdpTargetWatch(private val onListeningChanged: (Boolean) -> Unit) {
    private var listening = true
    private var refusedAtMs = 0L
    private var firstSentAtMs: Long? = null

    /** Personne n'écoute. */
    fun onRefused(nowMs: Long) {
        refusedAtMs = nowMs
        firstSentAtMs = null
        if (!listening) return
        listening = false
        onListeningChanged(false)
    }

    /** Vrai quand il est temps de rouvrir un socket après un refus. */
    fun shouldRetry(nowMs: Long): Boolean = nowMs - refusedAtMs >= RETRY_DELAY_MS

    /** À appeler après chaque envoi parti sans refus. */
    fun onSent(nowMs: Long) {
        if (listening) return
        val firstSent = firstSentAtMs ?: nowMs.also { firstSentAtMs = it }
        if (nowMs - firstSent < CONFIRM_DELAY_MS) return
        listening = true
        onListeningChanged(true)
    }
}
