package fr.maxence.gpsperso

import android.annotation.SuppressLint
import android.app.Presentation
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.location.Location
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.LocationComponentOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

/**
 * Carte affichée sur l'écran de la voiture : une MapView MapLibre dessinée dans la surface
 * fournie par Android Auto (via un écran virtuel), qui suit la position et l'itinéraire de Nav.
 */
class CarMap(private val carContext: CarContext) : SurfaceCallback, Nav.Listener {

    companion object {
        private const val STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
    }

    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var mapView: MapView? = null
    private var map: MapLibreMap? = null
    // Style de carte utilisable : null pendant qu'un autre style (jour/nuit) se charge,
    // sinon MapLibre lève « Calling getSourceAs when a newer style is loading ».
    private var loadedStyle: Style? = null
    private var style: Style?
        get() = loadedStyle?.takeIf { it.isFullyLoaded }
        set(value) { loadedStyle = value }
    private var locationReady = false
    /** Vitesse actuelle et limitation réunies dans une seule pastille, en bas à droite. */
    private var speedBadge: CarSpeedBadge? = null
    /** Bouton « Signaler » (dangers) au-dessus de la vitesse, touché via onClick d'Android Auto. */
    private var reportButton: TextView? = null
    var onReport: (() -> Unit)? = null
    private var cityView: TextView? = null
    /** Bandeau bleu de la prochaine aire (sur autoroute), juste sous la carte de direction. */
    private var restAreaView: TextView? = null
    /** Panneau de la route actuelle (autoroute, voie rapide, nationale...), au-dessus de la ville. */
    private var roadSign: RoadSignView? = null
    /** Colonne en haut à droite : schéma du rond-point / de la sortie, puis fenêtre d'alerte. */
    private var panels: LinearLayout? = null
    private var junctionFrame: FrameLayout? = null
    private var junctionView: JunctionView? = null
    private var alertPanel: LinearLayout? = null
    private var alertTitle: TextView? = null
    private var alertDistance: TextView? = null
    private var alertArt: RadarView? = null
    private var alertBar: ShrinkBar? = null
    private var alertSpeed: TextView? = null
    /** Cadre rouge autour de l'écran en cas d'excès de vitesse devant un radar. */
    private var speedFrame: View? = null
    private var width = 0
    private var height = 0
    private var visible = Rect()
    private var density = 1f
    /** Agrandissement choisi dans Réglages › Affichage de la carte › Taille sur Android Auto. */
    private var ui = 1.3f

