package com.guyiome.androidmocap.network

/** Images envoyées à VTube Studio et restées sans réponse au-delà desquelles on n'envoie plus rien. */
private const val MAX_PENDING_INJECTIONS = 4

/** Sans réponse depuis ce délai, la connexion est considérée comme perdue : une coupure de Wi-Fi ne lève aucune erreur. */
private const val ANSWER_TIMEOUT_MS = 8_000L

/**
 * Compte les images envoyées à VTube Studio qui attendent encore leur réponse.
 *
 * Sans limite, la file d'envoi de nv-websocket-client garde tout ce que le PC ne lit pas : après un blocage de 10 s, l'avatar
 * rejouait 289 vieilles images en accéléré, contre 4 avec cette limite (mesuré sur PC le 23 décembre 2026). Mieux vaut sauter
 * des images que d'en envoyer de périmées.
 *
 * La limite ne s'applique qu'à partir de la première réponse : un récepteur qui n'en envoie pas garde le comportement d'avant.
 * Appelé depuis le fil d'analyse (envoi) et celui de la WebSocket (réponses).
 */
internal class PendingInjections {
    private var pending = 0
    private var answersComing = false
    private var waitingSinceMs = 0L

    /** À appeler pour chaque image : `false` s'il faut la sauter. */
    @Synchronized
    fun tryAdd(nowMs: Long): Boolean {
        if (answersComing && pending >= MAX_PENDING_INJECTIONS) return false
        if (pending == 0) waitingSinceMs = nowMs
        pending++
        return true
    }

    @Synchronized
    fun onAnswer(nowMs: Long) {
        answersComing = true
        waitingSinceMs = nowMs
        if (pending > 0) pending--
    }

    /** Vrai si un récepteur qui répondait jusque-là ne dit plus rien. */
    @Synchronized
    fun isStalled(nowMs: Long): Boolean =
        answersComing && pending >= MAX_PENDING_INJECTIONS && nowMs - waitingSinceMs > ANSWER_TIMEOUT_MS
}
