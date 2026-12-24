package com.guyiome.androidmocap.network

private const val RETRY_DELAY_MS = 3_000L

/** La sonde de [startUdpLivenessProbe] passe une fois par seconde : un refus arrive au plus tard dans ce délai. */
private const val CONFIRM_DELAY_MS = 1_500L

/** Une image perdue ne compte pas ; au-delà de ce délai d'échecs d'affilée, le socket est bon à jeter. */
private const val FAILURE_DELAY_MS = 1_000L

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
    private var failingSinceMs: Long? = null

    /** Personne n'écoute. */
    fun onRefused(nowMs: Long) {
        refusedAtMs = nowMs
        firstSentAtMs = null
        failingSinceMs = null
        if (!listening) return
        listening = false
        onListeningChanged(false)
    }

    /**
     * Le système n'a pas pu envoyer, réseau coupé par exemple. Vrai quand ça dure : il faut alors un socket neuf, car Android
     * attache le socket au réseau du moment et ne le rattache pas quand le Wi-Fi revient.
     */
    fun onFailed(nowMs: Long): Boolean {
        val failingSince = failingSinceMs ?: nowMs.also { failingSinceMs = it }
        return nowMs - failingSince >= FAILURE_DELAY_MS
    }

    /** Vrai quand il est temps de rouvrir un socket après un refus. */
    fun shouldRetry(nowMs: Long): Boolean = nowMs - refusedAtMs >= RETRY_DELAY_MS

    /** À appeler après chaque envoi parti sans refus. */
    fun onSent(nowMs: Long) {
        failingSinceMs = null
        if (listening) return
        val firstSent = firstSentAtMs ?: nowMs.also { firstSentAtMs = it }
        if (nowMs - firstSent < CONFIRM_DELAY_MS) return
        listening = true
        onListeningChanged(true)
    }
}
