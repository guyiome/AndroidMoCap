package com.guyiome.androidmocap.network

import com.guyiome.androidmocap.logging.AppLog
import com.guyiome.androidmocap.tracking.FaceTrackingResult
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.PortUnreachableException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Implémente le protocole iFacialMocap (le même que celui utilisé par MeowFace sur Android),
 * compatible nativement avec les sources d'entrée "MeowFace" / iFacialMocap de VBridger, VTube
 * Studio, VSeeFace...
 *
 * Contrairement à VMC, c'est le PC qui initie la connexion : il envoie une chaîne de handshake
 * en UDP sur le port 49983 du téléphone, et le téléphone lui répond ensuite en streaming sur ce
 * même port. Pas besoin de saisir l'IP du PC côté app -- juste de renseigner l'IP du téléphone
 * côté VBridger / VTube Studio (voir [getLocalIpAddress]).
 */
class IFacialMocapSender(
    private val onStatusChanged: (connectedTo: String?) -> Unit,
) {
    companion object {
        private const val TAG = "IFacialMocapSender"
        const val PORT = 49983
        private const val HANDSHAKE = "iFacialMocap_sahuasouryya9218sauhuiayeta91555dy3719"
        private const val STOP_HANDSHAKE = "iFacialMocap_UDPTCPSTOP_sahuasouryya9218sauhuiayeta91555dy3719"

        /**
         * Temporisation entre deux tentatives après un échec de réception. Sans elle, un échec
         * immédiat et répété (le système refuse le socket au lieu de laisser [DatagramSocket.receive]
         * bloquer -- cas de figure introduit par la permission réseau local d'Android 17, voir
         * [LocalNetworkPermission]) ferait tourner le thread d'écoute à vide à pleine vitesse,
         * pour rien et au détriment de la batterie.
         */
        private const val RECEIVE_RETRY_DELAY_MS = 500L

        /**
         * Construit le message texte du protocole iFacialMocap à partir d'un résultat de tracking
         * -- extrait en fonction pure (aucune dépendance socket/réseau) pour être testable en JVM,
         * voir [send] qui en dépend pour construire le paquet UDP envoyé.
         */
        internal fun buildMessage(result: FaceTrackingResult): String = buildString {
            for (blendshape in result.blendshapes) {
                val name = toIFacialMocapName(blendshape.name) ?: continue
                append(name)
                append('-')
                append((blendshape.score * 100f).toInt())
                append('|')
            }
            // Pose de tête (matrice de transformation MediaPipe) + direction du regard (dérivée
            // des blendshapes eyeLookUp/Down/In/Out). Position X/Y/Z pas encore branchée : zéro,
            // sans casser le parseur côté récepteur.
            val (pitch, yaw, roll) = result.headEulerDegrees
            val (leftPitch, leftYaw, _) = result.leftEyeEulerDegrees
            val (rightPitch, rightYaw, _) = result.rightEyeEulerDegrees
            append("=head#$pitch,$yaw,$roll,0,0,0|rightEye#$rightPitch,$rightYaw,0|leftEye#$leftPitch,$leftYaw,0|")
        }

        /**
         * Ici, gauche et droite sont le sens du mouvement, pas un côté du visage : iFacialMocap garde le nom
         * entier, et VBridger lit la bouche de côté sous ces noms-là (voir `VBridgerFormulas`, MouthX).
         */
        private val DIRECTION_NAMES = setOf("mouthLeft", "mouthRight", "jawLeft", "jawRight")

        /**
         * MediaPipe utilise le suffixe "Left"/"Right" (ex. eyeBlinkLeft), iFacialMocap utilise "_L"/"_R", sauf
         * pour [DIRECTION_NAMES].
         */
        internal fun toIFacialMocapName(mediaPipeName: String): String? = when {
            mediaPipeName == "_neutral" -> null
            mediaPipeName in DIRECTION_NAMES -> mediaPipeName
            mediaPipeName.endsWith("Left") -> mediaPipeName.removeSuffix("Left") + "_L"
            mediaPipeName.endsWith("Right") -> mediaPipeName.removeSuffix("Right") + "_R"
            else -> mediaPipeName
        }
    }

    private val running = AtomicBoolean(false)
    private val sendExecutor = Executors.newSingleThreadExecutor()

    // Accès toujours depuis sendExecutor.
    private val failures = UdpSendFailures()
    private var socket: DatagramSocket? = null

    // La spec iFacialMocap précise que la réponse va toujours sur le port fixe 49983 du PC,
    // PAS sur le port source (souvent éphémère) du paquet de handshake reçu.
    @Volatile private var targetAddress: InetAddress? = null

    // Socket dédié à l'envoi, distinct de [socket] (qui écoute sur le port fixe 49983 et doit
    // rester non connecté pour pouvoir recevoir un handshake de n'importe quelle IP) -- connecté à
    // la cible (voir [openSendSocket]) uniquement pour détecter sa déconnexion via
    // [PortUnreachableException], voir [send]. Muté depuis deux threads (écoute + envoi).
    //
    // AtomicReference plutôt que @Volatile var (revue de code, 13 août 2026) : contrairement à
    // VmcOscSender (un seul connect() par instance, jamais réassigné), ce socket change plusieurs
    // fois sur la même instance (un nouveau handshake à chaque reconnexion VBridger) -- la détection
    // de déconnexion peut être déclenchée en même temps par [send] et par la sonde de vivacité pour
    // le même socket ; sans opération atomique de type "compare-and-set" pour la transition
    // socket -> null, les deux pourraient passer un simple test `sendSocket === source` avant que
    // l'un des deux ne le mette à null, doublant l'appel à [onStatusChanged]. Voir [onSendSocketUnreachable].
    private val sendSocket = AtomicReference<DatagramSocket?>(null)

    /**
     * Tente de connecter ce socket à [address]/[PORT] (revue de code, 13 août 2026 : l'icône
     * restait "connecté" indéfiniment si VBridger se fermait sans envoyer [STOP_HANDSHAKE], ex.
     * fermeture forcée/crash plutôt qu'un arrêt propre) -- même principe que
     * `VmcOscSender.connect()`, voir son kdoc pour le détail du mécanisme ICMP/
     * [PortUnreachableException], ses limites, **et la régression du même jour** (`connect()` sur
     * une cible avec laquelle le socket n'a jamais échangé de trafic peut échouer immédiatement sur
     * ce réseau) -- corrigée ici de la même façon : `connect()` en best-effort, un échec dégrade en
     * mode non connecté (voir [DatagramSocket.isConnected] dans [send]) plutôt que d'empêcher tout
     * envoi silencieusement (contrairement à VMC, un échec ici n'aurait pas fait échouer la
     * connexion visiblement -- [startListening] appelle [onStatusChanged] avec l'IP quoi qu'il
     * arrive -- juste plus aucune donnée envoyée, sans erreur visible : plus sournois, pas moins
     * grave).
     *
     * ⚠️ **`send()` seul insuffisant, confirmé sur device et corrigé (13 août 2026)** : voir le kdoc
     * de [startUdpLivenessProbe] (même mécanisme que `VmcOscSender`, découvert dessus en premier) --
     * `connect()` réussi n'empêchait pas [PortUnreachableException] de ne jamais remonter dans
     * `send()` une fois le récepteur fermé, sur ce device. Sonde dédiée démarrée ici en complément.
     *
     * [retry] : voir [reopenSendSocket], une fois par seconde tant que le réseau manque -- pas la peine d'en
     * remplir le journal.
     */
    private fun openSendSocket(address: InetAddress, retry: Boolean = false): DatagramSocket? {
        val newSocket = try {
            DatagramSocket()
        } catch (e: Exception) {
            AppLog.w(TAG, "Impossible d'ouvrir le socket UDP d'envoi vers $address:$PORT", e)
            return null
        }
        try {
            newSocket.connect(address, PORT)
            startUdpLivenessProbe(newSocket, "IFacialMocapLivenessProbe", TAG) { onSendSocketUnreachable(newSocket) }
        } catch (e: Exception) {
            val message = "Connexion socket UDP échouée vers $address:$PORT, poursuite en mode non connecté " +
                "(pas de détection de déconnexion pour cette session)"
            if (retry) AppLog.d(TAG, message) else AppLog.w(TAG, message, e)
        }
        return newSocket
    }

    /**
     * Point d'entrée unique pour signaler une cible devenue injoignable, que ce soit détecté par
     * [send] (le chemin d'origine, insuffisant seul -- voir le kdoc de [openSendSocket]) ou par la
     * sonde dédiée ([startUdpLivenessProbe]) -- les deux peuvent se déclencher pour le même socket
     * quasi simultanément. `compareAndSet(source, null)` (plutôt qu'un simple test suivi d'une
     * affectation, revue de code du 13 août 2026) garantit qu'un seul des deux appelants gagne la
     * transition socket -> null et exécute donc la suite une seule fois -- si un nouveau handshake
     * est arrivé entretemps ([sendSocket] a déjà changé), ou si l'autre appelant a gagné la course,
     * le `compareAndSet` échoue et cet appel n'a plus d'effet sur l'état. [source] est dans tous les
     * cas fermé (évite de laisser fuir ce socket devenu orphelin).
     */
    private fun onSendSocketUnreachable(source: DatagramSocket) {
        if (sendSocket.compareAndSet(source, null)) {
            targetAddress = null
            AppLog.i(TAG, "Cible UDP/VBridger injoignable (ICMP port injoignable) -- déconnexion détectée")
            onStatusChanged(null)
        }
        source.close()
    }

    /**
     * Remplace [source], dont les envois échouent, par un socket neuf vers la même cible (voir [UdpSendFailures]).
     * Sans ça, une coupure de Wi-Fi arrêtait l'envoi jusqu'à ce que le PC se reconnecte de lui-même. Rien à
     * faire si un handshake ou un arrêt est passé entretemps.
     */
    private fun reopenSendSocket(source: DatagramSocket, address: InetAddress) {
        val fresh = openSendSocket(address, retry = true) ?: return
        if (sendSocket.compareAndSet(source, fresh)) source.close() else fresh.close()
    }

    /** Démarre l'écoute du handshake sur le port 49983. Idempotent. */
    fun startListening() {
        if (running.getAndSet(true)) return
        Thread({
            try {
                val sock = DatagramSocket(PORT)
                socket = sock
                val buffer = ByteArray(4096)
                var consecutiveReceiveFailures = 0
                while (running.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        sock.receive(packet)
                        consecutiveReceiveFailures = 0
                    } catch (e: Exception) {
                        if (!running.get()) continue
                        consecutiveReceiveFailures++
                        // Première erreur en ERROR, pas en WARN : le niveau de journalisation par
                        // défaut de l'app est ERROR, donc un WARN ici n'atteignait jamais le
                        // fichier de logs. C'est précisément ce qui a rendu l'issue #41
                        // indiagnosticable -- l'utilisateur ne pouvait rapporter que "Share logs"
                        // répondant qu'il n'y avait rien à ce niveau. Les suivantes sont tues :
                        // une panne de réception se répète, elle n'a pas à noyer le fichier.
                        if (consecutiveReceiveFailures == 1) {
                            AppLog.e(
                                TAG,
                                "Erreur de réception UDP sur le port $PORT (erreurs suivantes " +
                                    "silencieuses jusqu'au retour à la normale)",
                                e,
                            )
                        }
                        try {
                            Thread.sleep(RECEIVE_RETRY_DELAY_MS)
                        } catch (interrupted: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                        continue
                    }
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    when {
                        text.startsWith(HANDSHAKE) -> {
                            targetAddress = packet.address
                            // Nouveau socket ouvert AVANT l'échange atomique (plutôt que fermer
                            // l'ancien puis rouvrir) : sendSocket ne passe jamais par null pendant
                            // la transition, un send() concurrent voit toujours un socket utilisable
                            // (l'ancien jusqu'à l'échange, le nouveau ensuite) plutôt qu'un court
                            // instant sans aucun socket.
                            sendSocket.getAndSet(openSendSocket(packet.address))?.close()
                            onStatusChanged(packet.address.hostAddress)
                        }
                        text.startsWith(STOP_HANDSHAKE) -> {
                            targetAddress = null
                            sendSocket.getAndSet(null)?.close()
                            onStatusChanged(null)
                        }
                    }
                }
            } catch (e: Exception) {
                AppLog.e(TAG, "Impossible d'écouter sur le port $PORT", e)
            }
        }, "IFacialMocapListener").apply {
            isDaemon = true
            start()
        }
    }

    fun send(result: FaceTrackingResult) {
        if (targetAddress == null) return
        if (!result.faceDetected || result.blendshapes.isEmpty()) return
        sendExecutor.execute {
            val out = sendSocket.get() ?: return@execute
            val address = targetAddress ?: return@execute
            try {
                val bytes = buildMessage(result).toByteArray(Charsets.UTF_8)
                // Le socket n'est connecté à address/PORT que si openSendSocket() a réussi (voir son
                // kdoc) -- sinon repli sur l'adresse explicite par paquet, comme avant ce correctif.
                val packet = if (out.isConnected) DatagramPacket(bytes, bytes.size) else DatagramPacket(bytes, bytes.size, address, PORT)
                out.send(packet)
                failures.onSent()
            } catch (e: PortUnreachableException) {
                onSendSocketUnreachable(out)
            } catch (e: Exception) {
                // Cible momentanément injoignable : on laisse tomber cette frame plutôt que de bloquer.
                if (failures.onFailed(System.nanoTime() / 1_000_000)) reopenSendSocket(out, address)
            }
        }
    }

    fun stopListening() {
        if (!running.getAndSet(false)) return
        socket?.close()
        socket = null
        sendSocket.getAndSet(null)?.close()
        targetAddress = null
    }
}
