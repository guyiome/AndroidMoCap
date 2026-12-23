package com.guyiome.androidmocap.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.guyiome.androidmocap.logging.AppLog
import com.guyiome.androidmocap.tracking.RotationMath

/**
 * Lit l'orientation physique du téléphone en continu via le capteur fusionné
 * TYPE_GAME_ROTATION_VECTOR (accéléromètre + gyroscope, sans magnétomètre -- on n'a besoin que de
 * la rotation *relative* du téléphone dans l'espace, pas du nord magnétique, ce qui évite les
 * sautes près de composants électroniques/aimants comme les enceintes).
 *
 * Sert à distinguer "la tête a bougé" de "le téléphone/support a bougé" : MediaPipe calcule la
 * pose de la tête relative à la caméra, donc si le téléphone tourne comme un volant sans que la tête
 * bouge, MediaPipe voit quand même une rotation. Voir [RotationMath.composeCalibratedEuler] pour ce qui
 * en est annulé, et pourquoi pas le reste.
 */
class DeviceOrientationTracker(
    context: Context,
    /** Rotation que la source caméra a déjà donnée à l'image, voir [RotationMath.uprightQuarterTurns]. */
    private val imageRotation: () -> Int,
) : SensorEventListener {

    companion object {
        private const val TAG = "DeviceOrientationTracker"
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    /** Matrice de rotation 3x3 row-major du téléphone dans son repère propre, mise à jour en continu. */
    @Volatile
    private var rotationMatrix: FloatArray = RotationMath.IDENTITY_3X3.copyOf()

    /** Voir [RotationMath.uprightQuarterTurns]. 0 (image inchangée) sans capteur ou avant sa première mesure. */
    @Volatile
    var uprightQuarterTurns: Int = 0
        private set

    fun start() {
        val sensor = rotationSensor
        if (sensor == null) {
            AppLog.w(TAG, "TYPE_GAME_ROTATION_VECTOR indisponible -- compensation de rotation du téléphone désactivée.")
            return
        }
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    /** Capture la matrice de rotation courante, à conserver comme référence de calibration. */
    fun snapshotRotationMatrix(): FloatArray = rotationMatrix.copyOf()

    /**
     * De combien le téléphone a tourné dans le plan de son écran depuis [reference], capturée à la
     * calibration par [snapshotRotationMatrix]. Voir [RotationMath.screenRollDegrees].
     */
    fun screenRollDegreesSince(reference: FloatArray): Float =
        RotationMath.screenRollDegrees(reference, rotationMatrix)

    override fun onSensorChanged(event: SensorEvent) {
        val matrix = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        rotationMatrix = matrix
        uprightQuarterTurns = RotationMath.uprightQuarterTurns(matrix, imageRotation(), uprightQuarterTurns)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
