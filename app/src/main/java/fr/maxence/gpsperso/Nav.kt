package fr.maxence.gpsperso

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Moteur de guidage partagé par le téléphone et Android Auto : position GPS, itinéraire,
 * consignes vocales, radars et trafic. Il vit tant que l'appli tourne, écran verrouillé compris
 * (un service de premier plan le maintient pendant le guidage).
 */
object Nav : LocationListener {

    private const val OFF_ROUTE_METERS = 50.0
    /** Demi-tour proposé seulement en dessous de 90 km/h (m/s). */
    private const val UTURN_MAX_SPEED = 25f
    /** Temps compté pour faire le demi-tour lui-même (s). */
    private const val UTURN_PENALTY_S = 45.0
    /** Gain minimal pour conseiller le demi-tour (s). */
    private const val UTURN_MIN_GAIN_S = 60.0
    /** Les deux trajets doivent partir du même point de la route (m). */
    private const val UTURN_SAME_ROAD_METERS = 12.0
    private const val ALERT_AHEAD_METERS = 800.0
    private const val FREE_DRIVE_ALERT_METERS = 500.0
    /** Au-delà de cet écart à gauche de la route, une alerte sans sens connu est pour la voie d'en face. */
    private const val OTHER_SIDE_METERS = 12.0
    /** Écart de cap maximal entre la route et le sens d'une alerte. */
    private const val DIRECTION_TOLERANCE = 75.0
    private const val INCIDENTS_REFRESH_MS = 15 * 60_000L
    private const val ETA_REFRESH_MS = 10 * 60_000L
    private const val FASTER_CHECK_MS = 5 * 60_000L
    private const val FASTER_SNOOZE_MS = 15 * 60_000L
    /** Retard trafic (TomTom) sur le trajet suivi à partir duquel on parle de bouchon. */
    private const val JAM_DELAY_S = 300.0
    /** Distance devant soi où un accident, une route fermée ou un bouchon justifie de changer. */
    private const val MAJOR_AHEAD_M = 50_000.0
    /** Écart entre deux points de passage imposés pour rester sur le trajet choisi. */
    private const val KEEP_SPACING_M = 15_000.0

    /** État du guidage à un instant donné. */
    class Progress(
        val maneuver: Maneuver?,
        val maneuverDistance: Double,
        val nextManeuver: Maneuver?,
        val remaining: Double,
        val remainingTime: Double,
        val trafficDelay: Double,
        /** Prochaine gare de péage sur le trajet et sa distance (m). */
        val nextToll: TollGate? = null,
        val nextTollDistance: Double = 0.0,
        /** Péages restant à payer jusqu'à l'arrivée (€), 0 si inconnus. */
        val tollsAhead: Double = 0.0,
    ) {
        val arrivalMillis: Long get() = System.currentTimeMillis() + (remainingTime * 1000).toLong()
    }

    /** Tous les rappels arrivent sur le fil principal. */
    interface Listener {
        fun onLocation(loc: Location, first: Boolean) {}
        fun onRouteReady(r: Route, isReroute: Boolean) {}
        fun onRouteError(message: String, isReroute: Boolean) {}
        fun onRouteCleared() {}
        fun onNavigationStarted() {}
        fun onNavigationStopped() {}
        fun onProgress(p: Progress) {}
        fun onAlert(alert: Alert?, distance: Double?) {}
        fun onAlertsChanged() {}
        fun onEtaChanged() {}
        fun onMessage(text: String) {}
        fun onSpeedLimit(limit: Int?) {}
        /** Route où l'on roule (autoroute, voie rapide, nationale...), pour le panneau à l'écran. */
        fun onRoad(road: Road?) {}
        fun onAltitude(meters: Int?) {}
        fun onCity(name: String?) {}
        /** Prochaine aire sur autoroute (« 🅿️ Aire 12 km »), null hors autoroute. */
        fun onRestArea(text: String?) {}
        fun onWeather(warnings: List<Weather.Warning>) {}
        fun onParkingChanged() {}
        fun onRouteOptions(options: List<Route>) {}
        /** Un signalement (police, accident…) vient d'être dépassé : « Toujours là ? ». */
        fun onAlertPassed(alert: Alert) {}
        /** Un trajet nettement plus rapide a été trouvé (trafic) : à accepter ou ignorer. */
        fun onFasterRoute(r: Route, savedSeconds: Int) {}
        /** Après un recalcul hors itinéraire : demi-tour conseillé et/ou trajet rallongé. */
        fun onReroute(info: RerouteInfo) {}
    }

    /**
     * Résultat d'un recalcul hors itinéraire. [uTurn] : faire demi-tour fait gagner [gainSeconds]
     * par rapport à continuer tout droit. [extraSeconds]/[extraMeters] : allongement du trajet
     * par rapport à l'itinéraire quitté (négatif = plus court).
     */
    class RerouteInfo(val uTurn: Boolean, val gainSeconds: Double, val extraSeconds: Double, val extraMeters: Double) {
        val text: String
            get() {
                val longer = if (extraSeconds >= 60) " · +${Geo.formatDuration(extraSeconds)}" +
                    (if (extraMeters >= 500) ", +${Geo.formatDistance(extraMeters)}" else "") else ""
                return if (uTurn) "↶  Faites demi-tour dès que possible$longer"
                else "Nouvel itinéraire$longer"
            }
    }

    private lateinit var app: Context
    lateinit var settings: Settings; private set
    lateinit var alertStore: AlertStore; private set
    lateinit var lufopStore: LufopStore; private set
    lateinit var recentStore: RecentStore; private set
    lateinit var poiStore: PoiStore; private set

    val io = Bg.pool("nav", 3)
    /** Calculs d'itinéraire seuls, pour qu'un recalcul ne reste jamais bloqué derrière OpenStreetMap. */
    private val routeIo = Bg.pool("route")
    /** Requêtes Overpass (une à la fois de toute façon, et parfois très longues). */
    private val osmIo = Bg.pool("osm")
    /** Variante « demi-tour » calculée en même temps que le recalcul normal. */
    private val uTurnIo = Bg.pool("route-demi-tour")
    /** Tracés avec trafic (TomTom/HERE), calculés en même temps que le trajet Valhalla. */
    private val trafficRouteIo = Bg.pool("route-trafic")
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val owners = HashSet<Any>()
    private var locating = false


    var lastLocation: Location? = null; private set
    /** Vitesse maximale de la route actuelle (km/h), si connue. */
    var speedLimit: Int? = null; private set
    var road: Road? = null; private set
    /** Altitude du sol (m) sous la position actuelle. */
    var altitude: Int? = null; private set
    private var altitudeAt: Location? = null
    private var altitudeTime = 0L
    private var altitudeLoading = false
    /** Ville (commune) où l'on se trouve. */
    var city: String? = null; private set
    private var cityAt: Location? = null
    private var cityTime = 0L
    private var cityLoading = false
    var destination: Place? = null; private set
    /** Étape facultative (station, resto) avant la destination. */
    var stop: Place? = null; private set
    var route: Route? = null; private set
    var navigating = false; private set
    var segmentHint = 0; private set
    var lastProgress: Progress? = null; private set
    var currentAlert: Pair<Alert, Double>? = null; private set
    private var offRouteCount = 0
    private var rerouting = false
    private var lastRerouteAt = 0L
    private var startWhenReady = false
    private val spoken = HashSet<String>()

    /** Consigne « Faites demi-tour » affichée tant que le demi-tour n'est pas fait. */
    private var uTurnManeuver: Maneuver? = null
    private var lastUTurnSpokenAt = 0L
    /** Itinéraire quitté et distance restante dessus, pour mesurer l'allongement. */
    private var leftRoute: Route? = null
    private var leftRemaining = 0.0
    private var leftAlong = 0.0

    /** Durée de référence (trafic compris si dispo) pour une distance restante de référence. */
    var etaSeconds = 0.0; private set
    private var etaDistance = 0.0
    var trafficDelay = 0.0; private set
    private var lastEtaAt = 0L

