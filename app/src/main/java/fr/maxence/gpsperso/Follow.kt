package fr.maxence.gpsperso

import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.location.OnLocationCameraTransitionListener
import org.maplibre.android.maps.MapLibreMap

/**
 * Suivi de la position avec le bon cadrage (marges, zoom, inclinaison).
 *
 * Piège de MapLibre : quand on passe de « carte libre » à « suivi », la caméra fait une transition
 * d'environ 0,75 s vers la position, et pendant ce temps paddingWhileTracking / zoomWhileTracking /
 * tiltWhileTracking sont tout simplement ignorés. La position restait alors placée avec les anciennes
 * marges (celles de l'aperçu du trajet), d'où une voiture en haut, cachée derrière le bandeau.
 * Ici, les marges sont posées avant la transition, zoom et inclinaison font partie de la transition,
 * et [onSettled] est appelé à la fin pour recalculer le cadrage avec l'écran tel qu'il est devenu.
 */
class Follow {
    private val transitionMs = 750L

    /** true tant que la caméra rejoint la position (les réglages de suivi seraient ignorés). */
    var transitioning = false
        private set
    private var generation = 0

    fun track(
        m: MapLibreMap, mode: Int, padding: DoubleArray, zoom: Double, tilt: Double,
        duration: Long, onSettled: () -> Unit
    ) {
        val lc = m.locationComponent
        if (lc.cameraMode == mode && !transitioning) {
            lc.paddingWhileTracking(padding, duration)
            lc.zoomWhileTracking(zoom, duration)
            lc.tiltWhileTracking(tilt, duration)
            return
        }
        if (lc.cameraMode == mode) return // transition en cours : onSettled recadrera à la fin
        // Une transition précédente annulée par celle-ci ne doit pas effacer l'état de la nouvelle
        val gen = ++generation
        m.moveCamera(CameraUpdateFactory.paddingTo(padding))
        transitioning = true
        lc.setCameraMode(mode, transitionMs, zoom, null, tilt, object : OnLocationCameraTransitionListener {
            override fun onLocationCameraTransitionFinished(cameraMode: Int) {
                if (gen != generation) return
                transitioning = false
                onSettled()
            }

            override fun onLocationCameraTransitionCanceled(cameraMode: Int) {
                // Interrompue (autre mouvement de caméra) : on recadre quand même, onSettled vérifie
                // que le suivi est toujours d'actualité.
                if (gen != generation) return
                transitioning = false
                onSettled()
            }
        })
    }

    /** Sortie du suivi (geste sur la carte, fin du guidage) : plus de transition en attente. */
    fun stopped() {
        generation++
        transitioning = false
    }
}
