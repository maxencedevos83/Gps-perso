package fr.maxence.gpsperso

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.SystemClock

/**
 * Cap affiché sur la carte (orientation de la carte et de l'icône du véhicule).
 *
 * Le cap du GPS n'existe que quand on roule : à l'arrêt (feu rouge, parking) la position arrive sans
 * cap, et MapLibre remettait alors la carte au nord. Ici :
 *  - en roulant (> 7 km/h), on prend le cap du GPS et on le retient ;
 *  - à l'arrêt, on garde ce dernier cap (la voiture n'a pas tourné) pendant 5 minutes ;
 *  - sans cap récent (appli juste ouverte, voiture garée), on se sert de la boussole du téléphone.
 * Seule la position donnée à la carte est modifiée : le guidage et les alertes gardent la vraie.
 */
object Heading : SensorEventListener {
    private const val MIN_SPEED = 2f            // m/s, en dessous le cap GPS part dans tous les sens
    private const val HOLD_MS = 5 * 60_000L

    private var gpsBearing: Float? = null
    private var gpsAt = 0L

    private var sensors: SensorManager? = null
    private var compass: Float? = null
    private var compassOn = false

    fun init(ctx: Context) {
        if (sensors == null) sensors = ctx.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }

    /** Position à donner à la carte : avec un cap, même à l'arrêt, quand on en a un. */
    fun forMap(loc: Location): Location {
        val now = SystemClock.elapsedRealtime()
        val moving = loc.hasBearing() && loc.hasSpeed() && loc.speed >= MIN_SPEED &&
            (!loc.hasBearingAccuracy() || loc.bearingAccuracyDegrees < 35f)
        if (moving) {
            gpsBearing = loc.bearing
            gpsAt = now
            setCompass(false)
            return loc
        }
        val held = gpsBearing?.takeIf { now - gpsAt < HOLD_MS }
        val bearing = held ?: run { setCompass(true); compass } ?: return loc
        if (held != null) setCompass(false)
        return Location(loc).apply { this.bearing = bearing }
    }

    /** Fin du suivi de la position : plus besoin de la boussole. */
    fun stop() = setCompass(false)

    private fun setCompass(on: Boolean) {
        if (on == compassOn) return
        val sm = sensors ?: return
        if (on) {
            val s = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
            compassOn = sm.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
        } else {
            sm.unregisterListener(this)
            compassOn = false
            compass = null
        }
    }

    private val rot = FloatArray(9)
    private val remapped = FloatArray(9)
    private val orient = FloatArray(3)

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        // Téléphone posé à plat ou tenu en main : axe Y (haut de l'écran). Téléphone debout
        // (support de voiture) : on prend la direction vers laquelle regarde le dos du téléphone.
        val upright = Math.abs(rot[8]) < 0.5f
        val m = if (upright) {
            SensorManager.remapCoordinateSystem(rot, SensorManager.AXIS_X, SensorManager.AXIS_Z, remapped)
            remapped
        } else rot
        SensorManager.getOrientation(m, orient)
        val deg = ((Math.toDegrees(orient[0].toDouble()) + 360) % 360).toFloat()
        // Lissage pour éviter que la carte tremble (en tenant compte du passage 359° → 0°)
        val prev = compass
        compass = if (prev == null) deg else {
            val diff = ((deg - prev + 540) % 360) - 180
            ((prev + diff * 0.15f) + 360) % 360
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