    /** Radars et bornes OSM autour de la zone utile. */
    private var osmAlerts: List<Alert> = emptyList()
    private var osmCenter: Location? = null
    private var osmLoading = false
    /** Incidents TomTom (accidents, bouchons, travaux...). */
    private var incidents: Map<String, Alert> = emptyMap()
    private var lastIncidentsAt = 0L
    private var incidentsCenter: Location? = null
    /** Alertes situées sur l'itinéraire, avec leur position (m) depuis le départ. */
    private var routeAlerts: List<Pair<Alert, Double>> = emptyList()

    /** Événements Bison Futé (routes nationales et autoroutes). */
    private var bisonAlerts: List<Alert> = emptyList()
    private var bisonAt = 0L
    private var bisonLoading = false
    /** Météo prévue sur le trajet. */
    var weatherWarnings: List<Weather.Warning> = emptyList(); private set

    private val ticker = object : Runnable {
        override fun run() {
            periodicRefresh()
            maybeLoadBisonFute()
            main.postDelayed(this, 60_000)
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        Bg.init(app)
        OfflineRouter.init(app)
        settings = Settings(app)
        ignoredCache = settings.ignoredAlerts
        alertStore = AlertStore(app)
        lufopStore = LufopStore(app)
        recentStore = RecentStore(app)
        poiStore = PoiStore(app)
        Voice.init(app, settings)
        Radio.init(app)
        main.postDelayed(ticker, 60_000)
    }

    fun addListener(l: Listener) { if (l !in listeners) listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }
    private fun emit(action: (Listener) -> Unit) = listeners.forEach { action(it) }

    // ---------- Localisation ----------

    fun hasLocationPermission() =
        app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Le téléphone ou la voiture a besoin de la position. */
    fun attach(owner: Any) {
        owners.add(owner)
        startLocation()
        maybeLoadBisonFute()
    }

    /** Plus personne n'affiche la carte : on coupe le GPS, sauf pendant un guidage. */
    fun detach(owner: Any) {
        owners.remove(owner)
        if (owners.isEmpty() && !navigating) {
            stopLocation()
            Radio.stopIfAuto()
        }
    }

    private var fusedClient: com.google.android.gms.location.FusedLocationProviderClient? = null
    private val fusedCallback = object : com.google.android.gms.location.LocationCallback() {
        override fun onLocationResult(result: com.google.android.gms.location.LocationResult) {
            result.lastLocation?.let { onLocationChanged(it) }
        }
    }

    /**
     * Position « fusionnée » des services Google, comme Google Maps : GPS + capteurs du téléphone,
     * plus stable (tunnels, villes) que le GPS brut. Repli sur le GPS brut si indisponible.
     */
    @SuppressLint("MissingPermission")
    fun startLocation() {
        if (locating || !hasLocationPermission()) return
        Heading.init(app)
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = lm.getProviders(true)
        locating = true
        try {
            val client = com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(app)
            val request = com.google.android.gms.location.LocationRequest.Builder(
                com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, 1000L
            ).setMinUpdateIntervalMillis(500L).setWaitForAccurateLocation(false).build()
            client.requestLocationUpdates(request, fusedCallback, Looper.getMainLooper())
                .addOnFailureListener { fusedClient = null; startRawGps() }
            fusedClient = client
        } catch (e: Throwable) {
            fusedClient = null
            startRawGps()
        }
        val last = providers.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        if (last != null && lastLocation == null) onLocationChanged(last)
    }

    @SuppressLint("MissingPermission")
    private fun startRawGps() {
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = lm.getProviders(true)
        if (LocationManager.GPS_PROVIDER in providers) {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
        }
        if (LocationManager.NETWORK_PROVIDER in providers) {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 0f, this, Looper.getMainLooper())
        }
    }

