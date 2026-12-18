package fr.maxence.gpsperso

import android.location.Location
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Vitesse maximale de la route actuelle, d'après OpenStreetMap (tag maxspeed).
 * On charge d'un coup les routes à 1 km autour, puis on retrouve localement celle où l'on roule.
 */
object SpeedLimit {

    private class Way(val points: List<DoubleArray>, val limit: Int?, val forward: Int?, val backward: Int?, val oneway: Boolean, val road: Road)

    private val io = Bg.pool("limits")
    private val traceIo = Bg.pool("trace")
    @Volatile private var ways: List<Way> = emptyList()
    private var center: Location? = null
    private var loading = false
    private var lastFailAt = 0L
    /** Dernière limite trouvée : gardée quelques secondes pour éviter le clignotement. */
    private var last: Int? = null
    private var lastFoundAt = 0L

    private const val RADIUS = 1500
    private const val RELOAD_DISTANCE = 900f

    // Recalage Valhalla (source principale, rapide)
    private val trail = ArrayList<DoubleArray>()
    private var trailLast: Location? = null
    private var traceLoading = false
    private var traceAt = 0L
    private var traceFrom: Location? = null
    @Volatile private var traceLimit: Int? = null
    @Volatile private var traceRoad: Road? = null
    @Volatile private var traceOk = false
    @Volatile private var traceResultAt = 0L

    // Limitations HERE le long du trajet en cours (source prioritaire quand une clé HERE est saisie)
    @Volatile private var herePoints: List<DoubleArray> = emptyList()
    @Volatile private var hereLimits: IntArray = IntArray(0)
    private var hereHint = 0
    private var hereFullScanAt = 0L

    fun setRouteLimits(points: List<DoubleArray>, limits: IntArray) {
        herePoints = points
        hereLimits = limits
        hereHint = 0
    }

    fun clearRouteLimits() = setRouteLimits(emptyList(), IntArray(0))

    val hasRouteLimits: Boolean get() = herePoints.size >= 2

    /** Limite HERE du tronçon où l'on roule (moins de 30 m du tracé), ou null. */
    private fun matchHere(loc: Location): Int? {
        val pts = herePoints
        val lim = hereLimits
        if (pts.size < 2 || lim.size != pts.size) return null
        fun search(from: Int, to: Int): Int {
            var best = -1
            var bestDist = 30.0
            for (i in from until to) {
                val (_, d) = Geo.projectOnSegment(loc.latitude, loc.longitude, pts[i], pts[i + 1])
                if (d < bestDist) { bestDist = d; best = i }
            }
            return best
        }
        // D'abord autour du dernier tronçon reconnu, puis tout le trajet
        var i = search(maxOf(0, hereHint - 20), minOf(pts.size - 1, hereHint + 400))
        if (i < 0 && System.currentTimeMillis() - hereFullScanAt > 5_000) {
            hereFullScanAt = System.currentTimeMillis()
            i = search(0, pts.size - 1)
        }
        if (i < 0) return null
        hereHint = i
        return lim[i].takeIf { it > 0 }
    }

    /** Route où l'on roule (type + numéro), mise à jour par update ; null si inconnue. */
    var road: Road? = null
        private set
    private var roadFoundAt = 0L

    private fun updateRoad(loc: Location) {
        val now = System.currentTimeMillis()
        val found = (if (traceOk && now - traceResultAt < 25_000) traceRoad else null) ?: matchWay(loc)?.road
        if (found != null) {
            road = found
            roadFoundAt = now
        } else if (now - roadFoundAt > 8000) {
            road = null
        }
    }

    /** Limite en km/h pour la position donnée, ou null si inconnue. Appelé sur le fil principal. */
    fun update(loc: Location): Int? {
        // Le type de route vient du recalage Valhalla ou d'OpenStreetMap, même avec les limites HERE
        maybeTrace(loc)
        maybeLoad(loc)
        updateRoad(loc)
        val here = matchHere(loc)
        if (here != null) {
            last = here
            lastFoundAt = System.currentTimeMillis()
            return here
        }
        val now0 = System.currentTimeMillis()
        val found = if (traceOk && now0 - traceResultAt < 25_000) traceLimit ?: match(loc) else match(loc)
        val now = System.currentTimeMillis()
        if (found != null) {
            last = found
            lastFoundAt = now
        } else if (now - lastFoundAt > 4000) {
            last = null
        }
        return last
    }

    private fun maybeTrace(loc: Location) {
        val prev = trailLast
        val precise = !loc.hasAccuracy() || loc.accuracy <= 50
        if (precise && (prev == null || prev.distanceTo(loc) >= 15)) {
            trail += doubleArrayOf(loc.latitude, loc.longitude)
            trailLast = loc
            while (trail.size > 8) trail.removeAt(0)
        }
        if (traceLoading || trail.size < 2) return
        val now = System.currentTimeMillis()
        if (now - traceAt < 3_000) return
        val from = traceFrom
        if (from != null && from.distanceTo(loc) < 25 && now - traceAt < 60_000) return
        traceLoading = true
        traceAt = now
        traceFrom = loc
        val points = trail.toList()
        traceIo.execute {
            try {
                val m = Net.matchedSpeedLimit(points)
                traceLimit = m?.limit
                traceRoad = m?.road
                traceOk = true
                traceResultAt = System.currentTimeMillis()
            } catch (e: Exception) {
                traceOk = false
            } finally {
                traceLoading = false
            }
        }
    }