    /** false quand le conducteur a déplacé la carte : bouton « recentrer ». */
    var following = true
        private set
    /** Passage en suivi de la position sans perdre le cadrage (voir Follow). */
    private val follow = Follow()
    var onFollowingChanged: (() -> Unit)? = null

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface ?: return
        release()
        width = container.width
        height = container.height
        if (visible.isEmpty) visible = Rect(0, 0, width, height)
        density = container.dpi / 160f
        ui = Nav.settings.carScale
        val dm = carContext.getSystemService(DisplayManager::class.java)
        val vd = dm.createVirtualDisplay(
            "gps-perso-auto", width, height, container.dpi, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        )
        virtualDisplay = vd
        val pres = Presentation(carContext, vd.display)
        val ctx = pres.context
        MapLibre.getInstance(carContext.applicationContext)
        val root = FrameLayout(ctx)
        val options = MapLibreMapOptions.createFromAttributes(ctx)
            .textureMode(true)
            .logoEnabled(false)
            .attributionEnabled(false)
            .compassEnabled(false)
        val mv = MapView(ctx, options)
        root.addView(mv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        buildPanels(ctx, root)
        speedBadge = CarSpeedBadge(ctx)
        root.addView(speedBadge, FrameLayout.LayoutParams(ds(64), ds(64)))
        reportButton = TextView(ctx).apply {
            text = "⚠"
            textSize = 26f * ui
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#F29900"))
                setStroke(ds(3), Color.WHITE)
            }
        }
        root.addView(reportButton, FrameLayout.LayoutParams(ds(56), ds(56)))
        // Ville : petite étiquette discrète (texte clair sur fond sombre translucide)
        cityView = TextView(ctx).apply {
            textSize = 12f * ui
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.parseColor("#E8EAED"))
            setPadding(ds(10), 0, ds(10), 0)
            background = GradientDrawable().apply {
                cornerRadius = ds(12).toFloat()
                setColor(Color.parseColor("#99202124"))
            }
            visibility = View.GONE
        }
        root.addView(cityView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ds(24)))
        roadSign = RoadSignView(ctx).apply { visibility = View.GONE }
        root.addView(roadSign, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ds(32)))
        restAreaView = TextView(ctx).apply {
            textSize = 15f * ui
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(ds(12), 0, ds(12), 0)
            background = GradientDrawable().apply {
                cornerRadius = ds(12).toFloat()
                setColor(Color.parseColor("#1F5FBF"))
                setStroke(ds(2), Color.WHITE)
            }
            visibility = View.GONE
        }
        root.addView(restAreaView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ds(36)))
        layoutOverlays()

        pres.setContentView(root)
        pres.show()
        presentation = pres
        mapView = mv
        mv.onCreate(null)
        mv.onStart()
        mv.onResume()
        mv.getMapAsync { m ->
            map = m
            m.uiSettings.isLogoEnabled = false
            m.uiSettings.isAttributionEnabled = false
            m.uiSettings.isCompassEnabled = false
            val start = Nav.lastLocation?.let { LatLng(it.latitude, it.longitude) } ?: LatLng(46.6, 2.4)
            m.cameraPosition = CameraPosition.Builder().target(start).zoom(if (Nav.lastLocation != null) 15.0 else 5.0).build()
            val url = if (carContext.isDarkMode) "https://tiles.openfreemap.org/styles/dark" else STYLE_URL
            val local = FullMap.styleJson(carContext, carContext.isDarkMode)
            m.setStyle(if (local != null) Style.Builder().fromJson(local) else Style.Builder().fromUri(url)) { s ->
                style = s
                Buildings.apply(s, Nav.settings.map3d)
                setupLayers(s)
                enableLocation(s)
                drawRoute()
                drawAlerts()
                applyCamera(animate = false)
            }
        }
        Nav.addListener(this)
        Buildings.addListener(on3dChanged)
        Nav.lastLocation?.let { updateSpeed(it) }
        onSpeedLimit(Nav.speedLimit)
        onCity(Nav.city)
        onRestArea(RestAreas.text)
        onRoad(Nav.road)
        Nav.currentAlert?.let { onAlert(it.first, it.second) }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        visible = Rect(visibleArea)
        layoutOverlays()
        applyCamera(animate = true)
    }

    override fun onStableAreaChanged(stableArea: Rect) {}

    /** Toucher de l'écran de la voiture (hôtes Android Auto récents) : bouton Signaler dessiné sur la carte. */
    override fun onClick(x: Float, y: Float) {
        val b = reportButton ?: return
        if (b.visibility != View.VISIBLE) return
        val slop = dp(14)
        if (x >= b.left - slop && x <= b.right + slop && y >= b.top - slop && y <= b.bottom + slop) onReport?.invoke()
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) = release()

    /** Déplacement de la carte au doigt (ou à la molette) en mode « déplacer ». */
    override fun onScroll(distanceX: Float, distanceY: Float) {
        val m = map ?: return
        setFollowing(false)
        m.scrollBy(-distanceX, -distanceY, 0)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        val m = map ?: return
        val delta = Math.log(scaleFactor.toDouble()) / Math.log(2.0)
        if (following && locationReady) m.locationComponent.zoomWhileTracking(m.cameraPosition.zoom + delta, 0)
        else m.moveCamera(CameraUpdateFactory.zoomBy(delta))
    }

    fun zoom(delta: Double) {
        val m = map ?: return
        if (following && locationReady) m.locationComponent.zoomWhileTracking(m.cameraPosition.zoom + delta, 300)
        else m.animateCamera(CameraUpdateFactory.zoomBy(delta), 300)
    }

    fun recenter() {
        setFollowing(true)
        applyCamera(animate = true)
    }

    private fun setFollowing(value: Boolean) {
        if (following == value) return
        following = value
        if (!value) follow.stopped()
        if (!value && locationReady) map?.locationComponent?.cameraMode = CameraMode.NONE
        onFollowingChanged?.invoke()
    }

    fun release() {
        Nav.removeListener(this)
        Buildings.removeListener(on3dChanged)
        mapView?.let {
            it.onPause()
            it.onStop()
            it.onDestroy()
        }
        mapView = null
        map = null
        style = null
        locationReady = false
        follow.stopped()
        presentation?.dismiss()
        presentation = null
        virtualDisplay?.release()
        virtualDisplay = null
    }

    // ---------- Nav ----------

    override fun onLocation(loc: Location, first: Boolean) {
        if (locationReady) map?.locationComponent?.forceLocationUpdate(Heading.forMap(loc))
        updateSpeed(loc)
        if (first) applyCamera(animate = false) else maybeAutoZoom(loc)
    }

    private var autoZoom = 0.0
    private var autoTilt = 45.0

    /** Bascule 3D/2D (téléphone ou voiture) : bâtiments et inclinaison de la caméra. */
    private val on3dChanged: () -> Unit = {
        style?.let { Buildings.apply(it, Nav.settings.map3d) }
        applyCamera(animate = true)
        // Met à jour le bouton 3D/2D de l'écran de guidage, même si la bascule vient du téléphone
        onFollowingChanged?.invoke()
    }
    private var autoZoomAt = 0L

    /** Zoom automatique pendant le guidage (vitesse et prochaine sortie). */
    private fun maybeAutoZoom(loc: Location) {
        val m = map ?: return
        if (!following || !locationReady || !Nav.navigating || follow.transitioning) return
        val now = System.currentTimeMillis()
        if (now - autoZoomAt < 3000) return
        val dist = Nav.lastProgress?.maneuverDistance ?: Double.MAX_VALUE
        // Vue de dessus dans les derniers mètres avant l'intersection
        val tilt = Buildings.tilt(Geo.autoTilt(dist).coerceAtMost(45.0), Nav.settings.map3d)
        if (tilt != autoTilt) {
            autoTilt = tilt
            m.locationComponent.tiltWhileTracking(tilt, 1200)
        }
        val target = targetZoom(if (loc.hasSpeed()) loc.speed else 0f)
        if (Math.abs(target - autoZoom) < 0.3) return
        autoZoomAt = now
        autoZoom = target
        m.locationComponent.zoomWhileTracking(target, 1500)
    }

    /**
     * Zoom de guidage sur l'écran de la voiture : plus éloigné que sur le téléphone (réglage « Distance
     * de vue »), pour voir ce qui arrive ; il se resserre à l'approche d'un rond-point ou d'un virage.
     */
    private fun targetZoom(speedMs: Float): Double {
        val p = Nav.lastProgress
        val dist = p?.maneuverDistance ?: Double.MAX_VALUE
        val bias = Nav.settings.carZoomBias
        val carBias = when {
            p?.maneuver?.kind == Maneuver.Kind.ROUNDABOUT && dist < 400 -> 0.2
            dist < 300 -> bias * 0.4
            else -> bias
        }
        return Geo.autoZoom(speedMs, dist, carBias)
    }

    /** Réglage changé depuis la voiture : on réapplique tout de suite le cadrage. */
    fun refreshCamera() {
        autoZoomAt = 0L
        applyCamera(animate = true)
    }

    override fun onRouteReady(r: Route, isReroute: Boolean) {
        drawRoute()
        if (!isReroute && !Nav.navigating) showWholeRoute(r)
    }

    override fun onRouteCleared() {
        drawRoute()
        applyCamera(animate = true)
    }

    override fun onNavigationStarted() {
        following = true
        drawRoute()
        applyCamera(animate = true)
    }

    override fun onNavigationStopped() {
        ManeuverArrow.update(style, null, null)
        updateJunction(null)
        drawRoute()
        applyCamera(animate = true)
    }

    override fun onProgress(p: Nav.Progress) {
        ManeuverArrow.update(style, Nav.route, p)
        updateJunction(p)
    }

    override fun onRouteOptions(options: List<Route>) = drawRoute()

    override fun onAlertsChanged() = drawAlerts()

    private var alertShownId: String? = null
    private var alertStartDistance = 0.0

    /**
     * Fenêtre d'alerte comme sur le téléphone : radar fixe, radar feu rouge et zone de danger avec
     * le dessin de la route, la limitation, une barre qui se vide et la vitesse (orange si elle est
     * respectée, rouge avec un cadre autour de l'écran sinon) ; les autres alertes dans leur couleur.
     */
    override fun onAlert(alert: Alert?, distance: Double?) {
        val panel = alertPanel ?: return
        if (alert == null || distance == null) {
            alertShownId = null
            panel.visibility = View.GONE
            speedFrame?.visibility = View.GONE
            return
        }
        if (alertShownId != alert.id) {
            alertShownId = alert.id
            alertStartDistance = maxOf(distance, 200.0)
        }
        val d = Geo.formatDistance(distance.coerceAtLeast(0.0))
        val radar = alert.type == AlertType.RADAR_FIXE || alert.type == AlertType.RADAR_FEU || Nav.isDangerZone(alert)
        val limit = if (radar) alert.detail?.let { Regex("\\d{2,3}").find(it)?.value?.toIntOrNull() } ?: Nav.speedLimit else null
        val speed = Nav.lastLocation?.takeIf { it.hasSpeed() }?.let { (it.speed * 3.6f).toInt() }
        val over = radar && limit != null && speed != null && speed > limit + 2
        val color = when {
            over -> Color.parseColor("#B91C1C")
            radar -> Color.parseColor("#C2410C")
            else -> Color.parseColor(alert.type.color)
        }
        panel.background = GradientDrawable().apply { cornerRadius = ds(14).toFloat(); setColor(color) }
        if (radar) {
            val what = when {
                Nav.isDangerZone(alert) -> "⚠  Zone de danger"
                alert.type == AlertType.RADAR_FEU -> "🚦  Radar feu rouge"
                else -> "📷  Radar fixe"
            }
            alertTitle?.text = if (limit != null) "$what · $limit" else what
            alertArt?.apply {
                this.limit = limit
                redLight = alert.type == AlertType.RADAR_FEU
                danger = Nav.isDangerZone(alert)
                // Schéma du rond-point déjà affiché : fenêtre radar compacte pour laisser voir la route
                visibility = if (junctionFrame?.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            alertSpeed?.visibility = if (speed != null) View.VISIBLE else View.GONE
            alertSpeed?.text = when {
                speed == null -> ""
                limit == null -> "$speed km/h"
                over -> "$speed km/h · Ralentis : −${speed - limit}"
                else -> "$speed km/h · ✓ Vitesse OK"
            }
        } else {
            alertTitle?.text = "⚠  ${alert.title}"
            alertArt?.visibility = View.GONE
            alertSpeed?.visibility = View.GONE
        }
        alertDistance?.text = d
        alertBar?.fraction = (distance / alertStartDistance).toFloat()
        speedFrame?.visibility = if (over) View.VISIBLE else View.GONE
        panel.visibility = View.VISIBLE
    }

    /** Schéma du rond-point (400 m avant) ou de la sortie / bifurcation (1,5 km avant), comme sur le téléphone. */
    private fun updateJunction(p: Nav.Progress?) {
        val frame = junctionFrame ?: return
        val man = p?.maneuver
        val range = when {
            man == null || !Nav.navigating -> 0.0
            man.kind == Maneuver.Kind.ROUNDABOUT -> 400.0
            man.isJunction -> 1500.0
            else -> 0.0
        }
        val show = man != null && (p?.maneuverDistance ?: Double.MAX_VALUE) <= range
        if (show) junctionView?.maneuver = man
        val v = if (show) View.VISIBLE else View.GONE
        if (frame.visibility != v) {
            frame.visibility = v
            Nav.currentAlert?.let { onAlert(it.first, it.second) }
        }
    }

    // ---------- Dessin ----------

    private fun dp(v: Int) = (v * density).toInt()
    /** dp agrandi selon la taille choisie pour Android Auto. */
    private fun ds(v: Int) = (v * density * ui).toInt()

    private fun updateSpeed(loc: Location) {
        val kmh = if (loc.hasSpeed()) (loc.speed * 3.6f).toInt() else 0
        speedBadge?.speed = kmh
    }

    override fun onSpeedLimit(limit: Int?) {
        val v = speedBadge ?: return
        if (v.limit == limit) return
        v.limit = limit
        layoutOverlays()
    }

    override fun onRoad(road: Road?) {
        val v = roadSign ?: return
        v.road = road
        v.visibility = if (road?.worthShowing == true) View.VISIBLE else View.GONE
    }

    override fun onCity(name: String?) {
        val v = cityView ?: return
        if (name == null) v.visibility = View.GONE else {
            v.text = name
            v.visibility = View.VISIBLE
        }
    }

    override fun onRestArea(text: String?) {
        val v = restAreaView ?: return
        if (text == null) v.visibility = View.GONE else {
            v.text = text
            v.visibility = View.VISIBLE
        }
    }

    /**
     * Pastilles dans la zone laissée libre par Android Auto (à droite des cartes de guidage) :
     * fenêtres d'alerte et schéma du rond-point en haut à droite, pastille vitesse + limitation en bas
     * à droite avec le bouton Signaler au-dessus, ville en bas à gauche de la zone libre.
     * La voiture est au milieu de l'écran.
     */
    private fun layoutOverlays() {
        val margin = dp(12)
        val rightMargin = (width - visible.right).coerceAtLeast(0) + margin
        val freeWidth = (visible.width() - 2 * margin).coerceAtLeast(ds(160))
        val panelWidth = minOf(freeWidth, ds(250))
        panels?.layoutParams = (panels?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            width = panelWidth
            gravity = Gravity.TOP or Gravity.END
            this.rightMargin = rightMargin
            topMargin = visible.top + margin
        }
        // Vignette du rond-point / de la sortie plus petite, calée à droite, pour mieux voir la carte
        val junctionWidth = minOf(panelWidth, ds(185))
        junctionFrame?.layoutParams = (junctionFrame?.layoutParams as? LinearLayout.LayoutParams)?.apply {
            width = junctionWidth
            gravity = Gravity.END
        }
        junctionFrame?.requestLayout()
        junctionView?.layoutParams = (junctionView?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            height = minOf((junctionWidth * 0.72).toInt(), (visible.height() * 0.36).toInt())
        }
        // Pastille unique : limitation à gauche, vitesse à droite (un seul rond sans limitation connue)
        val badgeH = ds(64)
        val badgeW = if (speedBadge?.limit != null) ds(118) else badgeH
        val badgeTop = (visible.bottom - margin - badgeH).coerceAtLeast(0)
        speedBadge?.layoutParams = (speedBadge?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            width = badgeW
            height = badgeH
            gravity = Gravity.TOP or Gravity.END
            this.rightMargin = rightMargin
            topMargin = badgeTop
        }
        // Bouton dangers juste au-dessus, aligné à droite sur la pastille de vitesse
        reportButton?.layoutParams = (reportButton?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            gravity = Gravity.TOP or Gravity.END
            this.rightMargin = rightMargin + (badgeH - ds(56)) / 2
            topMargin = (badgeTop - dp(10) - ds(56)).coerceAtLeast(0)
        }
        // Ville à gauche, juste au-dessus de l'encart « temps restant » d'Android Auto (bas gauche,
        // vers 74 % de la hauteur) quand les cartes sont à gauche ; sinon en bas à gauche de la zone libre.
        val cardsLeft = visible.left > width * 0.15
        cityView?.layoutParams = (cityView?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = if (cardsLeft) dp(16) else visible.left + margin
            topMargin = if (cardsLeft) (this@CarMap.height * 0.74 - dp(6) - ds(24)).toInt().coerceAtLeast(0)
                else (visible.bottom - margin - ds(24)).coerceAtLeast(0)
        }
        roadSign?.layoutParams = (roadSign?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            gravity = Gravity.TOP or Gravity.START
            height = ds(32)
            leftMargin = if (cardsLeft) dp(16) else visible.left + margin
            val cityTop = if (cardsLeft) (this@CarMap.height * 0.74 - dp(6) - ds(24)).toInt() else visible.bottom - margin - ds(24)
            topMargin = (cityTop - dp(6) - ds(32)).coerceAtLeast(0)
        }
        roadSign?.requestLayout()
        // Aire : bandeau bleu au-dessus du panneau de route, donc juste sous la carte de direction
        // d'Android Auto (cartes à gauche), sinon en haut à gauche de la zone libre.
        restAreaView?.layoutParams = (restAreaView?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            gravity = Gravity.TOP or Gravity.START
            height = ds(36)
            leftMargin = if (cardsLeft) dp(16) else visible.left + margin
            val cityTop = if (cardsLeft) (this@CarMap.height * 0.74 - dp(6) - ds(24)).toInt() else visible.bottom - margin - ds(24)
            topMargin = if (cardsLeft) (cityTop - dp(6) - ds(32) - dp(6) - ds(36)).coerceAtLeast(0)
                else visible.top + margin
        }
        restAreaView?.maxWidth = if (cardsLeft) (visible.left - dp(24)).coerceAtLeast(ds(120))
            else (visible.width() - 2 * margin - ds(250) - dp(8)).coerceAtLeast(ds(160))
        restAreaView?.requestLayout()
        cityView?.maxWidth = if (cardsLeft) (visible.left - dp(24)).coerceAtLeast(ds(80))
            else (visible.width() - 2 * margin - badgeW - dp(16)).coerceAtLeast(ds(80))
        cityView?.requestLayout()
        reportButton?.requestLayout()
        panels?.requestLayout()
        speedBadge?.requestLayout()
    }

    /** Fenêtre d'alerte (radar, zone de danger, accident...) et schéma du rond-point, comme sur le téléphone. */
    private fun buildPanels(ctx: android.content.Context, root: FrameLayout) {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val jf = FrameLayout(ctx).apply {
            background = GradientDrawable().apply { cornerRadius = ds(14).toFloat(); setColor(Color.parseColor("#1F2D27")) }
            clipToOutline = true
            visibility = View.GONE
        }
        val jv = JunctionView(ctx).apply { showRoundaboutName = false }
        jf.addView(jv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ds(170)))
        col.addView(jf, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ds(14), ds(10), ds(14), ds(12))
            clipToOutline = true
            visibility = View.GONE
        }
        val title = TextView(ctx).apply {
            textSize = 17f * ui
            maxLines = 2
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        }
        val dist = TextView(ctx).apply {
            textSize = 30f * ui
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        }
        val art = RadarView(ctx)
        val bar = ShrinkBar(ctx)
        val speed = TextView(ctx).apply {
            textSize = 17f * ui
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        }
        panel.addView(title)
        panel.addView(dist)
        panel.addView(art, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ds(90)).apply { topMargin = dp(6); bottomMargin = dp(6) })
        panel.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ds(6)).apply { topMargin = dp(4); bottomMargin = dp(6) })
        panel.addView(speed)
        col.addView(panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(col, FrameLayout.LayoutParams(ds(250), ViewGroup.LayoutParams.WRAP_CONTENT))

        val frame = View(ctx).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(ds(8), Color.parseColor("#D93025"))
            }
            visibility = View.GONE
        }
        root.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        panels = col; junctionFrame = jf; junctionView = jv; alertPanel = panel
        alertTitle = title; alertDistance = dist; alertArt = art; alertBar = bar; alertSpeed = speed
        speedFrame = frame
    }

    private fun setupLayers(s: Style) {
        // Autres trajets proposés, en gris sous le trajet choisi
        s.addSource(GeoJsonSource("alt-src"))
        s.addLayer(
            LineLayer("alt-line", "alt-src").withProperties(
                PropertyFactory.lineColor(Color.parseColor("#8E9AAF")),
                PropertyFactory.lineWidth(8f * ui),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            )
        )
        s.addSource(GeoJsonSource("route-src"))
        s.addLayer(
            LineLayer("route-casing", "route-src").withProperties(
                PropertyFactory.lineColor(Color.parseColor("#0B57D0")),
                PropertyFactory.lineWidth(13f * ui),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            )
        )
        s.addLayer(
            LineLayer("route-line", "route-src").withProperties(
                PropertyFactory.lineColor(Color.parseColor("#4C8DF6")),
                PropertyFactory.lineWidth(9f * ui),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            )
        )
        // Flèche de la prochaine manœuvre dessinée sur le trajet (comme sur le téléphone)
        ManeuverArrow.addLayers(s, density, 1.2f * ui)
        s.addSource(GeoJsonSource("dest-src"))
        s.addLayer(
            CircleLayer("dest-layer", "dest-src").withProperties(
                PropertyFactory.circleRadius(10f * ui),
                PropertyFactory.circleColor(Color.parseColor("#D93025")),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeWidth(3f),
            )
        )
        // Radars et alertes : petites pastilles colorées, visibles seulement en zoom proche.
        s.addSource(GeoJsonSource("alerts-src"))
        s.addLayer(
            CircleLayer("alerts-layer", "alerts-src").withProperties(
                PropertyFactory.circleRadius(7f * ui),
                PropertyFactory.circleColor(Expression.get("color")),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeWidth(2f),
            ).apply { minZoom = 11f }
        )
    }

    private fun drawRoute() {
        val s = style ?: return
        val r = Nav.route
        val empty = FeatureCollection.fromFeatures(emptyList<Feature>())
        val routeSrc = s.getSourceAs<GeoJsonSource>("route-src")
        if (r == null || r.points.size < 2 || !Nav.navigating) ManeuverArrow.update(s, null, null)
        if (r == null || r.points.size < 2) routeSrc?.setGeoJson(empty)
        else routeSrc?.setGeoJson(Feature.fromGeometry(LineString.fromLngLats(r.points.map { Point.fromLngLat(it[1], it[0]) })))
        val alts = if (Nav.navigating || r == null) emptyList() else Nav.routeOptions.filter { it !== r && it.points.size >= 2 }
        s.getSourceAs<GeoJsonSource>("alt-src")?.setGeoJson(FeatureCollection.fromFeatures(alts.map { a ->
            Feature.fromGeometry(LineString.fromLngLats(a.points.map { Point.fromLngLat(it[1], it[0]) }))
        }))
        val d = Nav.destination
        val destSrc = s.getSourceAs<GeoJsonSource>("dest-src")
        if (d == null) destSrc?.setGeoJson(empty) else destSrc?.setGeoJson(Feature.fromGeometry(Point.fromLngLat(d.lon, d.lat)))
    }

    private val layerIo = Bg.pool("car-layers")
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun drawAlerts() {
        if (style == null) return
        layerIo.execute {
            val features = Nav.allAlerts().map { a ->
                Feature.fromGeometry(Point.fromLngLat(a.lon, a.lat)).apply { addStringProperty("color", a.type.color) }
            }
            val collection = FeatureCollection.fromFeatures(features)
            mainHandler.post { style?.getSourceAs<GeoJsonSource>("alerts-src")?.setGeoJson(collection) }
        }
    }

    private fun positionIconRes(): Int? = when (Nav.settings.positionIcon) {
        "voiture_rouge" -> R.drawable.pos_car_red
        "voiture_noire" -> R.drawable.pos_car_black
        "voiture_bleue" -> R.drawable.pos_car_blue
        "voiture_blanche" -> R.drawable.pos_car_white
        "moto" -> R.drawable.pos_moto
        "camion" -> R.drawable.pos_truck
        else -> null
    }

    @SuppressLint("MissingPermission")
    private fun enableLocation(s: Style) {
        val m = map ?: return
        if (!Nav.hasLocationPermission()) return
        val ctx = presentation?.context ?: return
        val icon = positionIconRes()
        // MapLibre lit la densité des icônes sur le bitmap, qui prend celle du TÉLÉPHONE
        // (souvent ×2,75 à ×3,5) alors que la carte de la voiture est en ×1 environ :
        // sans correction, la voiture paraît minuscule. On compense, puis on l'agrandit
        // selon le réglage « Taille sur Android Auto » (écran vu de plus loin).
        val probe = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
        val bitmapDpi = probe.density
        probe.recycle()
        val phoneDensity = if (bitmapDpi > 0) bitmapDpi / 160f else carContext.resources.displayMetrics.density
        val k = (phoneDensity / density).coerceIn(0.5f, 5f) * ui
        val opts = if (icon == null) LocationComponentOptions.builder(ctx).minZoomIconScale(0.65f * k).maxZoomIconScale(1.0f * k).build() else LocationComponentOptions.builder(ctx)
            .gpsDrawable(icon)
            .foregroundDrawable(icon)
            .foregroundDrawableStale(icon)
            .backgroundDrawable(R.drawable.pos_none)
            .backgroundDrawableStale(R.drawable.pos_none)
            .bearingDrawable(R.drawable.pos_none)
            .accuracyAlpha(0.1f)
            .minZoomIconScale(0.6f * k)
            .maxZoomIconScale(0.8f * k)
            .build()
        val lc = m.locationComponent
        lc.activateLocationComponent(
            LocationComponentActivationOptions.Builder(ctx, s)
                .useDefaultLocationEngine(false)
                .locationComponentOptions(opts)
                .build()
        )
        lc.isLocationComponentEnabled = true
        lc.renderMode = RenderMode.GPS
        locationReady = true
        Nav.lastLocation?.let { lc.forceLocationUpdate(Heading.forMap(it)) }
    }

    /** Suivi de la position : vue inclinée et rapprochée en guidage, vue du dessus sinon. */
    private fun applyCamera(animate: Boolean) {
        val m = map ?: return
        if (!following || !locationReady || Nav.lastLocation == null) return
        val nav = Nav.navigating
        // En guidage, la voiture est au milieu de l'écran (horizontalement), un peu sous la
        // mi-hauteur pour voir la route devant : entre les cartes de gauche et les pastilles de droite.
        val fx: Double
        val fy: Double
        if (nav) {
            fx = width / 2.0
            // Bas de l'écran, mais jamais sous le panneau du temps restant ni collé en haut
            val low = (visible.bottom - ds(48)).toDouble()
            val high = (visible.top + ds(80)).toDouble()
            fy = if (visible.isEmpty || low <= high) height * 0.68 else (height * 0.68).coerceIn(high, low)
        } else {
            fx = visible.exactCenterX().toDouble()
            fy = visible.exactCenterY().toDouble()
        }
        // Marges telles que le centre de la vue tombe exactement sur (fx, fy)
        val padding = doubleArrayOf(
            (2 * fx - width).coerceAtLeast(0.0), (2 * fy - height).coerceAtLeast(0.0),
            (width - 2 * fx).coerceAtLeast(0.0), (height - 2 * fy).coerceAtLeast(0.0)
        )
        val duration = if (animate) 600L else 0L
        val speed = Nav.lastLocation?.takeIf { it.hasSpeed() }?.speed ?: 0f
        autoZoom = targetZoom(speed)
        autoTilt = if (nav) Buildings.tilt(45.0, Nav.settings.map3d) else 0.0
        // Passage en suivi : marges posées avant la transition (sinon MapLibre les ignore et la
        // voiture reste là où l'aperçu du trajet l'avait mise), puis recadrage à l'arrivée.
        follow.track(
            m, CameraMode.TRACKING_GPS, padding,
            if (nav) autoZoom else 15.0, autoTilt, duration
        ) { applyCamera(animate = true) }
    }

    /** Aperçu du trajet complet avant le départ. */
    private fun showWholeRoute(r: Route) {
        val m = map ?: return
        if (r.points.size < 2) return
        setFollowing(false)
        val b = org.maplibre.android.geometry.LatLngBounds.Builder()
        val step = (r.points.size / 200).coerceAtLeast(1)
        r.points.filterIndexed { i, _ -> i % step == 0 || i == r.points.size - 1 }.forEach { b.include(LatLng(it[0], it[1])) }
        try {
            m.animateCamera(
                CameraUpdateFactory.newLatLngBounds(
                    b.build(), visible.left + dp(24), visible.top + dp(24),
                    (width - visible.right) + dp(24), (height - visible.bottom) + dp(24)
                )
            )
        } catch (e: Exception) {
            // trajet trop court
        }
    }
}