    private fun stopLocation() {
        if (!locating) return
        try { fusedClient?.removeLocationUpdates(fusedCallback) } catch (e: Throwable) { }
        fusedClient = null
        (app.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        locating = false
        Heading.stop()
    }

    override fun onLocationChanged(location: Location) {
        val previous = lastLocation
        // On ignore la position réseau (imprécise) si le GPS a répondu récemment.
        if (location.provider == LocationManager.NETWORK_PROVIDER && previous != null &&
            previous.provider == LocationManager.GPS_PROVIDER && location.time - previous.time < 10_000
        ) return
        // Position très imprécise juste après une bonne : on l'ignore (évite les sauts sur la carte).
        if (previous != null && location.hasAccuracy() && location.accuracy > 80 &&
            previous.hasAccuracy() && previous.accuracy < 30 && location.time - previous.time < 8_000
        ) return
        val first = previous == null
        lastLocation = location
        // Une erreur imprévue ici ne doit jamais couper le suivi de la position.
        try {
            val limit = SpeedLimit.update(location)
            if (limit != speedLimit) {
                speedLimit = limit
                emit { it.onSpeedLimit(limit) }
            }
            val r = SpeedLimit.road ?: routeRoad(location)
            if (r != road) {
                road = r
                emit { it.onRoad(r) }
            }
        } catch (e: Exception) { Bg.record("Erreur évitée (limitation)", e) }
        try { emit { it.onLocation(location, first) } } catch (e: Exception) { Bg.record("Erreur évitée (carte)", e) }
        try {
            maybeUpdateAltitude(location)
            maybeUpdateCity(location)
            if (navigating) updateNavigation(location) else checkFreeDriveAlerts(location)
            Highway.update(location)
            RestAreas.update(location)
            maybeLoadOsmAround(location)
            if (first) periodicRefresh()
        } catch (e: Exception) { Bg.record("Erreur évitée (guidage)", e) }
    }

    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
    @Deprecated("Requis sur les anciennes versions d'Android")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    // ---------- Itinéraire ----------

    /** Nouvelle destination ; [autoStart] lance le guidage dès que l'itinéraire est prêt (voiture). */
    fun setDestination(place: Place, autoStart: Boolean = false): Boolean {
        val loc = lastLocation ?: return false
        if (navigating) stopNavigation()
        destination = place
        if (place.name != "Point sur la carte") recentStore.add(place)
        stop = null
        startWhenReady = autoStart
        fasterDeclinedAt = 0L
        declinedCauses = emptySet()
        declinedDelay = 0.0
        computeRoute(loc, place, isReroute = false)
        return true
    }

    /** Options d'itinéraire changées : on recalcule le trajet en cours (étape conservée). */
    fun recomputeRoute() {
        val loc = lastLocation ?: return
        val dest = destination ?: return
        computeRoute(loc, dest, isReroute = navigating)
    }

    fun addStop(place: Place) {
        val loc = lastLocation ?: return
        val dest = destination ?: return
        stop = place
        say("Étape ajoutée")
        computeRoute(loc, dest, isReroute = true)
    }

    /** Trajets proposés au choix (le premier est le plus rapide selon Valhalla). */
    var routeOptions: List<Route> = emptyList(); private set
    private var optionsFrom: Location? = null

    /** Numéro du dernier calcul demandé : un résultat plus ancien est ignoré. */
    private var routeGen = 0
    private var rerouteStartedAt = 0L

    /**
     * Points de passage pris sur le trajet quitté, pour qu'un recalcul hors itinéraire rejoigne
     * le trajet choisi au lieu de repartir sur le plus rapide. Le premier est à 2 km devant,
     * les suivants tous les [KEEP_SPACING_M] (18 au plus, limite de Valhalla), jusqu'à 2 km de l'arrivée.
     */
    private fun keepPoints(r: Route, along: Double): List<Net.Through> {
        val start = along + 2000
        val end = r.totalDistance - 2000
        if (end - start < 2000) return emptyList()
        val n = (((end - start) / KEEP_SPACING_M).toInt() + 1).coerceIn(1, 18)
        val step = if (n > 1) (end - start) / (n - 1) else 0.0
        return (0 until n).map { k ->
            val p = r.placeAt(start + step * k)
            val seg = r.project(p.lat, p.lon).segment
            Net.Through(p.lat, p.lon, r.bearingAt(seg))
        }
    }

    private fun computeRoute(from: Location, to: Place, isReroute: Boolean, offRoute: Boolean = false, keep: List<Net.Through> = emptyList()) {
        rerouting = true
        rerouteStartedAt = System.currentTimeMillis()
        val gen = ++routeGen
        val via = listOfNotNull(stop)
        val heading = if (from.hasBearing() && from.hasSpeed() && from.speed > 3) from.bearing else null
        val withOptions = !isReroute && via.isEmpty()
        Net.avoidTolls = settings.avoidTolls
        Net.avoidHighways = settings.avoidHighways
        // Hors itinéraire : on calcule aussi le trajet en repartant dans l'autre sens (demi-tour),
        // sauf à vive allure (voie rapide, où le demi-tour est impossible).
        val backward = if (offRoute && heading != null && from.speed < UTURN_MAX_SPEED) uTurnIo.submit(java.util.concurrent.Callable<Route?> {
            try {
                Net.routes(from.latitude, from.longitude, to.lat, to.lon, (heading + 180f) % 360f, via, 0, timeoutMs = 12_000, through = keep).firstOrNull()
            } catch (e: Exception) { null }
        }) else null
        // Nouveau trajet sans étape : on demande aussi à TomTom/HERE leurs trajets les plus rapides
        // avec le trafic et les vitesses réelles, que Valhalla suivra (voir TrafficRoute).
        val shaped = if (withOptions && trafficActive()) trafficRouteIo.submit(java.util.concurrent.Callable<List<Route>> {
            trafficRoutes(from, to, heading)
        }) else null
        routeIo.execute {
            val list = try {
                val plain = try {
                    Net.routes(from.latitude, from.longitude, to.lat, to.lon, heading, via, if (withOptions) 2 else 0,
                        timeoutMs = if (isReroute) 15_000 else 30_000, through = keep)
                } catch (e: Exception) {
                    // Points de passage impossibles à relier (route fermée…) : trajet libre.
                    if (keep.isEmpty() && shaped == null) throw e
                    if (keep.isEmpty()) emptyList()
                    else Net.routes(from.latitude, from.longitude, to.lat, to.lon, heading, via, 0, timeoutMs = 15_000)
                }
                val traffic = try { shaped?.get(40, java.util.concurrent.TimeUnit.SECONDS) } catch (e: Exception) { null }.orEmpty()
                mergeTrafficRoutes(traffic, plain).ifEmpty { throw java.io.IOException("aucun trajet") }
            } catch (e: Exception) {
                main.post {
                    if (gen != routeGen) return@post
                    rerouting = false
                    lastRerouteAt = System.currentTimeMillis()
                    if (destination !== to) return@post
                    startWhenReady = false
                    emit { it.onRouteError(e.message ?: "", isReroute) }
                }
                return@execute
            }
            val forward = list.first()
            val back = try { backward?.get(8, java.util.concurrent.TimeUnit.SECONDS) } catch (e: Exception) { null }
            val gain = back?.let { uTurnGain(forward, it) } ?: 0.0
            val uTurn = gain > 0
            val r = if (uTurn) back!! else forward
            main.post {
                if (gen != routeGen || destination !== to) return@post
                if (!isReroute) {
                    routeOptions = if (list.size > 1) list else emptyList()
                    optionsFrom = from
                }
                onRouteReady(r, isReroute, if (offRoute) gain else null)
                if (routeOptions.size > 1 && !isReroute) emit { it.onRouteOptions(routeOptions) }
            }
            // Le reste (limitations, péages, trafic, voies, météo, radars) ne retarde jamais le guidage.
            io.execute {
                enrichRoute(r, from, to, if (via.isEmpty()) r.samplePlaces() else via, applyLimits = true)
                try { Net.addLanes(r, from.latitude, from.longitude, to.lat, to.lon, heading, via) } catch (e: Exception) { }
                if (!isReroute) loadWeather(r)
                // Péages et bouchons de chaque trajet proposé
                if (list.size > 1) {
                    list.drop(1).forEach { alt -> enrichRoute(alt, from, to, alt.samplePlaces(), applyLimits = false) }
                }
            }
            if (!isReroute) osmIo.execute { loadOsmForRoute(r) }
        }
    }

    /**
     * Trajets les plus rapides selon TomTom (ou HERE) avec le trafic du moment, refaits par Valhalla
     * pour avoir les consignes. Un tracé que Valhalla n'arrive pas à suivre fidèlement est écarté.
     */
    private fun trafficRoutes(from: Location, to: Place, heading: Float?): List<Route> {
        val shapes = try {
            TrafficRoute.shapes(settings, from.latitude, from.longitude, to.lat, to.lon, heading, 2)
        } catch (e: Exception) { emptyList() }
        val out = ArrayList<Route>()
        for (shape in shapes) {
            val through = TrafficRoute.throughPoints(shape)
            if (through.isEmpty()) continue
            val r = try {
                Net.routes(from.latitude, from.longitude, to.lat, to.lon, heading, emptyList(), 0, timeoutMs = 20_000, through = through).firstOrNull()
            } catch (e: Exception) { null } ?: continue
            // Point de passage mal accroché (bretelle, route parallèle) : détour visible sur la longueur.
            if (shape.length > 0 && r.totalDistance > shape.length * 1.08 + 2_000) continue
            if (out.any { TrafficRoute.overlap(it, r) > 0.9 }) continue
            r.trafficTime = shape.travelTime
            r.trafficDelay = shape.delay
            out += r
        }
        return out
    }

    /**
     * Trajets proposés : d'abord ceux du trafic (du plus rapide au plus lent), puis ceux de Valhalla
     * qui passent vraiment ailleurs, trois au plus.
     */
    private fun mergeTrafficRoutes(traffic: List<Route>, plain: List<Route>): List<Route> {
        if (traffic.isEmpty()) return plain
        val list = ArrayList(traffic.sortedBy { it.trafficTime ?: it.totalTime })
        for (p in plain) {
            if (list.size >= 3) break
            if (list.none { TrafficRoute.overlap(it, p) > 0.85 }) list += p
        }
        return list
    }

    /** Limitations et prix des péages (HERE), durée avec trafic (TomTom) d'un trajet. Fil d'arrière-plan. */
    private fun enrichRoute(r: Route, from: Location, to: Place, hereVia: List<Place>, applyLimits: Boolean) {
        if (settings.hasHere) try {
            val info = Here.speedLimits(settings.hereKey, from.latitude, from.longitude, to.lat, to.lon, hereVia, settings.avoidTolls, settings.avoidHighways)
            r.herePoints = info.points
            r.hereLimits = info.limits
            r.tollCost = info.tollCost
            r.tollGates = placeTolls(r, info.tollGates)
            if (applyLimits && route === r) SpeedLimit.setRouteLimits(info.points, info.limits)
        } catch (e: Exception) {
            if (applyLimits) main.post { emit { it.onMessage("HERE indisponible : ${e.message?.take(80)}") } }
        }
        // Trajet issu d'un tracé TomTom/HERE : sa durée avec trafic est déjà connue et exacte.
        if (r.trafficTime == null && trafficActive() && settings.hasTomTom) try {
            val eta = TomTom.eta(settings.tomtomKey, from.latitude, from.longitude, to.lat, to.lon, hereVia)
            r.trafficTime = eta.travelTime
            r.trafficDelay = eta.delay
        } catch (e: Exception) {
            // trafic facultatif
        }
        main.post {
            if (route === r) emit { it.onEtaChanged() }
            if (r in routeOptions) emit { it.onRouteOptions(routeOptions) }
        }
    }

    /** Place chaque gare de péage HERE sur le tracé Valhalla (distance depuis le départ). */
    private fun placeTolls(r: Route, gates: List<TollGate>): List<TollGate> {
        gates.forEach { g ->
            val p = r.project(g.lat, g.lon)
            g.along = if (p.offRoute < 400) p.along else -1.0
        }
        return gates.sortedBy { if (it.along < 0) Double.MAX_VALUE else it.along }
    }

    /**
     * Péages pendant le guidage : annonce du prix à l'approche de la gare (1,5 km),
     * puis rappel du montant payé et de ce qui reste au passage.
     */
    private fun checkTolls(r: Route, along: Double) {
        for (g in r.tollGates) {
            if (g.along < 0) continue
            val d = g.along - along
            if (d in 300.0..1500.0 && spoken.add("t-${g.key}-near")) {
                say("Péage dans ${Geo.spokenDistance(d)}" + (g.price?.let { ", ${Geo.spokenPrice(it)}" } ?: ""))
                emit { it.onMessage("💶 ${g.name} dans ${Geo.formatDistance(d)} : ${g.priceText}") }
            }
            if (d < -20 && d > -1500 && spoken.add("t-${g.key}-paid")) {
                spoken.add("t-${g.key}-near")
                val left = r.tollsAhead(along)
                val rest = if (left > 0.05) " · reste ${Geo.formatPrice(left)} de péages" else " · plus de péage ensuite"
                emit { it.onMessage("💶 ${g.name} : ${g.priceText}$rest") }
            }
        }
    }

    /** L'utilisateur choisit un autre des trajets proposés. */
    fun chooseRoute(r: Route) {
        if (r === route || r !in routeOptions) return
        val dest = destination ?: return
        val from = optionsFrom ?: lastLocation ?: return
        onRouteReady(r, isReroute = false)
        r.trafficTime?.let { etaSeconds = it }
        r.trafficDelay?.let { trafficDelay = it }
        val pts = r.herePoints
        val lim = r.hereLimits
        if (pts != null && lim != null) SpeedLimit.setRouteLimits(pts, lim) else SpeedLimit.clearRouteLimits()
        emit { it.onEtaChanged() }
        io.execute {
            try { Net.addLanes(r, from.latitude, from.longitude, dest.lat, dest.lon, null, r.samplePlaces()) } catch (e: Exception) { }
            loadWeather(r)
        }
        osmIo.execute { loadOsmForRoute(r) }
    }

    /**
     * Gain (s) à faire demi-tour plutôt qu'à continuer, ou 0 si le demi-tour ne vaut pas la peine.
     * Le trajet « demi-tour » doit partir du même point de la même route : sur une route à
     * chaussées séparées, il partirait de la chaussée d'en face, et ce n'est pas un vrai demi-tour.
     */
    private fun uTurnGain(forward: Route, back: Route): Double {
        val a = forward.points.firstOrNull() ?: return 0.0
        val b = back.points.firstOrNull() ?: return 0.0
        if (Geo.distance(a[0], a[1], b[0], b[1]) > UTURN_SAME_ROAD_METERS) return 0.0
        val gain = forward.totalTime - (back.totalTime + UTURN_PENALTY_S)
        return if (gain >= UTURN_MIN_GAIN_S && gain >= forward.totalTime * 0.05) gain else 0.0
    }

    /** [uTurnGain] non nul : recalcul hors itinéraire (gain du demi-tour, 0 = tout droit). */
    private fun onRouteReady(r: Route, isReroute: Boolean, uTurnGain: Double? = null) {
        val previous = leftRoute
        val previousRemaining = leftRemaining
        val wasUTurn = uTurnManeuver != null
        // Le trajet quitté ne sert qu'aux recalculs hors itinéraire.
        if (uTurnGain == null) leftRoute = null
        uTurnManeuver = null
        rerouting = false
        fasterRoute = null
        lastRerouteAt = System.currentTimeMillis()
        route = r
        segmentHint = 0
        offRouteCount = 0
        etaSeconds = r.totalTime
        etaDistance = r.totalDistance.coerceAtLeast(1.0)
        trafficDelay = 0.0
        r.trafficTime?.let { etaSeconds = it }
        r.trafficDelay?.let { trafficDelay = it }
        spoken.removeAll { it.startsWith("m-") }
        computeRouteAlerts()
        lastLocation?.let { refreshEta(it) }
        if (uTurnGain != null) announceReroute(r, uTurnGain, previous, previousRemaining, wasUTurn)
        else if (isReroute) say("Nouvel itinéraire")
        if (trafficActive()) {
            loadIncidents(if (isReroute) TomTom.boxesAlong(r, 0.0, 90_000.0, maxBoxes = 2) else TomTom.boxesAlong(r))
        }
        emit { it.onRouteReady(r, isReroute) }
        if (startWhenReady && !isReroute) {
            startWhenReady = false
            startNavigation()
        }
        if (navigating) lastLocation?.let { updateNavigation(it) }
    }

    /** Un demi-tour est conseillé et pas encore fait. */
    val uTurnPending: Boolean get() = uTurnManeuver != null

    fun clearRoute() {
        stopNavigation()
        leftRoute = null
        uTurnManeuver = null
        route = null
        destination = null
        stop = null
        startWhenReady = false
        routeAlerts = emptyList()
        lastProgress = null
        weatherWarnings = emptyList()
        routeOptions = emptyList()
        SpeedLimit.clearRouteLimits()
        emit { it.onRouteCleared() }
    }

    // ---------- Guidage ----------

    fun startNavigation() {
        val r = route ?: return
        if (navigating) return
        navigating = true
        spoken.clear()
        startLocation()
        NavService.start(app)
        emit { it.onNavigationStarted() }
        r.maneuvers.firstOrNull()?.let { say(it.verbalPre ?: it.instruction) }
        weatherWarnings.firstOrNull()?.let { say("Météo : ${it.text} sur le trajet, vers ${it.place}") }
        lastLocation?.let { updateNavigation(it) }
    }

    fun stopNavigation() {
        if (!navigating) return
        navigating = false
        currentAlert = null
        fasterRoute = null
        NavService.stop(app)
        Voice.stop()
        emit { it.onAlert(null, null) }
        emit { it.onNavigationStopped() }
        if (owners.isEmpty()) stopLocation()
    }

    private fun updateNavigation(loc: Location) {
        val r = route ?: return
        val dest = destination ?: return
        val p = r.project(loc.latitude, loc.longitude, segmentHint)
        segmentHint = p.segment

        // Hors itinéraire : on recalcule après 3 positions fiables consécutives.
        if (p.offRoute > OFF_ROUTE_METERS && loc.accuracy < 40) offRouteCount++ else offRouteCount = 0
        // Un recalcul sans réponse depuis 20 s est abandonné, on en relance un.
        if (rerouting && System.currentTimeMillis() - rerouteStartedAt > 20_000) rerouting = false
        if (offRouteCount >= 3 && !rerouting && System.currentTimeMillis() - lastRerouteAt > 8000) {
            offRouteCount = 0
            // Allongement mesuré par rapport au premier itinéraire quitté (pas au demi-tour proposé
            // entre-temps, qui part déjà dans le « mauvais » sens).
            if (uTurnManeuver == null) {
                leftRoute = r
                leftRemaining = (r.totalDistance - p.along).coerceAtLeast(0.0)
                leftAlong = p.along
            }
            // On rejoint le trajet choisi (pas le plus rapide) : points de passage pris sur le trajet quitté.
            val kept = leftRoute
            val keep = if (stop == null && kept != null) keepPoints(kept, if (kept === r) p.along else leftAlong) else emptyList()
            computeRoute(loc, dest, isReroute = true, offRoute = true, keep = keep)
        }

        stop?.let { st ->
            if (Geo.distance(loc.latitude, loc.longitude, st.lat, st.lon) < 50) {
                stop = null
                say("Vous êtes arrivé à votre étape")
            }
        }

        val remaining = (r.totalDistance - p.along).coerceAtLeast(0.0)
        if (remaining < 30 || Geo.distance(loc.latitude, loc.longitude, dest.lat, dest.lon) < 25) {
            say("Vous êtes arrivé à destination")
            saveParking(loc.latitude, loc.longitude)
            clearRoute()
            return
        }

        // Demi-tour fait : on a avancé sur le nouveau trajet.
        if (uTurnManeuver != null && p.along > 40 && p.offRoute < 30) uTurnManeuver = null

        // Prochaine manœuvre
        val index = r.maneuvers.indexOfFirst { r.cumulative[it.beginIndex] > p.along + 3 }
        var man: Maneuver? = null
        var dist = 0.0
        val uTurn = uTurnManeuver
        if (uTurn != null) {
            man = uTurn
            // Rappel si l'on n'a toujours pas fait demi-tour
            if (System.currentTimeMillis() - lastUTurnSpokenAt > 45_000) {
                lastUTurnSpokenAt = System.currentTimeMillis()
                say(uTurn.instruction)
            }
        } else if (index >= 0) {
            man = r.maneuvers[index]
            dist = r.cumulative[man.beginIndex] - p.along
            val speedKmh = if (loc.hasSpeed()) loc.speed * 3.6 else 50.0
            val what = man.verbalAlert ?: man.instruction
            if (man.isJunction && (speedKmh > 80 || man.onMotorway)) {
                // Sortie ou bifurcation sur voie rapide : annonces à 2 km, 1 km (avec les voies) et 400 m
                if (dist <= 2000 && dist > 1300 && spoken.add("m-$index-2k")) say("Dans 2 kilomètres, $what")
                if (dist <= 1000 && dist > 600 && spoken.add("m-$index-1k")) {
                    say("Dans 1 kilomètre, ${laneHint(man) ?: what}")
                }
                if (dist <= 400 && spoken.add("m-$index-near")) say(man.verbalPre ?: man.instruction)
            } else {
                val farThreshold = if (speedKmh > 90) 1500.0 else 500.0
                val nearThreshold = (speedKmh / 3.6 * 7).coerceIn(40.0, 250.0)
                if (dist <= farThreshold && dist > farThreshold * 0.5 && dist > nearThreshold * 2 && spoken.add("m-$index-far")) {
                    say("Dans ${Geo.spokenDistance(dist)}, $what")
                }
                if (dist <= nearThreshold && spoken.add("m-$index-near")) {
                    say(man.verbalPre ?: man.instruction)
                }
            }
        }

        // Durée restante : référence (trafic compris si dispo) au prorata de la distance
        val remainingTime = etaSeconds * remaining / etaDistance
        checkTolls(r, p.along)
        val nextToll = r.tollGates.firstOrNull { it.along >= 0 && it.along - p.along > -20 }
        val next = if (uTurn != null) r.maneuvers.getOrNull(index).takeIf { index >= 0 } else r.maneuvers.getOrNull(index + 1).takeIf { index >= 0 }
        val progress = Progress(man, dist, next, remaining, remainingTime,
            if (trafficActive()) trafficDelay else 0.0,
            nextToll = nextToll, nextTollDistance = nextToll?.let { it.along - p.along } ?: 0.0, tollsAhead = r.tollsAhead(p.along))
        lastProgress = progress
        emit { it.onProgress(progress) }

        // Alertes devant soi sur l'itinéraire
        val ahead = routeAlerts
            .map { (a, along) -> a to (along - p.along) }
            .filter { it.second in -10.0..ALERT_AHEAD_METERS && wantedNow(it.first, loc) }
            .minByOrNull { it.second }
        showAlert(ahead?.first, ahead?.second)
    }

    /** Recalcul hors itinéraire : demi-tour conseillé, ou trajet rallongé, à la voix et à l'écran. */
    private fun announceReroute(r: Route, uTurnGain: Double, previous: Route?, previousRemaining: Double, wasUTurn: Boolean) {
        // Durées Valhalla des deux côtés (sans trafic), pour comparer ce qui est comparable.
        val extraSeconds = if (previous != null && previous.totalDistance > 0)
            r.totalTime - previous.totalTime * previousRemaining / previous.totalDistance else 0.0
        val extraMeters = if (previous != null) r.totalDistance - previousRemaining else 0.0
        val uTurn = uTurnGain > 0
        val minutes = Math.round(extraSeconds / 60.0)
        val longer = if (minutes >= 1) ", ${if (minutes == 1L) "une minute" else "$minutes minutes"} de plus" else ""
        val now = System.currentTimeMillis()
        if (uTurn) {
            uTurnManeuver = Maneuver(type = 13, instruction = "Faites demi-tour dès que possible",
                verbalAlert = null, verbalPre = null, beginIndex = 0)
            // Toujours pas fait demi-tour : pas besoin de le redire à chaque recalcul.
            if (!wasUTurn || now - lastUTurnSpokenAt > 30_000) {
                lastUTurnSpokenAt = now
                say("Faites demi-tour dès que possible$longer")
            }
        } else say("Nouvel itinéraire$longer")
        if (uTurn || extraSeconds >= 60) {
            val info = RerouteInfo(uTurn, uTurnGain, extraSeconds, extraMeters)
            emit { it.onReroute(info) }
        }
    }

    /** « Restez sur les 2 voies de droite », quand les bonnes voies sont toutes d'un côté. */
    private fun laneHint(man: Maneuver): String? {
        val lanes = man.lanes ?: return null
        val good = lanes.indices.filter { lanes[it].valid }
        if (good.isEmpty() || good.size == lanes.size) return null
        if (good.last() - good.first() + 1 != good.size) return null
        val side = when {
            good.last() == lanes.size - 1 -> "de droite"
            good.first() == 0 -> "de gauche"
            else -> "du milieu"
        }
        return if (good.size == 1) "restez sur la voie $side" else "restez sur les ${good.size} voies $side"
    }

    /** Hors guidage : alerte si un danger est proche et devant (selon le cap). */
    private fun checkFreeDriveAlerts(loc: Location) {
        val moving = loc.hasSpeed() && loc.speed > 4
        if (!moving) {
            showAlert(null, null)
            return
        }
        val dLat = 0.006
        val candidate = alertsNear(loc.latitude, loc.longitude)
            .filter { Math.abs(it.lat - loc.latitude) < dLat && Math.abs(it.lon - loc.longitude) < dLat * 1.6 }
            .map { it to Geo.distance(loc.latitude, loc.longitude, it.lat, it.lon) }
            .filter { (a, d) ->
                d < FREE_DRIVE_ALERT_METERS && wantedNow(a, loc) && (!loc.hasBearing() || run {
                    val heading = loc.bearing.toDouble()
                    val toAlert = Geo.bearing(loc.latitude, loc.longitude, a.lat, a.lon)
                    // Écart latéral par rapport à la ligne de marche (positif à droite)
                    val side = d * Math.sin(Math.toRadians(toAlert - heading))
                    Geo.angleDiff(heading, toAlert) < 50 && inMyDirection(a, heading, side, d)
                })
            }
            .minByOrNull { it.second }
        showAlert(candidate?.first, candidate?.second)
    }

    /**
     * L'alerte concerne-t-elle notre sens de circulation ? Si la source donne le sens (bouchons
     * TomTom/HERE/Bison Futé), on compare les caps. Sinon (radars), on regarde de quel côté de
     * la route est le point : sur une route à chaussées séparées, celui de l'autre sens est
     * à plus de ~12 m sur la gauche. distance sert à tolérer l'imprécision du cap hors trajet.
     */
    private fun inMyDirection(a: Alert, roadBearing: Double, side: Double, distance: Double): Boolean {
        a.heading?.let { return Geo.angleDiff(it, roadBearing) <= DIRECTION_TOLERANCE }
        if (a.source == "moi") return true
        return side >= -(OTHER_SIDE_METERS + distance * 0.03)
    }

    private fun showAlert(alert: Alert?, distance: Double?) {
        val previous = currentAlert
        currentAlert = if (alert != null && distance != null) alert to distance else null
        // Signalement que l'on vient de dépasser (il était tout proche puis a disparu) : on demande s'il est toujours là.
        // Jamais pour les zones de danger importées : on les garde toutes, sans poser la question.
        if (previous != null && (alert == null || alert.id != previous.first.id) && previous.second < 250 &&
            previous.first.type in AlertType.reportable && !isDangerZone(previous.first) &&
            !(previous.first.type == AlertType.DANGER && previous.first.source != "moi") &&
            spoken.add("c-${previous.first.id}")) {
            val passed = previous.first
            emit { it.onAlertPassed(passed) }
        }
        if (alert == null || distance == null) {
            if (previous != null) emit { it.onAlert(null, null) }
            return
        }
        emit { it.onAlert(alert, distance) }
        if (spoken.add("a-${alert.id}")) {
            // Zones de danger en chapelet : une seule annonce tous les 3 km (ou 5 min)
            if (isDangerZone(alert)) {
                val here = lastLocation
                val prev = lastDangerSpoken
                if (here != null && prev != null && here.distanceTo(prev) < 3000 && System.currentTimeMillis() - lastDangerSpokenAt < 300_000) return
                lastDangerSpoken = here
                lastDangerSpokenAt = System.currentTimeMillis()
            }
            val limit = if (alert.detail != null && alert.type != AlertType.BOUCHON) ", limité à ${alert.detail}" else ""
            val length = if (alert.type == AlertType.BOUCHON && alert.detail != null) " sur ${alert.detail}" else ""
            val what = when {
                alert.description?.contains("zone de danger", ignoreCase = true) == true -> "Zone de danger"
                alert.source == "bisonfute" || alert.source == "here" ->
                    alert.description?.lineSequence()?.firstOrNull()?.substringBefore(" ·")?.ifBlank { null } ?: alert.type.spoken
                else -> alert.type.spoken
            }
            say("$what$length dans ${Geo.spokenDistance(distance.coerceAtLeast(50.0))}$limit", Voice.Kind.ALERT)
        }
    }

    /** Cap du véhicule s'il roule (sinon null), pour donner un sens aux signalements. */
    fun movingHeading(loc: Location?): Double? =
        if (loc != null && loc.hasBearing() && loc.hasSpeed() && loc.speed > 3) loc.bearing.toDouble() else null

    /** Pas d'annonce pour un signalement que l'on vient de faire soi-même. */
    fun markSpoken(alertId: String) { spoken.add("a-$alertId") }

    // ---------- Alertes : radars, bornes, incidents, signalements ----------

    /** Toutes les alertes connues : radars (Lufop sinon OSM), bornes, incidents TomTom, signalements perso. */
    @Volatile private var alertsCache: List<Alert>? = null
    @Volatile private var alertsCacheAt = 0L
    @Volatile private var alertGrid: Map<Long, List<Alert>> = emptyMap()

    private fun cell(lat: Double, lon: Double): Long =
        Math.floor(lat / 0.01).toLong() * 100_000L + Math.floor(lon / 0.01).toLong()

    /**
     * Toutes les alertes (radars, incidents, Bison Futé, signalements). Mise en cache : il peut y en
     * avoir plus de 30 000, et la recalculer à chaque position faisait ramer l'appli.
     */
    fun allAlerts(): List<Alert> {
        val now = System.currentTimeMillis()
        alertsCache?.let { if (now - alertsCacheAt < 60_000) return it }
        val list = buildAlerts()
        val grid = HashMap<Long, MutableList<Alert>>()
        for (a in list) if (isAnnounced(a)) grid.getOrPut(cell(a.lat, a.lon)) { ArrayList() }.add(a)
        alertGrid = grid
        alertsCache = list
        alertsCacheAt = now
        return list
    }

    /** Alertes annoncées à proximité (cases de ~1 km autour de la position). */
    private fun alertsNear(lat: Double, lon: Double): List<Alert> {
        allAlerts()
        val grid = alertGrid
        val cLat = Math.floor(lat / 0.01).toLong()
        val cLon = Math.floor(lon / 0.01).toLong()
        val out = ArrayList<Alert>()
        for (i in -1..1) for (j in -1..1) grid[(cLat + i) * 100_000L + (cLon + j)]?.let { out.addAll(it) }
        return out
    }

    private fun buildAlerts(): List<Alert> {
        val lufop = lufopStore.all()
        val hasImportedRadars = lufop.any { it.type != AlertType.BORNE }
        val osm = osmAlerts.filter { it.type == AlertType.BORNE || !hasImportedRadars }
        val bison = if (settings.showBisonFute) bisonAlerts else emptyList()
        return (lufop + osm + incidents.values + bison + alertStore.all())
            .filter { it.type != AlertType.BORNE || settings.showChargers }
    }

    fun isAnnounced(a: Alert): Boolean {
        if (!a.type.announce) return false
        val radar = a.type == AlertType.RADAR_FIXE || a.type == AlertType.RADAR_FEU || a.type == AlertType.RADAR_MOBILE
        if (a.id in ignoredCache) return false
        if (isDangerZone(a) && settings.dangerMode == "jamais") return false
        return !radar || settings.announceRadars
    }

    @Volatile private var ignoredCache: Set<String> = emptySet()

    /** En guidage, sans réponse d'OSM/Valhalla : la route en cours d'après l'itinéraire (A7, N7...). */
    private fun routeRoad(loc: Location): Road? {
        val r = route ?: return null
        if (!navigating) return null
        val along = r.project(loc.latitude, loc.longitude, segmentHint).along
        val i = r.maneuvers.indexOfLast { r.cumulative[it.beginIndex] <= along + 3 }
        val streets = r.maneuvers.getOrNull(i)?.toStreets.orEmpty().ifEmpty { r.maneuvers.getOrNull(i + 1)?.fromStreets.orEmpty() }
        val ref = streets.firstOrNull { Road.normRef(it) != null } ?: return null
        return Road.classify(null, ref, speedLimit)
    }

    fun isDangerZone(a: Alert) = a.description?.contains("zone de danger", ignoreCase = true) == true

    /**
     * Les zones de danger sont très nombreuses (beaucoup de leurres) : en mode « exces »,
     * on ne les signale que si l'on roule au-dessus de la limitation.
     */
    private fun wantedNow(a: Alert, loc: Location): Boolean {
        if (!isDangerZone(a) || settings.dangerMode != "exces") return true
        val limit = a.detail?.let { Regex("\\d{2,3}").find(it)?.value?.toIntOrNull() } ?: speedLimit ?: return false
        val kmh = if (loc.hasSpeed()) loc.speed * 3.6 else return false
        return kmh > limit + 2
    }

    /**
     * Réponse à « Toujours là ? ». Oui : un signalement perso repart pour sa durée de vie.
     * Non : le signalement perso est supprimé, celui d'une autre source n'est plus annoncé.
     */
    fun confirmAlert(a: Alert, stillThere: Boolean) {
        if (a.source == "moi") {
            if (stillThere) alertStore.refresh(a.id) else alertStore.remove(a.id)
            alertsChanged()
        } else if (!stillThere) {
            ignoreAlert(a.id)
        }
        emit { it.onMessage(if (stillThere) "Merci, signalement confirmé" else "Merci, signalement retiré") }
    }

    /** « Leurre » : cette alerte ne sera plus jamais annoncée. */
    fun ignoreAlert(id: String) {
        settings.ignoredAlerts = settings.ignoredAlerts + id
        ignoredCache = settings.ignoredAlerts
        spoken.add("a-$id")
        showAlert(null, null)
        alertsChanged()
    }

    fun clearIgnoredAlerts() {
        settings.ignoredAlerts = emptySet()
        ignoredCache = emptySet()
        alertsChanged()
    }

    private var lastDangerSpoken: Location? = null
    private var lastDangerSpokenAt = 0L

    /** À appeler quand les alertes ont changé (import, signalement, réglage). */
    fun alertsChanged() {
        alertsCache = null
        emit { it.onAlertsChanged() }
        computeRouteAlerts()
    }

    /** Place les alertes sur l'itinéraire (en arrière-plan : il peut y en avoir des milliers). */
    private fun computeRouteAlerts() {
        val r = route ?: run { routeAlerts = emptyList(); return }
        io.execute {
            val alerts = allAlerts().filter { isAnnounced(it) }
            val placed = alerts.mapNotNull { a ->
                r.projectNear(a.lat, a.lon, 40.0) { seg, side -> inMyDirection(a, r.bearingAt(seg), side, 0.0) }?.let { a to it.along }
            }
            main.post { if (route === r) routeAlerts = placed }
        }
    }

    private fun loadOsmForRoute(r: Route) {
        if (r.points.isEmpty()) return
        val pad = 0.02
        val south = r.points.minOf { it[0] } - pad
        val north = r.points.maxOf { it[0] } + pad
        val west = r.points.minOf { it[1] } - pad
        val east = r.points.maxOf { it[1] } + pad
        // Sans Lufop, on prend les radars OSM sur tout l'itinéraire ; les bornes seulement autour de l'arrivée.
        try {
            val found = ArrayList<Alert>()
            if (lufopStore.all().none { it.type != AlertType.BORNE }) found += Net.osmAlerts(south, west, north, east, chargers = false)
            if (settings.showChargers) {
                val end = r.points.last()
                found += Net.osmAlerts(end[0] - 0.05, end[1] - 0.075, end[0] + 0.05, end[1] + 0.075, chargers = true)
                    .filter { it.type == AlertType.BORNE }
            }
            main.post { mergeOsm(found) }
        } catch (e: Exception) {
            main.post { emit { it.onMessage("Radars OpenStreetMap indisponibles pour cet itinéraire") } }
        }
    }

    private fun maybeLoadOsmAround(loc: Location) {
        val center = osmCenter
        if (osmLoading) return
        if (center != null && center.distanceTo(loc) < 5000) return
        osmLoading = true
        osmCenter = loc
        val d = 0.1 // environ 10 km autour
        val chargers = settings.showChargers
        osmIo.execute {
            try {
                val found = Net.osmAlerts(loc.latitude - d, loc.longitude - d * 1.5, loc.latitude + d, loc.longitude + d * 1.5, chargers)
                main.post { mergeOsm(found) }
            } catch (e: Exception) {
                main.post { osmCenter = null }
            } finally {
                main.post { osmLoading = false }
            }
        }
    }

    /** Réglages d'affichage changés : on recharge les radars et bornes OSM autour de soi. */
    fun reloadAround() {
        osmCenter = null
        lastLocation?.let { maybeLoadOsmAround(it) }
    }

    private fun mergeOsm(found: List<Alert>) {
        osmAlerts = (osmAlerts + found).distinctBy { it.id }
        alertsChanged()
    }

    // ---------- Trafic TomTom ----------

    fun trafficActive() = settings.trafficOn && (settings.hasTomTom || settings.hasHere)

    /** Trafic coupé : on oublie les incidents. */
    fun clearIncidents() {
        incidents = emptyMap()
        alertsChanged()
    }

    /** Trafic rallumé : on recharge tout de suite. */
    fun refreshTrafficNow() {
        lastIncidentsAt = 0
        incidentsCenter = null
        periodicRefresh()
    }

    private fun loadIncidents(boxes: List<DoubleArray>) {
        if (!trafficActive() || boxes.isEmpty()) return
        lastIncidentsAt = System.currentTimeMillis()
        val key = settings.tomtomKey
        val hereKey = settings.hereKey
        io.execute {
            val found = ArrayList<Alert>()
            var error: String? = null
            for (b in boxes) {
                if (key.isNotBlank()) try {
                    found += TomTom.incidents(key, b[0], b[1], b[2], b[3])
                } catch (e: Exception) {
                    error = e.message
                }
                if (hereKey.isNotBlank()) try {
                    found += Here.incidents(hereKey, b[0], b[1], b[2], b[3])
                } catch (e: Exception) {
                    error = "HERE : " + e.message
                }
            }
            main.post {
                incidents = incidents + found.associateBy { it.id }
                alertsChanged()
                if (error != null && found.isEmpty()) emit { it.onMessage("Incidents TomTom indisponibles : $error") }
            }
        }
    }

    private fun refreshEta(from: Location) {
        val dest = destination ?: return
        val r = route ?: return
        if (!trafficActive() || !settings.hasTomTom) return
        lastEtaAt = System.currentTimeMillis()
        val key = settings.tomtomKey
        val viaStop = stop
        val via = listOfNotNull(viaStop).ifEmpty { if (navigating) emptyList() else r.samplePlaces() }
        val remaining = if (navigating) (r.totalDistance - r.project(from.latitude, from.longitude, segmentHint).along) else r.totalDistance
        io.execute {
            try {
                val eta = TomTom.eta(key, from.latitude, from.longitude, dest.lat, dest.lon, via)
                main.post {
                    if (route !== r) return@post
                    etaSeconds = eta.travelTime
                    etaDistance = remaining.coerceAtLeast(1.0)
                    trafficDelay = eta.delay
                    emit { it.onEtaChanged() }
                }
            } catch (e: Exception) {
                // on garde la durée Valhalla
            }
        }
    }

    // ---------- Trajet plus rapide (trafic) ----------

    /** Trajet plus rapide proposé, en attente de la réponse du conducteur. */
    var fasterRoute: Route? = null; private set
    private var lastFasterCheckAt = 0L
    private var fasterDeclinedAt = 0L
    /** Causes (incidents, retard) de la proposition affichée, puis de la dernière refusée. */
    private var offerCauses: Set<String> = emptySet()
    private var offerDelay = 0.0
    private var declinedCauses: Set<String> = emptySet()
    private var declinedDelay = 0.0

    /**
     * Toutes les 5 minutes en guidage (trafic TomTom actif). Le trajet choisi est gardé : on ne cherche
     * mieux que s'il y a un bouchon (retard TomTom d'au moins 5 min) ou un accident, une route fermée
     * ou un bouchon signalé dans les 50 km devant. Valhalla propose alors d'autres trajets depuis la
     * position, TomTom donne leur durée avec le trafic ; si l'un fait gagner au moins 5 minutes (et 8 %),
     * on le propose (Accepter / Ignorer). Une proposition refusée ne revient que si la situation
     * s'aggrave (nouvel incident, ou 5 min de retard en plus). Fil principal.
     */
    private fun checkFasterRoute(loc: Location, r: Route) {
        val dest = destination ?: return
        if (stop != null || !settings.hasTomTom || rerouting || fasterRoute != null) return
        val along = r.project(loc.latitude, loc.longitude, segmentHint).along
        val remaining = r.totalDistance - along
        if (remaining < 5000) return
        lastFasterCheckAt = System.currentTimeMillis()
        val key = settings.tomtomKey
        val heading = if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 3) loc.bearing else null
        val mine = listOf(0.25, 0.5, 0.75).map { r.placeAt(along + remaining * it) }
        val hint = segmentHint
        val majorAhead = routeAlertsAhead(loc, 0.0, MAJOR_AHEAD_M)
            .filter { it.first.type == AlertType.ROUTE_FERMEE || it.first.type == AlertType.ACCIDENT || it.first.type == AlertType.BOUCHON }
        val causes = majorAhead.map { it.first.id }.toSet()
        val wasDeclined = fasterDeclinedAt != 0L
        val oldCauses = declinedCauses
        val oldDelay = declinedDelay
        io.execute {
            try {
                val eta = TomTom.eta(key, loc.latitude, loc.longitude, dest.lat, dest.lon, mine)
                val current = eta.travelTime
                // Pas de bouchon ni d'incident majeur devant : on garde le trajet choisi.
                if (eta.delay < JAM_DELAY_S && causes.isEmpty()) return@execute
                // Déjà refusé pour la même raison : on ne redemande pas.
                if (wasDeclined && (causes - oldCauses).isEmpty() && eta.delay < oldDelay + JAM_DELAY_S) return@execute
                Net.avoidTolls = settings.avoidTolls
                Net.avoidHighways = settings.avoidHighways
                // Trajets les plus rapides de TomTom avec le trafic, puis alternatives Valhalla
                val alts = trafficRoutes(loc, dest, heading) +
                    try { Net.routes(loc.latitude, loc.longitude, dest.lat, dest.lon, heading, emptyList(), 2, timeoutMs = 20_000) } catch (e: Exception) { emptyList() }
                var best: Route? = null
                var bestTime = current
                for (a in alts) {
                    // Même chemin que le trajet suivi : rien à proposer
                    val differs = (1..9).any { k ->
                        val p = a.placeAt(a.totalDistance * k / 10.0)
                        r.project(p.lat, p.lon, hint).offRoute > 200
                    }
                    if (!differs) continue
                    val t = a.trafficTime ?: TomTom.eta(key, loc.latitude, loc.longitude, dest.lat, dest.lon, a.samplePlaces()).travelTime
                    if (t < bestTime) { best = a; bestTime = t }
                }
                val b = best ?: return@execute
                val saved = current - bestTime
                if (saved < 300 || saved < current * 0.08) return@execute
                b.trafficTime = bestTime
                main.post {
                    if (route !== r || !navigating || destination !== dest) return@post
                    fasterRoute = b
                    offerCauses = causes
                    offerDelay = eta.delay
                    val min = Math.round(saved / 60.0)
                    val why = majorAhead.minByOrNull { it.second }?.first?.type?.spoken
                        ?: "Bouchon sur votre trajet"
                    say("$why : trajet plus rapide trouvé, $min minutes de gagnées")
                    emit { it.onFasterRoute(b, saved.toInt()) }
                }
            } catch (e: Exception) {
                // trafic facultatif
            }
        }
    }

