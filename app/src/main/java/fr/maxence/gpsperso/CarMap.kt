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
    private var alertView: TextView? = null
    private var speedView: TextView? = null
    private var limitView: TextView? = null
    private var cityView: TextView? = null
    private var width = 0
    private var height = 0
    private var visible = Rect()
    private var density = 1f
    /** Agrandissement choisi dans Réglages › Affichage de la carte › Taille sur Android Auto. */
    private var ui = 1.3f

    /** false quand le conducteur a déplacé la carte : bouton « recentrer ». */
    var following = true
        private set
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

        alertView = TextView(ctx).apply {
            textSize = 20f * ui
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(ds(16), ds(10), ds(16), ds(10))
            visibility = View.GONE
        }
        root.addView(alertView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        speedView = TextView(ctx).apply {
            textSize = 22f * ui
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#202124"))
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(ds(3), Color.parseColor("#DADCE0"))
            }
        }
        root.addView(speedView, FrameLayout.LayoutParams(ds(64), ds(64)))
        limitView = TextView(ctx).apply {
            textSize = 20f * ui
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#202124"))
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(ds(6), Color.parseColor("#D93025"))
            }
            visibility = View.GONE
        }
        root.addView(limitView, FrameLayout.LayoutParams(ds(56), ds(56)))
        cityView = TextView(ctx).apply {
            textSize = 16f * ui
            maxLines = 1
            setTextColor(Color.parseColor("#202124"))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(ds(14), ds(5), ds(14), ds(5))
            background = GradientDrawable().apply {
                cornerRadius = ds(14).toFloat()
                setColor(Color.WHITE)
            }
            visibility = View.GONE
        }
        root.addView(cityView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
            m.setStyle(Style.Builder().fromUri(url)) { s ->
                style = s
                setupLayers(s)
                enableLocation(s)
                drawRoute()
                drawAlerts()
                applyCamera(animate = false)
            }
        }
        Nav.addListener(this)
        Nav.lastLocation?.let { updateSpeed(it) }
        onSpeedLimit(Nav.speedLimit)
        onCity(Nav.city)
        Nav.currentAlert?.let { onAlert(it.first, it.second) }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        visible = Rect(visibleArea)
        layoutOverlays()
        applyCamera(animate = true)
    }

    override fun onStableAreaChanged(stableArea: Rect) {}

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
        if (!value && locationReady) map?.locationComponent?.cameraMode = CameraMode.NONE
        onFollowingChanged?.invoke()
    }

    fun release() {
        Nav.removeListener(this)
        mapView?.let {
            it.onPause()
            it.onStop()
            it.onDestroy()
        }
        mapView = null
        map = null
        style = null
        locationReady = false
        presentation?.dismiss()
        presentation = null
        virtualDisplay?.release()
        virtualDisplay = null
    }

    // ---------- Nav ----------

    override fun onLocation(loc: Location, first: Boolean) {
        if (locationReady) map?.locationComponent?.forceLocationUpdate(loc)
        updateSpeed(loc)
        if (first) applyCamera(animate = false) else maybeAutoZoom(loc)
    }

    private var autoZoom = 0.0
    private var autoTilt = 45.0
    private var autoZoomAt = 0L

    /** Zoom automatique pendant le guidage (vitesse et prochaine sortie). */
    private fun maybeAutoZoom(loc: Location) {
        val m = map ?: return
        if (!following || !locationReady || !Nav.navigating) return
        val now = System.currentTimeMillis()
        if (now - autoZoomAt < 3000) return
        val dist = Nav.lastProgress?.maneuverDistance ?: Double.MAX_VALUE
        // Vue de dessus dans les derniers mètres avant l'intersection
        val tilt = Geo.autoTilt(dist).coerceAtMost(45.0)
        if (tilt != autoTilt) {
            autoTilt = tilt
            m.locationComponent.tiltWhileTracking(tilt, 1200)
        }
        val target = Geo.autoZoom(if (loc.hasSpeed()) loc.speed else 0f, dist, Nav.settings.guidanceZoomBias)
        if (Math.abs(target - autoZoom) < 0.3) return
        autoZoomAt = now
        autoZoom = target
        m.locationComponent.zoomWhileTracking(target, 1500)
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
        applyCamera(animate = true)
    }

    override fun onNavigationStopped() {
        ManeuverArrow.update(style, null, null)
        applyCamera(animate = true)
    }

    override fun onProgress(p: Nav.Progress) {
        ManeuverArrow.update(style, Nav.route, p)
    }

    override fun onAlertsChanged() = drawAlerts()

    override fun onAlert(alert: Alert?, distance: Double?) {
        val v = alertView ?: return
        if (alert == null || distance == null) {
            v.visibility = View.GONE
            return
        }
        v.text = "⚠  ${alert.title} · ${Geo.formatDistance(distance.coerceAtLeast(0.0))}"
        v.background = GradientDrawable().apply {
            cornerRadius = ds(14).toFloat()
            setColor(Color.parseColor(alert.type.color))
        }
        v.visibility = View.VISIBLE
    }

    // ---------- Dessin ----------

    private fun dp(v: Int) = (v * density).toInt()
    /** dp agrandi selon la taille choisie pour Android Auto. */
    private fun ds(v: Int) = (v * density * ui).toInt()

    private fun updateSpeed(loc: Location) {
        val kmh = if (loc.hasSpeed()) (loc.speed * 3.6f).toInt() else 0
        speedView?.text = kmh.toString()
        val over = Nav.speedLimit?.let { kmh > it + 3 } == true
        speedView?.setTextColor(Color.parseColor(if (over) "#D93025" else "#202124"))
    }

    override fun onSpeedLimit(limit: Int?) {
        val v = limitView ?: return
        if (limit == null) v.visibility = View.GONE else {
            v.text = limit.toString()
            v.visibility = View.VISIBLE
        }
    }

    override fun onCity(name: String?) {
        val v = cityView ?: return
        if (name == null) v.visibility = View.GONE else {
            v.text = "📍 $name"
            v.visibility = View.VISIBLE
        }
    }

    /**
     * Pastilles dans la zone laissée libre par Android Auto (à droite des cartes de guidage) :
     * alerte en haut à droite, vitesse et limitation en bas à droite, ville en bas au centre.
     * Avant, elles étaient collées au bord gauche de cette zone, donc au milieu de l'écran.
     */
    private fun layoutOverlays() {
        val margin = dp(12)
        val rightMargin = (width - visible.right).coerceAtLeast(0) + margin
        alertView?.layoutParams = (alertView?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            gravity = Gravity.TOP or Gravity.END
            this.rightMargin = rightMargin
            topMargin = visible.top + margin
        }
        speedView?.layoutParams = (speedView?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            gravity = Gravity.TOP or Gravity.END
            this.rightMargin = rightMargin
            topMargin = (visible.bottom - margin - ds(64)).coerceAtLeast(0)
        }
        limitView?.layoutParams = (limitView?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            gravity = Gravity.TOP or Gravity.END
            this.rightMargin = rightMargin + ds(4)
            topMargin = (visible.bottom - margin - ds(64) - ds(64)).coerceAtLeast(0)
        }
        // Ville : en bas au centre de la zone libre, entre les cartes et la vitesse
        cityView?.layoutParams = (cityView?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            leftMargin = (visible.left - (width - visible.right)) / 2 - ds(40)
            topMargin = (visible.bottom - margin - ds(34)).coerceAtLeast(0)
        }
        cityView?.requestLayout()
        limitView?.requestLayout()
        alertView?.requestLayout()
        speedView?.requestLayout()
    }

    private fun setupLayers(s: Style) {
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
        val opts = if (icon == null) LocationComponentOptions.builder(ctx).minZoomIconScale(1.0f * k).maxZoomIconScale(1.5f * k).build() else LocationComponentOptions.builder(ctx)
            .gpsDrawable(icon)
            .foregroundDrawable(icon)
            .foregroundDrawableStale(icon)
            .backgroundDrawable(R.drawable.pos_none)
            .backgroundDrawableStale(R.drawable.pos_none)
            .bearingDrawable(R.drawable.pos_none)
            .accuracyAlpha(0.1f)
            .minZoomIconScale(0.9f * k)
            .maxZoomIconScale(1.2f * k)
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
        Nav.lastLocation?.let { lc.forceLocationUpdate(it) }
    }

    /** Suivi de la position : vue inclinée et rapprochée en guidage, vue du dessus sinon. */
    private fun applyCamera(animate: Boolean) {
        val m = map ?: return
        if (!following || !locationReady || Nav.lastLocation == null) return
        val lc = m.locationComponent
        val nav = Nav.navigating
        // La voiture est placée dans le bas de la zone visible pour voir la route devant.
        val top = visible.top + (if (nav) (visible.height() * 0.45).toInt() else 0)
        // Horizontalement, la voiture se place au tiers gauche de la zone libre (et non au
        // milieu) : la zone libre est souvent étroite et à droite, la voiture finissait au bord.
        val focusX = visible.left + visible.width() * 0.4
        val left = visible.left.toDouble()
        val right = (width - (2 * focusX - left)).coerceAtLeast(0.0)
        val padding = doubleArrayOf(
            left, top.toDouble(),
            right, (height - visible.bottom).coerceAtLeast(0).toDouble()
        )
        lc.cameraMode = if (nav) CameraMode.TRACKING_GPS else CameraMode.TRACKING
        val duration = if (animate) 600L else 0L
        lc.paddingWhileTracking(padding, duration)
        val speed = Nav.lastLocation?.takeIf { it.hasSpeed() }?.speed ?: 0f
        autoZoom = Geo.autoZoom(speed, Nav.lastProgress?.maneuverDistance ?: Double.MAX_VALUE, Nav.settings.guidanceZoomBias)
        lc.zoomWhileTracking(if (nav) autoZoom else 15.0, duration)
        autoTilt = if (nav) 45.0 else 0.0
        lc.tiltWhileTracking(autoTilt, duration)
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
