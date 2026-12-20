package fr.maxence.gpsperso

import org.json.JSONObject
import java.util.Locale

/**
 * Itinéraires tenant compte du trafic, façon Waze / Google Maps.
 *
 * Valhalla (OSM) ne connaît ni les bouchons ni les vitesses réellement pratiquées : il croit qu'on
 * roule à la limitation sur les nationales et dans les traversées de villages, et propose souvent un
 * trajet plus court mais bien plus lent. TomTom et HERE calculent eux le trajet le plus rapide avec
 * les vitesses mesurées et le trafic du moment. On leur demande donc le tracé (meilleur trajet +
 * alternatives), puis on fait suivre ce tracé à Valhalla grâce à des points de passage « through » :
 * on garde ainsi les consignes, voies et panneaux de Valhalla, mais sur le chemin choisi par le trafic.
 */
object TrafficRoute {
    /** Tracé proposé par un service trafic : durée avec trafic et retard dû aux bouchons (secondes). */
    class Shape(val points: List<DoubleArray>, val travelTime: Double, val delay: Double, val length: Double, val source: String)

    /** Valhalla accepte au plus ~20 points : départ, arrivée et 16 points de passage maximum. */
    private const val MAX_THROUGH = 16
    private const val MIN_SPACING_M = 12_000.0

    /** Tracés TomTom (clé) sinon HERE (clé), au plus 1 + [alternatives]. Liste vide si aucune clé. */
    fun shapes(settings: Settings, fromLat: Double, fromLon: Double, toLat: Double, toLon: Double,
               heading: Float?, alternatives: Int): List<Shape> {
        if (settings.hasTomTom) try {
            return tomtom(settings.tomtomKey, fromLat, fromLon, toLat, toLon, heading, alternatives, settings.avoidTolls, settings.avoidHighways)
        } catch (e: Exception) { /* on tente HERE */ }
        if (settings.hasHere) try {
            return here(settings.hereKey, fromLat, fromLon, toLat, toLon, heading, alternatives, settings.avoidTolls, settings.avoidHighways)
        } catch (e: Exception) { }
        return emptyList()
    }

    fun tomtom(key: String, fromLat: Double, fromLon: Double, toLat: Double, toLon: Double, heading: Float?,
               alternatives: Int, avoidTolls: Boolean, avoidHighways: Boolean): List<Shape> {
        val sb = StringBuilder(String.format(Locale.US,
            "https://api.tomtom.com/routing/1/calculateRoute/%.6f,%.6f:%.6f,%.6f/json", fromLat, fromLon, toLat, toLon))
        sb.append("?key=").append(Net.enc(key))
        sb.append("&traffic=true&travelMode=car&routeType=fastest&routeRepresentation=polyline&computeTravelTimeFor=none")
        if (alternatives > 0) sb.append("&maxAlternatives=").append(alternatives)
        if (heading != null) sb.append("&vehicleHeading=").append(((heading.toInt() % 360) + 360) % 360)
        if (avoidTolls) sb.append("&avoid=tollRoads")
        if (avoidHighways) sb.append("&avoid=motorways")
        val routes = JSONObject(Net.request(sb.toString(), timeoutMs = 10_000)).optJSONArray("routes") ?: return emptyList()
        val list = ArrayList<Shape>()
        for (i in 0 until routes.length()) {
            val r = routes.getJSONObject(i)
            val summary = r.optJSONObject("summary") ?: continue
            val pts = ArrayList<DoubleArray>()
            val legs = r.optJSONArray("legs") ?: continue
            for (l in 0 until legs.length()) {
                val p = legs.getJSONObject(l).optJSONArray("points") ?: continue
                for (k in 0 until p.length()) {
                    val o = p.getJSONObject(k)
                    pts += doubleArrayOf(o.getDouble("latitude"), o.getDouble("longitude"))
                }
            }
            if (pts.size < 2) continue
            list += Shape(pts, summary.getDouble("travelTimeInSeconds"), summary.optDouble("trafficDelayInSeconds", 0.0),
                summary.optDouble("lengthInMeters", 0.0), "TomTom")
        }
        return list
    }