    /** Le conducteur accepte le trajet plus rapide proposé. */
    fun acceptFasterRoute() {
        val r = fasterRoute ?: return
        val dest = destination ?: return
        val from = lastLocation
        fasterRoute = null
        routeGen++
        onRouteReady(r, isReroute = true)
        r.trafficTime?.let { etaSeconds = it }
        emit { it.onEtaChanged() }
        if (from != null) io.execute {
            enrichRoute(r, from, dest, r.samplePlaces(), applyLimits = true)
            try { Net.addLanes(r, from.latitude, from.longitude, dest.lat, dest.lon, null, emptyList()) } catch (e: Exception) { }
        }
        osmIo.execute { loadOsmForRoute(r) }
    }

    /** Proposition ignorée : pas de nouvelle proposition pendant 15 minutes. */
    fun declineFasterRoute() {
        if (fasterRoute == null) return
        fasterRoute = null
        fasterDeclinedAt = System.currentTimeMillis()
        declinedCauses = declinedCauses + offerCauses
        declinedDelay = maxOf(declinedDelay, offerDelay)
    }

    /** Toutes les minutes : incidents et heure d'arrivée rafraîchis selon les besoins. */
    private fun periodicRefresh() {
        val loc = lastLocation ?: return
        if (!trafficActive()) return
        val now = System.currentTimeMillis()
        val r = route
        if (navigating && r != null) {
            if (now - lastIncidentsAt > INCIDENTS_REFRESH_MS) {
                val along = r.project(loc.latitude, loc.longitude, segmentHint).along
                loadIncidents(TomTom.boxesAlong(r, along, along + 90_000, maxBoxes = 2))
            }
            if (now - lastEtaAt > ETA_REFRESH_MS) refreshEta(loc)
            if (now - lastFasterCheckAt > FASTER_CHECK_MS && now - fasterDeclinedAt > FASTER_SNOOZE_MS) checkFasterRoute(loc, r)
        } else if (!navigating) {
            val center = incidentsCenter
            val moved = center == null || center.distanceTo(loc) > 15_000
            if (moved || now - lastIncidentsAt > INCIDENTS_REFRESH_MS) {
                incidentsCenter = loc
                loadIncidents(listOf(doubleArrayOf(loc.latitude - 0.3, loc.longitude - 0.45, loc.latitude + 0.3, loc.longitude + 0.45)))
            }
        }
    }

