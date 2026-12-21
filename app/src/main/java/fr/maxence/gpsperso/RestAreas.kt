package fr.maxence.gpsperso

import android.location.Location
import android.os.Handler
import android.os.Looper

/**
 * Aires d'autoroute (OpenStreetMap : highway=rest_area et highway=services). Sur autoroute, un
 * bandeau bleu « 🅿️ Aire de Montélimar Est · 12 km » s'affiche sous le bandeau de direction
 * (téléphone et Android Auto), et le point trafic parlé se termine par la distance de la prochaine aire.
 *
 * Pendant le guidage, les aires sont placées sur le tracé (dans notre sens de circulation : celles
 * de la chaussée d'en face, sur la gauche, sont écartées). Sans itinéraire, on prend l'aire la plus
 * proche droit devant (cap), à vol d'oiseau.
 */
object RestAreas {
    class Area(val id: String, val name: String?, val lat: Double, val lon: Double, val services: Boolean) {
        val icon: String get() = if (services) "⛽" else "🅿️"
        /** « Aire de Montélimar Est », ou « Aire de service » / « Aire de repos » sans nom. */
        val title: String get() = name?.let { n -> if (n.lowercase().startsWith("aire")) n else "Aire de $n" }
            ?: if (services) "Aire de service" else "Aire de repos"
    }

    /** Distance maximale affichée (m). */
    private const val MAX_AHEAD = 80_000.0
    /** Une aire de l'autre chaussée est à plus de ~30 m sur la gauche du tracé. */
    private const val OTHER_SIDE = 30.0
    private const val RETRY_MS = 2 * 60_000L

    private val io = Bg.pool("aires")
    private val main = Handler(Looper.getMainLooper())

    /** Aires chargées et le rectangle couvert (sud, ouest, nord, est). */
    @Volatile private var areas: List<Area> = emptyList()
    @Volatile private var box: DoubleArray? = null
    @Volatile private var loading = false
    @Volatile private var failedAt = 0L

    /** Aires placées sur l'itinéraire [placedFor] : (aire, distance depuis le départ). */
    private var placed: List<Pair<Area, Double>> = emptyList()
    private var placedFor: Route? = null
    private var placedFrom: List<Area>? = null

    /** Prochaine aire devant et sa distance (m), ou null. */
    var next: Pair<Area, Double>? = null; private set
    /** Texte du bandeau (« 🅿️ Aire de Montélimar Est · 12 km »), null si rien à montrer. */
    var text: String? = null; private set

    /** Appelé à chaque position (fil principal), après [Highway.update]. */
    fun update(loc: Location) {
        val r = Nav.route?.takeIf { Nav.navigating }
        // Petites requêtes autour de soi (~90 km), renouvelées en roulant : une seule grosse requête
        // sur tout un long trajet échouait souvent (serveurs Overpass saturés, délai dépassé).
        if (Highway.onMotorway || r != null) ensureLoaded(aroundBox(loc, 0.35), aroundBox(loc, 0.8))
        next = if (!Highway.onMotorway) null else if (r != null) aheadOnRoute(r, loc) else aheadFree(loc)
        val t = next?.let { (a, d) -> "${a.icon}  ${a.title} · ${Geo.formatDistance(d)}" }
        if (t != text) {
            text = t
            Nav.restAreaChanged(t)
        }
    }

    /** Phrase pour le point trafic : « Prochaine aire dans 12 kilomètres ». */
    fun spoken(): String? = next?.let { (_, d) -> "Prochaine aire dans ${Geo.spokenDistance(d)}" }

    private fun aheadOnRoute(r: Route, loc: Location): Pair<Area, Double>? {
        val all = areas
        if (placedFor !== r || placedFrom !== all) {
            placedFor = r
            placedFrom = all
            placed = all.mapNotNull { a ->
                val p = r.projectNear(a.lat, a.lon, 350.0) { _, side -> side >= -OTHER_SIDE } ?: return@mapNotNull null
                a to p.along
            }.sortedBy { it.second }
        }
        val along = r.project(loc.latitude, loc.longitude, Nav.segmentHint).along
        val exit = motorwayEnd(r, along)
        return placed.firstOrNull { it.second - along > 150 && it.second < exit }
            ?.let { (a, at) -> a to (at - along) }
            ?.takeIf { it.second <= MAX_AHEAD }
    }

