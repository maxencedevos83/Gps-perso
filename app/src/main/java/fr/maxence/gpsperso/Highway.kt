package fr.maxence.gpsperso

import android.location.Location

/**
 * « Info trafic » façon radio d'autoroute (107.7) : sur autoroute, un point trafic parlé sur les
 * kilomètres à venir (accidents, bouchons, fermetures, dangers), à l'entrée sur l'autoroute, toutes
 * les 20 minutes, et dès qu'un nouvel événement apparaît devant. Sources : Bison Futé (gratuit, sans
 * clé), plus TomTom/HERE si une clé est saisie, plus les signalements perso.
 */
object Highway {
    private const val AHEAD_METERS = 60_000.0
    private const val NEW_ITEM_METERS = 40_000.0
    private const val MIN_AHEAD_METERS = 2_500.0
    private const val BULLETIN_EVERY_MS = 20 * 60_000L
    /** On ne quitte « l'autoroute » qu'après ce délai sans indice (péage, aire, bouchon...). */
    private const val LEAVE_AFTER_MS = 90_000L

    /** Vrai tant que l'on roule sur autoroute (avec un peu d'inertie). */
    var onMotorway = false; private set
    private var lastMotorwayEvidence = 0L
    private var fastSince = 0L
    private var lastBulletinAt = 0L
    private var lastCheckAt = 0L
    private var lastRegionCheck = 0L
    private val seen = HashSet<String>()

    private val TYPES = setOf(AlertType.ACCIDENT, AlertType.BOUCHON, AlertType.ROUTE_FERMEE, AlertType.DANGER, AlertType.TRAVAUX)
    private val ROAD = Regex("\\b([AN]) ?(\\d{1,3})\\b")
    private val URGENT = setOf(AlertType.ACCIDENT, AlertType.BOUCHON, AlertType.ROUTE_FERMEE, AlertType.DANGER)

    /** Appelé à chaque position (fil principal). */
    fun update(loc: Location) {
        val now = System.currentTimeMillis()
        val evidence = motorwayNow(loc, now)
        if (evidence) lastMotorwayEvidence = now
        val was = onMotorway
        onMotorway = evidence || (was && now - lastMotorwayEvidence < LEAVE_AFTER_MS)
        if (onMotorway != was) {
            Radio.onMotorwayChanged(onMotorway)
            if (onMotorway) {
                if (Nav.settings.highwayInfo && now - lastBulletinAt > 10 * 60_000) bulletin(loc, manual = false, entering = true)
            }
        }
        if (onMotorway && now - lastRegionCheck > 120_000) {
            lastRegionCheck = now
            Radio.maybeSwitchRegion()
        }
        if (!onMotorway || !Nav.settings.highwayInfo) return
        if (now - lastBulletinAt > BULLETIN_EVERY_MS) {
            bulletin(loc, manual = false, entering = false)
        } else if (now - lastCheckAt > 30_000) {
            lastCheckAt = now
            // Nouvel événement sérieux devant : annoncé tout de suite
            val fresh = ahead(loc).filter { (a, d) -> a.type in URGENT && d <= NEW_ITEM_METERS && a.id !in seen }
            if (fresh.isNotEmpty()) {
                fresh.forEach { seen.add(it.first.id) }
                val text = "Nouvelle info trafic : " + fresh.take(2).joinToString(". Et ") { (a, d) -> phrase(a, d) }
                Nav.say(text, Voice.Kind.ALERT)
                Nav.message("🛣️ " + text)
            }
        }
    }

    /**
     * Sur autoroute ? Pendant le guidage : la route en cours d'après l'itinéraire (A7, A9...).
     * Hors guidage : limitation à 110/130, ou plus de 100 km/h pendant une minute.
     */
    private fun motorwayNow(loc: Location, now: Long): Boolean {
        val r = Nav.route
        if (Nav.navigating && r != null) {
            val along = r.project(loc.latitude, loc.longitude, Nav.segmentHint).along
            val i = r.maneuvers.indexOfLast { r.cumulative[it.beginIndex] <= along + 3 }
            val streets = r.maneuvers.getOrNull(i)?.toStreets.orEmpty().ifEmpty { r.maneuvers.getOrNull(i + 1)?.fromStreets.orEmpty() }
            if (streets.isNotEmpty()) return streets.any { Maneuver.MOTORWAY.matches(it) }
        }
        val kmh = if (loc.hasSpeed()) loc.speed * 3.6 else 0.0
        if (kmh > 100) { if (fastSince == 0L) fastSince = now } else if (kmh < 70) fastSince = 0
        val limit = Nav.speedLimit
        return (limit != null && limit >= 110 && kmh > 50) || (fastSince != 0L && now - fastSince > 60_000)
    }