    // ---------- Bison Futé, météo, parking ----------

    /** Bison Futé : le fichier national est rechargé toutes les 20 minutes quand l'appli sert. */
    fun maybeLoadBisonFute(force: Boolean = false) {
        if (!settings.showBisonFute || bisonLoading) return
        if (!force && System.currentTimeMillis() - bisonAt < 20 * 60_000) return
        if (!force && owners.isEmpty() && !navigating) return
        bisonLoading = true
        io.execute {
            val found = try { BisonFute.download() } catch (e: Exception) { null }
            main.post {
                bisonLoading = false
                if (found != null) {
                    bisonAt = System.currentTimeMillis()
                    bisonAlerts = found
                    alertsChanged()
                }
            }
        }
    }

    private fun loadWeather(r: Route) {
        if (!settings.showWeather) return
        try {
            val warnings = Weather.alongRoute(r, System.currentTimeMillis()) { lat, lon ->
                try { Net.reverse(lat, lon)?.split(",")?.lastOrNull { it.isNotBlank() }?.trim() } catch (e: Exception) { null } ?: "sur le trajet"
            }
            main.post {
                if (route !== r && route != null) return@post
                weatherWarnings = warnings
                emit { it.onWeather(warnings) }
                if (navigating && warnings.isNotEmpty()) say("Météo : ${warnings.first().text} sur le trajet")
            }
        } catch (e: Exception) {
            // météo facultative
        }
    }

