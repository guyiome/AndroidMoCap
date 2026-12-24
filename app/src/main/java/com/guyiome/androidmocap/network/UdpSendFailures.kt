package com.guyiome.androidmocap.network

private const val FAILURE_DELAY_MS = 1_000L

/**
 * Dit quand jeter un socket UDP dont les envois échouent, réseau coupé par exemple.
 *
 * Un socket connecté reste attaché au réseau du moment : après une coupure de Wi-Fi, il échoue pour toujours, même le Wi-Fi
 * revenu, alors qu'un socket neuf repart aussitôt (vérifié sur un ROG Phone II le 24 décembre 2026). Une image perdue de temps
 * en temps ne compte pas : il faut [FAILURE_DELAY_MS] d'échecs sans interruption.
 *
 * Pur, sans horloge ni fil à lui : l'appelant donne l'heure, toujours depuis le même fil.
 */
internal class UdpSendFailures {
    private var failingSinceMs: Long? = null

    fun onSent() {
        failingSinceMs = null
    }

    /** Vrai s'il faut un socket neuf. Le compte repart alors de zéro pour celui-ci. */
    fun onFailed(nowMs: Long): Boolean {
        val failingSince = failingSinceMs ?: nowMs.also { failingSinceMs = it }
        if (nowMs - failingSince < FAILURE_DELAY_MS) return false
        failingSinceMs = null
        return true
    }
}