    /** Point trafic à la demande (bouton) ou automatique. */
    fun bulletin(loc: Location? = Nav.lastLocation, manual: Boolean, entering: Boolean = false) {
        lastBulletinAt = System.currentTimeMillis()
        lastCheckAt = lastBulletinAt
        val here = loc ?: run {
            if (manual) Nav.message("Position GPS pas encore connue")
            return
        }
        val items = ahead(here)
            // Les travaux sont souvent permanents : seulement s'ils sont assez proches
            .filter { (a, d) -> a.type != AlertType.TRAVAUX || d < 20_000 }
            .take(3)
        items.forEach { seen.add(it.first.id) }
        val km = (AHEAD_METERS / 1000).toInt()
        val text = when {
            items.isNotEmpty() -> "Info trafic : " + items.joinToString(". Puis ") { (a, d) -> phrase(a, d) }
            manual || entering -> "Info trafic : rien à signaler sur les $km prochains kilomètres"
            else -> return
        } + (RestAreas.spoken()?.let { ". $it" } ?: "")
        Nav.say(text, Voice.Kind.ALERT)
        Nav.message("🛣️ $text")
    }

    /** Événements devant soi, du plus proche au plus lointain, avec leur distance (m). */
    fun ahead(loc: Location): List<Pair<Alert, Double>> {
        val r = Nav.route
        val list = if (Nav.navigating && r != null) {
            Nav.routeAlertsAhead(loc, MIN_AHEAD_METERS, AHEAD_METERS)
        } else {
            freeDriveAhead(loc)
        }
        return list.filter { (a, _) -> a.type in TYPES && !Nav.isDangerZone(a) && a.source != "osm" && a.source != "lufop" }
            .sortedBy { it.second }
    }

    /**
     * Sans itinéraire : on ne connaît pas la route à venir. On garde les événements dans un cône de
     * ±25° autour du cap, à moins de 30 km, dans notre sens de circulation (approximatif).
     */
    private fun freeDriveAhead(loc: Location): List<Pair<Alert, Double>> {
        val heading = Nav.movingHeading(loc) ?: return emptyList()
        val dLat = 0.3
        val dLon = 0.45
        return Nav.allAlerts().asSequence()
            .filter { it.type in TYPES && Math.abs(it.lat - loc.latitude) < dLat && Math.abs(it.lon - loc.longitude) < dLon }
            .map { it to Geo.distance(loc.latitude, loc.longitude, it.lat, it.lon) }
            .filter { (a, d) ->
                d in MIN_AHEAD_METERS..30_000.0 &&
                    Geo.angleDiff(heading, Geo.bearing(loc.latitude, loc.longitude, a.lat, a.lon)) < 25 &&
                    (a.heading == null || Geo.angleDiff(a.heading, heading) < 75)
            }
            .toList()
    }

    /** « Accident sur l'A7 à hauteur de Vienne dans 34 kilomètres ». */
    fun phrase(a: Alert, distance: Double): String {
        val first = a.description?.lineSequence()?.firstOrNull().orEmpty()
        val parts = first.split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
        val label = when (a.source) {
            "bisonfute", "here" -> parts.firstOrNull() ?: a.type.spoken
            else -> a.type.spoken
        }
        val length = if (a.type == AlertType.BOUCHON && a.detail != null) " de ${a.detail!!.replace("km", "kilomètres")}" else ""
        var where = ""
        if (a.source == "bisonfute") {
            val rest = parts.drop(1)
            rest.firstNotNullOfOrNull { ROAD.find(it) }?.let { m ->
                val ref = m.groupValues[1] + m.groupValues[2]
                where += if (ref.startsWith("A")) " sur l'$ref" else " sur la $ref"
            }
            rest.lastOrNull { ROAD.find(it) == null }?.let { town -> where += " à hauteur de $town" }
        }
        val delay = a.description?.let { Regex("\\+(\\d+) min").find(it)?.groupValues?.get(1) }?.let { ", $it minutes de retard" } ?: ""
        return "$label$length$where dans ${Geo.spokenDistance(distance)}$delay"
    }

    /** Texte du point trafic à afficher (liste), sans le dire. */
    fun lines(loc: Location?): List<String> {
        val here = loc ?: return emptyList()
        return ahead(here).take(6).map { (a, d) -> "${Geo.formatDistance(d)} · " + phrase(a, d).substringBeforeLast(" dans ") }
    }
}