/**
 * Vitesse actuelle et limitation dans une seule pastille : panneau de limitation (rond cerclé de
 * rouge) à gauche, vitesse à droite. La pastille passe au rouge en cas d'excès de vitesse.
 */
class CarSpeedBadge(ctx: android.content.Context) : View(ctx) {
    var speed = 0
        set(value) { if (field != value) { field = value; invalidate() } }
    var limit: Int? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = android.graphics.Paint.Align.CENTER
    }

    override fun onDraw(c: android.graphics.Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        val lim = limit
        val over = lim != null && speed > lim + 3
        // Fond de la pastille (bordure grise, rouge en cas d'excès)
        fill.style = android.graphics.Paint.Style.FILL
        fill.color = Color.parseColor(if (over) "#D93025" else "#DADCE0")
        c.drawRoundRect(0f, 0f, w, h, r, r, fill)
        val b = h * 0.05f
        fill.color = if (over) Color.parseColor("#D93025") else Color.WHITE
        c.drawRoundRect(b, b, w - b, h - b, r - b, r - b, fill)
        // Vitesse actuelle, à droite (ou au centre sans limitation)
        val sx = if (lim != null) w - r else w / 2f
        text.color = if (over) Color.WHITE else Color.parseColor("#202124")
        text.textSize = h * 0.40f
        c.drawText(speed.toString(), sx, h * 0.55f, text)
        text.textSize = h * 0.15f
        c.drawText("km/h", sx, h * 0.77f, text)
        if (lim == null) return
        // Panneau de limitation, à gauche
        val lr = r - h * 0.09f
        fill.color = Color.WHITE
        c.drawCircle(r, r, lr, fill)
        fill.style = android.graphics.Paint.Style.STROKE
        fill.strokeWidth = h * 0.10f
        fill.color = Color.parseColor("#D93025")
        c.drawCircle(r, r, lr - fill.strokeWidth / 2f, fill)
        fill.style = android.graphics.Paint.Style.FILL
        text.color = Color.parseColor("#202124")
        text.textSize = if (lim >= 100) h * 0.27f else h * 0.33f
        c.drawText(lim.toString(), r, r + text.textSize * 0.36f, text)
    }
}
