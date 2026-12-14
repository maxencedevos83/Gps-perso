package fr.maxence.gpsperso

import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.maps.Style

/**
 * Vue 3D (bâtiments en relief, carte inclinée) ou 2D (à plat, bâtiments dessinés au sol), partagée par
 * le téléphone et Android Auto.
 *
 * Scintillement des bâtiments 3D en conduite : le style OpenFreeMap « liberty » les dessine à 80 %
 * d'opacité avec une lumière fixée à l'écran (« viewport »). En guidage la carte tourne sans cesse avec
 * le cap de la voiture, donc l'ombrage de chaque façade changeait à chaque mise à jour GPS, et les
 * murs/toits qui se superposent (bâtiment + parties, doublons aux bords des tuiles) se battaient en
 * transparence. On passe la lumière dans le repère de la carte (une façade garde sa teinte quand la
 * carte tourne) et les bâtiments en opaque, avec un léger dégradé vertical pour garder le relief.
 */
object Buildings {

    fun apply(style: Style, threeD: Boolean) {
        val layers = try { style.layers } catch (e: Exception) { return }
        val extrusions = layers.filterIsInstance<FillExtrusionLayer>()
        // Zoom à partir duquel le style remplace les bâtiments au sol par les bâtiments 3D
        val extrusionMin = extrusions.minOfOrNull { it.minZoom } ?: 24f
        for (l in extrusions) {
            l.setProperties(
                PropertyFactory.visibility(if (threeD) Property.VISIBLE else Property.NONE),
                PropertyFactory.fillExtrusionOpacity(1f),
                PropertyFactory.fillExtrusionVerticalGradient(true),
            )
        }
        // En 2D, les bâtiments au sol restent visibles même zoomé (le style les arrête là où la 3D commence)
        for (l in layers.filterIsInstance<FillLayer>()) {
            if (l.sourceLayer != "building") continue
            if (!threeD) l.maxZoom = 24f
            else if (extrusions.isNotEmpty()) l.maxZoom = extrusionMin
        }
        try {
            style.light?.anchor = Property.ANCHOR_MAP
        } catch (e: Exception) {
        }
    }

    /** Écrans à prévenir quand on bascule (téléphone et Android Auto se suivent). Appelé sur le fil principal. */
    private val listeners = mutableListOf<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }

    fun toggle(settings: Settings): Boolean {
        settings.map3d = !settings.map3d
        listeners.toList().forEach { try { it() } catch (e: Exception) {} }
        return settings.map3d
    }

    /** Inclinaison de la caméra en guidage : celle demandée en 3D, toujours à plat en 2D. */
    fun tilt(wanted: Double, threeD: Boolean): Double = if (threeD) wanted else 0.0
}