    /**
     * Point du trajet (m depuis le départ) où l'on quitte l'autoroute : début de la première
     * manœuvre à venir qui mène sur une route qui n'est pas une autoroute. Les aires au-delà
     * (routes nationales...) ne sont pas annoncées.
     */
    private fun motorwayEnd(r: Route, along: Double): Double {
        for (m in r.maneuvers) {
            val at = r.cumulative[m.beginIndex]
            if (at <= along) continue
            if (m.toStreets.isNotEmpty() && m.toStreets.none { isMotorway(it) }) return at
        }
        return Double.MAX_VALUE
    }

    private fun isMotorway(street: String) = Maneuver.MOTORWAY.matches(street) ||
        street.contains("autoroute", ignoreCase = true) || Regex("^E ?\\d+.*").matches(street)

    private fun aheadFree(loc: Location): Pair<Area, Double>? {
        val heading = Nav.movingHeading(loc) ?: return next
        val rad = Math.toRadians(heading)
        // Ligne droite devant soi (1 km) pour savoir de quel côté est l'aire
        val a = doubleArrayOf(loc.latitude, loc.longitude)
        val b = doubleArrayOf(
            loc.latitude + Math.cos(rad) * 0.009,
            loc.longitude + Math.sin(rad) * 0.009 / Math.cos(Math.toRadians(loc.latitude)),
        )
        return areas.asSequence()
            .map { it to Geo.distance(loc.latitude, loc.longitude, it.lat, it.lon) }
            .filter { (ar, d) ->
                d in 300.0..50_000.0 &&
                    Geo.angleDiff(heading, Geo.bearing(loc.latitude, loc.longitude, ar.lat, ar.lon)) < 20 &&
                    Geo.sideOffset(ar.lat, ar.lon, a, b) >= -(OTHER_SIDE + d * 0.03)
            }
            .minByOrNull { it.second }
    }

    /** Rectangle autour de la position : d = 0,45 ≈ 50 km. */
    private fun aroundBox(loc: Location, d: Double): DoubleArray {
        return doubleArrayOf(loc.latitude - d, loc.longitude - d * 1.5, loc.latitude + d, loc.longitude + d * 1.5)
    }

    /** Si [need] n'est pas couvert, charge les aires de [want] (une requête à la fois). */
    private fun ensureLoaded(need: DoubleArray, want: DoubleArray) {
        val have = box
        if (have != null && need[0] >= have[0] && need[1] >= have[1] && need[2] <= have[2] && need[3] <= have[3]) return
        if (loading || System.currentTimeMillis() - failedAt < RETRY_MS) return
        if (want[2] - want[0] > 12 || want[3] - want[1] > 16) return
        loading = true
        io.execute {
            try {
                val found = load(want[0], want[1], want[2], want[3])
                main.post { areas = found; box = want }
            } catch (e: Exception) {
                failedAt = System.currentTimeMillis()
            } finally {
                main.post { loading = false }
            }
        }
    }

    private fun load(south: Double, west: Double, north: Double, east: Double): List<Area> {
        val query = "[out:json][timeout:60];nwr[\"highway\"~\"^(rest_area|services)$\"]($south,$west,$north,$east);out center;"
        val elements = Net.overpass(query).getJSONArray("elements")
        return (0 until elements.length()).mapNotNull { i ->
            val e = elements.getJSONObject(i)
            val (lat, lon) = if (e.has("lat")) e.getDouble("lat") to e.getDouble("lon")
                else e.optJSONObject("center")?.let { it.getDouble("lat") to it.getDouble("lon") } ?: return@mapNotNull null
            val tags = e.optJSONObject("tags")
            Area(
                id = "${e.optString("type")}-${e.getLong("id")}",
                name = tags?.optString("name")?.takeIf { it.isNotBlank() },
                lat = lat, lon = lon,
                services = tags?.optString("highway") == "services",
            )
        }
    }
}
