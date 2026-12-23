package com.guyiome.androidmocap.tracking

/**
 * Utilitaires de rotation 3x3 (row-major), partagés entre la pose de tête (MediaPipe) et
 * l'orientation du téléphone ([com.guyiome.androidmocap.sensors.DeviceOrientationTracker]).
 *
 * Toutes les compositions (tête + rotation du téléphone + référence de calibration) se font en
 * multipliant des matrices de rotation, et on ne convertit en degrés qu'une seule fois, à la
 * toute fin. C'est plus robuste que soustraire des angles d'Euler déjà décomposés séparément :
 * ceux-ci ne s'additionnent pas linéairement pour des rotations un peu importantes (ordre des
 * axes non commutatif) -- cause probable de l'inversion d'axes observée quand la calibration est
 * faite téléphone à l'horizontale plutôt qu'à la verticale.
 */
object RotationMath {

    val IDENTITY_3X3: FloatArray = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f,
    )

    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        val result = FloatArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                var sum = 0f
                for (k in 0 until 3) sum += a[row * 3 + k] * b[k * 3 + col]
                result[row * 3 + col] = sum
            }
        }
        return result
    }

    fun transpose(m: FloatArray): FloatArray = floatArrayOf(
        m[0], m[3], m[6],
        m[1], m[4], m[7],
        m[2], m[5], m[8],
    )

    /** Extrait la sous-matrice de rotation 3x3 row-major depuis la matrice 4x4 column-major de MediaPipe. */
    fun rotation3x3FromColumnMajor4x4(m: FloatArray): FloatArray {
        if (m.size < 16) return IDENTITY_3X3.copyOf()
        // column-major 4x4 : élément (ligne r, colonne c) = m[c*4 + r]
        return floatArrayOf(
            m[0], m[4], m[8],
            m[1], m[5], m[9],
            m[2], m[6], m[10],
        )
    }

    /**
     * [pitch (X), yaw (Y), roll (Z)] en degrés depuis une matrice de rotation 3x3 row-major --
     * formule brute, SANS inversion de signe : yaw/roll anatomiquement natifs (pas mirrorés), voir
     * [mirrorEulerDegrees] pour le mode miroir explicite.
     *
     * Historique : le yaw était auparavant inversé ici même
     * (`-atan2(...)`) suite à une validation empirique sur device qui, avec le recul, validait en
     * réalité un comportement mirroré (tête vue "comme dans un miroir") sans que ce soit nommé ni
     * choisi comme tel -- découvert le 10 août 2026 en croisant tête/regard/clignement : la tête
     * partait mirrorée alors que tous les autres blendshapes gauche/droite (regard, clignement...)
     * partaient en convention anatomique, jamais les deux ensemble de façon cohérente. Remis en
     * formule brute ici ; le mode miroir, quand activé, mirrore tête ET blendshapes ensemble, au
     * même endroit ([com.guyiome.androidmocap.ui.MainViewModel]), plutôt que la tête toute seule.
     */
    fun toEulerDegrees(m: FloatArray): FloatArray {
        val pitch = Math.toDegrees(Math.asin((-m[5]).toDouble().coerceIn(-1.0, 1.0))).toFloat()
        val yaw = Math.toDegrees(Math.atan2(m[2].toDouble(), m[8].toDouble())).toFloat()
        val roll = Math.toDegrees(Math.atan2(m[3].toDouble(), m[4].toDouble())).toFloat()
        return floatArrayOf(pitch, yaw, roll)
    }

    /**
     * Applique le mode miroir aux angles d'Euler de la tête -- une vraie réflexion gauche-droite
     * (plan vertical) inverse le yaw (tourner la tête) et le roll (l'incliner d'une épaule à
     * l'autre), mais préserve le pitch (hocher la tête) : conséquence géométrique standard d'une
     * réflexion, pas un choix arbitraire. À appliquer uniquement en même temps que
     * [mirrorBlendshapes] sur les blendshapes -- jamais l'un sans l'autre.
     */
    fun mirrorEulerDegrees(pitchYawRoll: FloatArray): FloatArray =
        floatArrayOf(pitchYawRoll[0], -pitchYawRoll[1], -pitchYawRoll[2])

    /**
     * Convertit un quaternion (x, y, z, w) en matrice de rotation 3x3 row-major -- même format que
     * [rotation3x3FromColumnMajor4x4], pour rejoindre le pipeline de calibration existant
     * ([composeCalibratedEuler]) sans le dupliquer. Préparé pour la fusion ARCore (phase 2) :
     * `com.google.ar.core.Pose#getRotationQuaternion()`
     * expose la pose de tête sous cette forme, contrairement à MediaPipe qui fournit directement une
     * matrice 4x4. Suppose un quaternion déjà normalisé (c'est le cas de celui renvoyé par ARCore).
     */
    fun rotation3x3FromQuaternion(x: Float, y: Float, z: Float, w: Float): FloatArray = floatArrayOf(
        1f - 2f * (y * y + z * z), 2f * (x * y - w * z), 2f * (x * z + w * y),
        2f * (x * y + w * z), 1f - 2f * (x * x + z * z), 2f * (y * z - w * x),
        2f * (x * z - w * y), 2f * (y * z + w * x), 1f - 2f * (x * x + y * y),
    )

    /**
     * De combien le téléphone a tourné dans le plan de son écran, comme un volant, entre [reference] et
     * [current] (orientations téléphone -> monde, voir `DeviceOrientationTracker`). En degrés, positif
     * dans le sens inverse des aiguilles d'une montre vu par la personne.
     *
     * Lu sur la direction de la verticale dans l'écran, donc indépendant du cap : le capteur l'oublie à
     * chaque redémarrage (28° de saut mesurés sur device le 23 décembre 2026, téléphone immobile), et rien ne
     * garantit qu'il ne dérive pas. Téléphone presque à plat, la verticale sort de l'écran et ne dit plus
     * rien : repli sur la rotation totale autour de l'axe de l'écran.
     */
    fun screenRollDegrees(reference: FloatArray, current: FloatArray): Float {
        val before = uprightAngleInScreen(reference)
        val after = uprightAngleInScreen(current)
        val radians = if (before != null && after != null) {
            after - before
        } else {
            val delta = multiply(transpose(reference), current)
            Math.atan2((delta[3] - delta[1]).toDouble(), (delta[0] + delta[4]).toDouble())
        }
        return Math.toDegrees(Math.IEEEremainder(radians, 2 * Math.PI)).toFloat()
    }

    /** Part minimale de la verticale dans le plan de l'écran pour s'y fier : téléphone relevé d'environ 17°. */
    private const val MIN_VERTICAL_IN_SCREEN = 0.3

    /** Angle, en radians, entre le haut de l'écran et la verticale ; `null` téléphone presque à plat. */
    private fun uprightAngleInScreen(deviceToWorld: FloatArray): Double? {
        // Troisième ligne : la verticale du monde, exprimée dans le repère du téléphone.
        val x = deviceToWorld[6].toDouble()
        val y = deviceToWorld[7].toDouble()
        return if (Math.hypot(x, y) < MIN_VERTICAL_IN_SCREEN) null else Math.atan2(x, y)
    }

    /** Écart avec la tenue en cours, en degrés, pour passer à une autre : 45, plus une marge contre les allers-retours. */
    private const val QUARTER_TURN_SWITCH_DEGREES = 55.0

    /**
     * De combien de quarts de tour horaires (0 à 3) tourner l'image de la caméra avant pour que le visage y soit
     * droit, téléphone tenu selon [deviceToWorld]. L'app reste en portrait : téléphone à l'horizontale, il y
     * arrive couché. [current] est gardé tant que la tenue n'a pas franchement changé, ou téléphone presque à plat.
     *
     * [imageRotation] (`Surface.ROTATION_*`) : ce dont CameraX a déjà tourné l'image pour suivre l'affichage. 0 sur un
     * téléphone en plein écran, mais pas en écran partagé, ni sur une tablette : Android y ignore le portrait imposé.
     */
    fun uprightQuarterTurns(deviceToWorld: FloatArray, imageRotation: Int, current: Int): Int {
        val upright = uprightAngleInScreen(deviceToWorld) ?: return current
        val degrees = Math.toDegrees(upright) - imageRotation * 90.0
        val fromCurrent = Math.IEEEremainder(degrees - current * 90.0, 360.0)
        if (Math.abs(fromCurrent) <= QUARTER_TURN_SWITCH_DEGREES) return current
        return Math.floorMod(Math.round(degrees / 90.0).toInt(), 4)
    }

    /**
     * Combine en un seul appel testable les étapes faites à chaque frame dans
     * [com.guyiome.androidmocap.ui.MainViewModel.handleTrackingResult] : annuler la rotation du téléphone
     * depuis la calibration ([phoneRollDegrees], voir [screenRollDegrees]), puis exprimer le résultat
     * relatif à la pose de tête de référence capturée à la calibration ([headRotationReference]).
     * Extrait ici (plutôt que laissé inline dans le ViewModel) précisément pour pouvoir couvrir ce
     * calcul -- le plus délicat de l'app, à l'origine de l'inversion d'axes déjà rencontrée -- par
     * des tests unitaires indépendants d'Android.
     *
     * **Seule la rotation dans le plan de l'écran est annulée**, parce que c'est la seule que MediaPipe voit
     * en entier : le visage tourne d'autant dans l'image. Quand le téléphone bascule ou pivote, le visage
     * s'y déplace sans presque changer d'aspect, et la pose n'en bouge que de 30 à 50 %. L'annuler en
     * totalité ferait donc pencher l'avatar à la place. Mesuré le 23 décembre 2026 sur une caméra simulée
     * et sur un vrai geste. Jusque-là, les trois axes étaient compensés, et dans le repère du téléphone au
     * lieu de celui de la caméra : le volant ressortait doublé, la bascule entière.
     */
    fun composeCalibratedEuler(
        headRotationMatrix: FloatArray,
        phoneRollDegrees: Float,
        headRotationReference: FloatArray,
    ): FloatArray {
        // La caméra avant regarde en sens inverse de la personne : le même mouvement y tourne à l'envers.
        val radians = Math.toRadians(-phoneRollDegrees.toDouble())
        val c = Math.cos(radians).toFloat()
        val s = Math.sin(radians).toFloat()
        val cancelPhoneRoll = floatArrayOf(
            c, -s, 0f,
            s, c, 0f,
            0f, 0f, 1f,
        )
        val headCompensated = multiply(cancelPhoneRoll, headRotationMatrix)
        val finalRotation = multiply(transpose(headRotationReference), headCompensated)
        return toEulerDegrees(finalRotation)
    }
}