    fun saveParking(lat: Double, lon: Double) {
        settings.parkLat = lat
        settings.parkLon = lon
        settings.parkTime = System.currentTimeMillis()
        emit { it.onParkingChanged() }
    }

    fun clearParking() {
        settings.parkLat = Double.NaN
        settings.parkLon = Double.NaN
        emit { it.onParkingChanged() }
    }

    // ---------- Altitude ----------

    /**
     * Altitude du terrain (modèle numérique Open-Meteo, gratuit, sans clé) : plus juste que
     * l'altitude GPS brute, décalée d'environ 50 m en France. Rafraîchie tous les 150 m.
     */
    private fun maybeUpdateAltitude(loc: Location) {
        val prev = altitudeAt
        if (altitudeLoading) return
        if (prev != null && prev.distanceTo(loc) < 150 && System.currentTimeMillis() - altitudeTime < 10 * 60_000) return
        altitudeLoading = true
        altitudeAt = loc
        altitudeTime = System.currentTimeMillis()
        io.execute {
            val meters = try {
                val url = String.format(java.util.Locale.US, "https://api.open-meteo.com/v1/elevation?latitude=%.5f&longitude=%.5f", loc.latitude, loc.longitude)
                org.json.JSONObject(Net.request(url, timeoutMs = 8000)).getJSONArray("elevation").getDouble(0).let { Math.round(it).toInt() }
            } catch (e: Exception) {
                // Hors ligne : altitude GPS au-dessus du niveau de la mer si le téléphone la fournit
                if (android.os.Build.VERSION.SDK_INT >= 34 && loc.hasMslAltitude()) Math.round(loc.mslAltitudeMeters).toInt() else null
            }
            main.post {
                altitudeLoading = false
                if (meters == null) { altitudeAt = null; return@post }
                if (meters != altitude) {
                    altitude = meters
                    emit { it.onAltitude(meters) }
                }
            }
        }
    }