    private fun maybeLoad(loc: Location) {
        val c = center
        if (loading) return
        if (c != null && c.distanceTo(loc) < RELOAD_DISTANCE) return
        if (System.currentTimeMillis() - lastFailAt < 60_000) return
        loading = true
        val lat = loc.latitude
        val lon = loc.longitude
        io.execute {
            try {
                // Seulement les routes qui ont une limitation (réponse 6 fois plus légère)
                val q = "[out:json][timeout:25];way(around:$RADIUS,$lat,$lon)[highway~\"^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|road)(_link)?$\"][~\"^(maxspeed|maxspeed:forward|maxspeed:backward|zone:maxspeed)$\"~\".\"];out tags geom qt;"
                val json = Net.overpassQuick(q, timeoutMs = 25_000)
                ways = parse(json)
                center = Location("osm").apply { latitude = lat; longitude = lon }
            } catch (e: Exception) {
                lastFailAt = System.currentTimeMillis()
            } finally {
                loading = false
            }
        }
    }

    private fun parse(json: JSONObject): List<Way> {
        val elements = json.optJSONArray("elements") ?: return emptyList()
        val result = ArrayList<Way>()
        for (i in 0 until elements.length()) {
            val e = elements.getJSONObject(i)
            val tags = e.optJSONObject("tags") ?: continue
            val geom = e.optJSONArray("geometry") ?: continue
            val pts = (0 until geom.length()).map { geom.getJSONObject(it).let { g -> doubleArrayOf(g.getDouble("lat"), g.getDouble("lon")) } }
            if (pts.size < 2) continue
            val highway = tags.optString("highway")
            val limit = parseSpeed(tags.optString("maxspeed"))
                ?: parseSpeed(tags.optString("zone:maxspeed"))
                ?: parseSpeed(tags.optString("source:maxspeed"))
                ?: when (highway) {
                    "motorway" -> 130 // autoroute française sans tag explicite
                    "living_street" -> 20
                    else -> null
                }
            val oneway = tags.optString("oneway") == "yes" || highway == "motorway" || tags.optString("junction") == "roundabout"
            val road = Road.classify(highway, tags.optString("ref").ifBlank { tags.optString("int_ref") }, limit, tags.optString("motorroad") == "yes")
            result += Way(pts, limit, parseSpeed(tags.optString("maxspeed:forward")), parseSpeed(tags.optString("maxspeed:backward")), oneway, road)
        }
        return result
    }

    /** "50", "50 mph", "FR:urban", "FR:zone30"... */
    private fun parseSpeed(v: String): Int? {
        if (v.isBlank()) return null
        v.trim().toIntOrNull()?.let { return it }
        Regex("^(\\d+)\\s*mph$").find(v.trim())?.let { return (it.groupValues[1].toInt() * 1.609).toInt() }
        val t = v.lowercase()
        return when {
            "zone30" in t || "zone:30" in t -> 30
            "zone20" in t -> 20
            "urban" in t -> 50
            "rural" in t -> 80
            "motorway" in t -> 130
            "trunk" in t -> 110
            "walk" in t || "living_street" in t -> 20
            else -> Regex("(\\d+)").find(t)?.value?.toIntOrNull()
        }
    }

    /** Limitation de la route la plus proche (moins de 30 m) dans le sens de la marche. */
    private fun match(loc: Location): Int? {
        val w = best(loc) ?: return null
        return (if (w.second) w.first.forward else w.first.backward) ?: w.first.limit
    }

    private fun matchWay(loc: Location): Way? = best(loc)?.first

    /** Route la plus proche (moins de 30 m) dans le sens de la marche, et si on la suit dans son sens. */
    private fun best(loc: Location): Pair<Way, Boolean>? {
        val list = ways
        if (list.isEmpty()) return null
        val heading = if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 2) loc.bearing.toDouble() else null
        var best: Way? = null
        var bestScore = Double.MAX_VALUE
        var bestForward = true
        for (w in list) {
            for (i in 0 until w.points.size - 1) {
                val a = w.points[i]
                val b = w.points[i + 1]
                // Filtre rapide : segment loin de la position
                if (Math.abs(a[0] - loc.latitude) > 0.01 && Math.abs(b[0] - loc.latitude) > 0.01) continue
                val (_, dist) = Geo.projectOnSegment(loc.latitude, loc.longitude, a, b)
                if (dist > 30) continue
                var score = dist
                var forward = true
                if (heading != null) {
                    val segBearing = Geo.bearing(a[0], a[1], b[0], b[1])
                    val diffFwd = Geo.angleDiff(heading, segBearing)
                    val diffBack = Geo.angleDiff(heading, (segBearing + 180) % 360)
                    forward = diffFwd <= diffBack
                    val diff = if (w.oneway) diffFwd else minOf(diffFwd, diffBack)
                    if (diff > 60) continue
                    score += diff / 3
                }
                if (score < bestScore) {
                    bestScore = score
                    best = w
                    bestForward = forward
                }
            }
        }
        val w = best ?: return null
        return w to bestForward
    }
}