    fun here(key: String, fromLat: Double, fromLon: Double, toLat: Double, toLon: Double, heading: Float?,
             alternatives: Int, avoidTolls: Boolean, avoidHighways: Boolean): List<Shape> {
        val sb = StringBuilder("https://router.hereapi.com/v8/routes?transportMode=car&routingMode=fast")
        sb.append(String.format(Locale.US, "&origin=%.6f,%.6f", fromLat, fromLon))
        if (heading != null) sb.append(";course=").append(((heading.toInt() % 360) + 360) % 360)
        sb.append(String.format(Locale.US, "&destination=%.6f,%.6f", toLat, toLon))
        if (alternatives > 0) sb.append("&alternatives=").append(alternatives)
        val avoid = listOfNotNull(if (avoidTolls) "tollRoad" else null, if (avoidHighways) "controlledAccessHighway" else null)
        if (avoid.isNotEmpty()) sb.append("&avoid[features]=").append(avoid.joinToString(","))
        sb.append("&return=polyline,summary&apiKey=").append(Net.enc(key))
        val routes = JSONObject(Net.request(sb.toString(), timeoutMs = 10_000)).optJSONArray("routes") ?: return emptyList()
        val list = ArrayList<Shape>()
        for (i in 0 until routes.length()) {
            val sections = routes.getJSONObject(i).optJSONArray("sections") ?: continue
            val pts = ArrayList<DoubleArray>()
            var time = 0.0; var base = 0.0; var length = 0.0
            for (s in 0 until sections.length()) {
                val sec = sections.getJSONObject(s)
                val p = Here.decodeFlexiblePolyline(sec.getString("polyline"))
                if (pts.isEmpty()) pts.addAll(p) else pts.addAll(p.drop(1))
                sec.optJSONObject("summary")?.let {
                    time += it.optDouble("duration", 0.0)
                    base += it.optDouble("baseDuration", it.optDouble("duration", 0.0))
                    length += it.optDouble("length", 0.0)
                }
            }
            if (pts.size < 2) continue
            list += Shape(pts, time, (time - base).coerceAtLeast(0.0), length, "HERE")
        }
        return list
    }

    /**
     * Points de passage régulièrement espacés sur le tracé, avec le cap de la route.
     * On les place sur des portions bien droites (pas dans un échangeur ni un rond-point),
     * pour que Valhalla les accroche à la bonne chaussée, sans bretelle ni route parallèle.
     */
    fun throughPoints(shape: Shape): List<Net.Through> {
        val line = Route(shape.points, emptyList(), shape.travelTime)
        val total = line.totalDistance
        if (total < 8_000) return emptyList()
        val spacing = maxOf(MIN_SPACING_M, total / (MAX_THROUGH + 1))
        val list = ArrayList<Net.Through>()
        var target = spacing
        var i = 0
        while (target < total - 3_000 && list.size < MAX_THROUGH) {
            while (i < line.points.size - 1 && line.cumulative[i] < target) i++
            // Cherche, dans les 3 km suivants, un point où la route est droite sur ±250 m.
            var j = i
            var found = -1
            while (j < line.points.size - 1 && line.cumulative[j] < target + 3_000) {
                if (straightAround(line, j)) { found = j; break }
                j++
            }
            if (found >= 0) {
                val p = line.points[found]
                list += Net.Through(p[0], p[1], line.bearingAt(found), radius = 15, tolerance = 35)
                i = found
                target = line.cumulative[found] + spacing
            } else {
                target += spacing / 2
            }
        }
        return list
    }

    private fun straightAround(line: Route, i: Int): Boolean {
        val c = line.cumulative
        var a = i
        while (a > 0 && c[i] - c[a] < 250) a--
        var b = i
        while (b < line.points.size - 1 && c[b] - c[i] < 250) b++
        if (c[i] - c[a] < 150 || c[b] - c[i] < 150) return false
        val h = line.bearingAt(i)
        if (c[i + 1] - c[i] < 1) return false
        // Les points en double (segment de longueur nulle) n'ont pas de cap : on les saute.
        for (k in a until b) if (c[k + 1] - c[k] >= 1 && Geo.angleDiff(line.bearingAt(k), h) > 12) return false
        return true
    }

    /** Proportion du trajet [b] qui longe le trajet [a] (à 150 m près). */
    fun overlap(a: Route, b: Route): Double {
        val n = 20
        var near = 0
        for (k in 1..n) {
            val p = b.placeAt(b.totalDistance * k / (n + 1))
            if (a.project(p.lat, p.lon).offRoute < 150) near++
        }
        return near.toDouble() / n
    }
}