    // ---------- Ville ----------

    /**
     * Commune actuelle : géocodeur Android (sans clé), repli Photon (OpenStreetMap).
     * Rafraîchie tous les 400 m, ou dès 150 m si 30 s ont passé (entrée de ville plus vite vue).
     */
    private fun maybeUpdateCity(loc: Location) {
        if (cityLoading) return
        val prev = cityAt
        val now = System.currentTimeMillis()
        if (prev != null) {
            val moved = prev.distanceTo(loc)
            if (moved < 150 || (moved < 400 && now - cityTime < 30_000)) return
        }
        cityLoading = true
        cityAt = loc
        cityTime = now
        io.execute {
            val name = try { cityFromGeocoder(loc.latitude, loc.longitude) } catch (e: Exception) { null }
                ?: try { cityFromPhoton(loc.latitude, loc.longitude) } catch (e: Exception) { null }
            main.post {
                cityLoading = false
                if (name == null) { cityAt = null; return@post }
                if (name != city) {
                    city = name
                    emit { it.onCity(name) }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun cityFromGeocoder(lat: Double, lon: Double): String? {
        if (!android.location.Geocoder.isPresent()) return null
        val list = android.location.Geocoder(app, java.util.Locale.FRANCE).getFromLocation(lat, lon, 1)
        val a = list?.firstOrNull() ?: return null
        return (a.locality ?: a.subLocality)?.trim()?.ifBlank { null }
    }

    private fun cityFromPhoton(lat: Double, lon: Double): String? {
        val url = String.format(java.util.Locale.US, "https://photon.komoot.io/reverse?lat=%.5f&lon=%.5f&lang=fr&limit=1", lat, lon)
        val props = org.json.JSONObject(Net.request(url, timeoutMs = 8000)).optJSONArray("features")
            ?.optJSONObject(0)?.optJSONObject("properties") ?: return null
        return listOf("city", "town", "village", "municipality", "county")
            .firstNotNullOfOrNull { props.optString(it).trim().ifBlank { null } }
    }

    // ---------- Voix ----------

    fun say(text: String, kind: Voice.Kind = Voice.Kind.GUIDANCE) = Voice.say(text, kind)

    /** Prochaine aire changée (fil principal). */
    fun restAreaChanged(text: String?) = emit { it.onRestArea(text) }

    /** Petit message à l'écran (téléphone et Android Auto). */
    fun message(text: String) = main.post { emit { it.onMessage(text) } }

    /** Alertes placées sur l'itinéraire entre from et to mètres devant la position. */
    fun routeAlertsAhead(loc: Location, from: Double, to: Double): List<Pair<Alert, Double>> {
        val r = route ?: return emptyList()
        val along = r.project(loc.latitude, loc.longitude, segmentHint).along
        return routeAlerts.map { (a, at) -> a to (at - along) }.filter { it.second in from..to }
    }

    /** Ouvre l'appli sur le téléphone. */
    fun launchIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}
