package fr.maxence.gpsperso

import org.json.JSONObject
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Recherche d'adresses et de lieux, en interrogeant plusieurs sources en parallèle :
 * - Base Adresse Nationale (Géoplateforme IGN) : tous les numéros de rue en France, au mètre près ;
 * - Photon (OpenStreetMap) : lieux, commerces, et adresses hors de France (Espagne…) ;
 * - annuaire des entreprises (SIRENE, recherche-entreprises.api.gouv.fr) : sociétés françaises
 *   avec l'adresse géolocalisée de leurs établissements ouverts ;
 * - Google Places ou HERE si une clé est saisie (commerces et entreprises, partout).
 * Les résultats sont fusionnés puis classés : numéro exact d'abord quand on tape un numéro,
 * sinon les lieux dont le nom correspond le mieux, les plus proches en premier.
 */
object Geocode {
    private const val BAN = "https://data.geopf.fr/geocodage/search"
    private const val ENTREPRISES = "https://recherche-entreprises.api.gouv.fr/search"
    private const val HERE = "https://discover.search.hereapi.com/v1/discover"
    private const val GOOGLE = "https://places.googleapis.com/v1/places:searchText"

    private val pool = Bg.pool("recherche", 12)

    /** Un résultat candidat avant classement. */
    private class Hit(
        val name: String,
        val address: String,
        val lat: Double,
        val lon: Double,
        val source: Int,
        /** Numéro de rue du résultat (« 12 », « 12bis »), vide si c'est une rue, une ville ou un lieu. */
        val number: String = "",
        val isStreet: Boolean = false,
        val estimated: Boolean = false,
        /** Identifiant BAN (rue : « 83137_6175 », numéro : « 83137_6175_00047 »). */
        val banId: String? = null,
    ) {
        var score = 0.0
    }

    private const val SRC_BAN = 0
    private const val SRC_PHOTON = 1
    private const val SRC_COMPANY = 2
    private const val SRC_PREMIUM = 3

    fun search(query: String, nearLat: Double?, nearLon: Double?): List<Place> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val number = houseNumber(q)
        val (googleKey, hereKey) = try { Nav.settings.googleKey to Nav.settings.hereKey } catch (e: Exception) { "" to "" }

        val jobs = ArrayList<Future<List<Hit>>>()
        jobs += pool.submit(Callable { ban(q, nearLat, nearLon, 8) })
        jobs += pool.submit(Callable { photon(q, nearLat, nearLon) })
        // Un numéro de rue = une adresse : inutile de chercher une société.
        if (number == null && q.length >= 3) jobs += pool.submit(Callable { companies(q) })
        if (googleKey.isNotBlank()) jobs += pool.submit(Callable { google(googleKey, q, nearLat, nearLon) })
        else if (hereKey.isNotBlank()) jobs += pool.submit(Callable { here(hereKey, q, nearLat, nearLon) })

        val hits = ArrayList<Hit>()
        var firstError: Exception? = null
        var anyOk = false
        for (j in jobs) {
            try {
                hits += j.get(12, TimeUnit.SECONDS)
                anyOk = true
            } catch (e: Exception) {
                j.cancel(true)
                if (firstError == null) firstError = (e.cause as? Exception) ?: e
            }
        }
        if (!anyOk) throw IOException(firstError?.message ?: "Recherche indisponible")

        // Numéro demandé mais absent des bases : on estime sa position entre les numéros voisins.
        if (number != null && hits.none { sameNumber(it.number, number) }) {
            val street = hits.filter { it.source == SRC_BAN && it.isStreet && it.banId != null }
                .maxByOrNull { relevance(q, it) }
            if (street != null) try { estimate(q, number, street)?.let { hits += it } } catch (e: Exception) { }
        }

        val tokens = tokens(q)
        for (h in hits) {
            var s = relevance(tokens, h)
            if (number != null) {
                when {
                    sameNumber(h.number, number) -> s += 0.6
                    h.estimated -> s += 0.4
                    h.isStreet -> s -= 0.05
                    h.number.isNotEmpty() -> s -= 0.3   // autre numéro
                }
            }
            if (h.source == SRC_PREMIUM) s += 0.2
            if (h.source == SRC_COMPANY) s -= 0.05
            if (nearLat != null && nearLon != null) {
                val km = Geo.distance(nearLat, nearLon, h.lat, h.lon) / 1000.0
                s -= minOf(0.35, Math.log10(1 + km) / 10.0)
            }
            h.score = s
        }
        val sorted = hits.filter { it.score > 0.15 || hits.size <= 3 }.sortedByDescending { it.score }
        val kept = ArrayList<Hit>()
        for (h in sorted) {
            if (kept.any { duplicate(it, h) }) continue
            kept += h
            if (kept.size >= 12) break
        }
        return kept.map { Place(it.name, it.address, it.lat, it.lon) }
    }

    // ---------- Sources ----------

    private fun ban(q: String, lat: Double?, lon: Double?, limit: Int): List<Hit> {
        if (q.length < 3 || !q.first().isLetterOrDigit()) return emptyList()
        var url = "$BAN?q=${Net.enc(q.take(200))}&index=address&limit=$limit&autocomplete=0"
        if (lat != null && lon != null) url += String.format(Locale.US, "&lat=%.5f&lon=%.5f", lat, lon)
        val features = JSONObject(Net.request(url, timeoutMs = 8_000)).optJSONArray("features") ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until features.length()) {
            val f = features.getJSONObject(i)
            val c = f.getJSONObject("geometry").getJSONArray("coordinates")
            val p = f.getJSONObject("properties")
            val type = p.optString("type")
            val city = listOf(p.optString("postcode"), p.optString("city")).filter { it.isNotBlank() }.joinToString(" ")
            val name = p.optString("name").ifBlank { p.optString("label") }
            out += Hit(
                name = name,
                address = if (name == p.optString("city")) p.optString("postcode") else city,
                lat = c.getDouble(1), lon = c.getDouble(0),
                source = SRC_BAN,
                number = if (type == "housenumber") p.optString("housenumber") else "",
                isStreet = type == "street",
                banId = p.optString("id").ifBlank { null },
            )
        }
        return out
    }

    private fun photon(q: String, lat: Double?, lon: Double?): List<Hit> =
        Net.photon(q, lat, lon).map { (place, p) ->
            Hit(place.name, place.address, place.lat, place.lon, SRC_PHOTON,
                number = p.optString("housenumber").takeIf { p.optString("name").isBlank() } ?: "",
                isStreet = p.optString("osm_key") == "highway" || p.optString("type") == "street")
        }

    /** Sociétés françaises (base SIRENE) : établissements ouverts correspondant à la recherche. */
    private fun companies(q: String): List<Hit> {
        val json = JSONObject(Net.request("$ENTREPRISES?q=${Net.enc(q)}&per_page=10&etat_administratif=A", timeoutMs = 8_000))
        val results = json.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until results.length()) {
            val e = results.getJSONObject(i)
            val legal = e.optString("nom_complet").ifBlank { e.optString("nom_raison_sociale") }
            val etabs = ArrayList<JSONObject>()
            e.optJSONArray("matching_etablissements")?.let { a -> for (k in 0 until a.length()) etabs += a.getJSONObject(k) }
            if (etabs.isEmpty()) e.optJSONObject("siege")?.let { etabs += it }
            for (et in etabs.take(3)) {
                if (et.optString("etat_administratif", "A") != "A") continue
                val la = et.optString("latitude").toDoubleOrNull() ?: continue
                val lo = et.optString("longitude").toDoubleOrNull() ?: continue
                val sign = et.optJSONArray("liste_enseignes")?.optString(0)?.takeIf { it.isNotBlank() && it != "null" }
                    ?: et.optString("nom_commercial").takeIf { it.isNotBlank() && it != "null" }
                val name = nice(sign ?: legal)
                val addr = nice(et.optString("adresse"))
                val detail = if (sign != null && !norm(legal).contains(norm(sign))) "${nice(legal)} · $addr" else addr
                out += Hit(name, detail, la, lo, SRC_COMPANY)
            }
        }
        return out
    }

    private fun here(key: String, q: String, lat: Double?, lon: Double?): List<Hit> {
        val at = if (lat != null && lon != null) String.format(Locale.US, "%.5f,%.5f", lat, lon) else "46.6,2.4"
        val json = JSONObject(Net.request("$HERE?at=$at&q=${Net.enc(q)}&limit=8&lang=fr-FR&apiKey=${Net.enc(key)}", timeoutMs = 8_000))
        val items = json.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val pos = it.optJSONObject("position") ?: continue
            val a = it.optJSONObject("address")
            val type = it.optString("resultType")
            val title = it.optString("title")
            val label = a?.optString("label") ?: ""
            out += Hit(
                name = title,
                address = label.removePrefix(title).trim(' ', ','),
                lat = pos.getDouble("lat"), lon = pos.getDouble("lng"),
                source = SRC_PREMIUM,
                number = if (type == "houseNumber") a?.optString("houseNumber") ?: "" else "",
                isStreet = type == "street",
            )
        }
        return out
    }

    private fun google(key: String, q: String, lat: Double?, lon: Double?): List<Hit> {
        val body = JSONObject().put("textQuery", q).put("languageCode", "fr").put("pageSize", 6)
        if (lat != null && lon != null) body.put("locationBias", JSONObject().put("circle", JSONObject()
            .put("center", JSONObject().put("latitude", lat).put("longitude", lon)).put("radius", 50000.0)))
        val json = JSONObject(Net.request(GOOGLE, body.toString(), timeoutMs = 8_000, headers = mapOf(
            "X-Goog-Api-Key" to key,
            "X-Goog-FieldMask" to "places.displayName,places.formattedAddress,places.location,places.types",
        )))
        val places = json.optJSONArray("places") ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until places.length()) {
            val p = places.getJSONObject(i)
            val loc = p.optJSONObject("location") ?: continue
            val types = p.optJSONArray("types")?.toString() ?: ""
            val name = p.optJSONObject("displayName")?.optString("text") ?: continue
            val addr = p.optString("formattedAddress")
            out += Hit(
                name, addr.removePrefix(name).trim(' ', ','), loc.getDouble("latitude"), loc.getDouble("longitude"), SRC_PREMIUM,
                number = if ("street_address" in types || "premise" in types) houseNumber(name) ?: "" else "",
                isStreet = "\"route\"" in types,
            )
        }
        return out
    }

    /**
     * Numéro absent de la Base Adresse : on cherche les numéros voisins de la même rue
     * et on place le point entre les deux (ou sur le plus proche).
     */
    private fun estimate(q: String, number: String, street: Hit): Hit? {
        val n = number.takeWhile { it.isDigit() }.toIntOrNull() ?: return null
        val streetId = street.banId ?: return null
        val candidates = listOf(-2, 2, -4, 4, -1, 1, -6, 6, -10, 10).map { n + it }.filter { it > 0 }
        val numRegex = Regex("(^|\\s)" + Regex.escape(number) + "(?=\\s|,|$)", RegexOption.IGNORE_CASE)
        val jobs = candidates.map { k ->
            k to pool.submit(Callable {
                ban(numRegex.replaceFirst(q, "$1$k"), street.lat, street.lon, 3)
                    .firstOrNull { it.number.isNotEmpty() && it.number.takeWhile { c -> c.isDigit() } == k.toString() }
            })
        }
        val found = jobs.mapNotNull { (k, f) ->
            val h = try { f.get(8, TimeUnit.SECONDS) } catch (e: Exception) { null } ?: return@mapNotNull null
            // Même rue : identifiant BAN du numéro = identifiant de la rue + « _numéro »
            if (h.banId?.startsWith(streetId + "_") == true) k to h else null
        }
        if (found.isEmpty()) return null
        val sameParity = found.filter { it.first % 2 == n % 2 }.ifEmpty { found }
        val below = sameParity.filter { it.first < n }.maxByOrNull { it.first }
        val above = sameParity.filter { it.first > n }.minByOrNull { it.first }
        val (lat, lon, around) = when {
            below != null && above != null -> {
                val t = (n - below.first).toDouble() / (above.first - below.first)
                Triple(below.second.lat + (above.second.lat - below.second.lat) * t,
                    below.second.lon + (above.second.lon - below.second.lon) * t,
                    "entre le ${below.first} et le ${above.first}")
            }
            else -> {
                val one = below ?: above ?: return null
                Triple(one.second.lat, one.second.lon, "près du ${one.first}")
            }
        }
        return Hit("$number ${street.name}", "${street.address} · position estimée $around", lat, lon, SRC_BAN, estimated = true)
    }

    // ---------- Analyse de la recherche et classement ----------

    private val STREET_WORDS = setOf(
        "rue", "r", "avenue", "av", "ave", "bd", "boulevard", "blvd", "chemin", "ch", "che", "route", "rte", "allee", "all",
        "impasse", "imp", "place", "pl", "quai", "cours", "crs", "square", "sq", "traverse", "trav", "montee", "lotissement",
        "lot", "residence", "res", "voie", "passage", "sentier", "rond", "faubourg", "fg", "esplanade", "parc", "zone", "za", "zi",
        "hameau", "domaine", "calle", "c", "carrer", "avenida", "avda", "paseo", "plaza", "carretera", "camino", "ronda",
    )

    /** Numéro de rue tapé (« 12 », « 12 bis », « 12b »), ou null si la recherche n'en contient pas. */
    fun houseNumber(q: String): String? {
        val words = norm(q).replace(",", " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
        for (i in words.indices) {
            val m = Regex("^(\\d{1,4})(bis|ter|quater|[a-d])?$").matchEntire(words[i]) ?: continue
            var suffix = m.groupValues[2]
            var next = i + 1
            if (suffix.isEmpty() && words.getOrNull(next) in setOf("bis", "ter", "quater")) { suffix = words[next]; next++ }
            if (i == 0 || words.getOrNull(next) in STREET_WORDS) return m.groupValues[1] + suffix
        }
        return null
    }

    private fun sameNumber(a: String, b: String): Boolean {
        if (a.isEmpty()) return false
        val x = norm(a).replace(" ", "")
        val y = norm(b).replace(" ", "")
        return x == y || (x.takeWhile { it.isDigit() } == y && x.drop(y.length).isEmpty())
    }

    private val ABBREV = mapOf(
        "av" to "avenue", "ave" to "avenue", "bd" to "boulevard", "blvd" to "boulevard", "ch" to "chemin", "che" to "chemin",
        "rte" to "route", "all" to "allee", "imp" to "impasse", "pl" to "place", "crs" to "cours", "sq" to "square",
        "st" to "saint", "ste" to "sainte", "fg" to "faubourg", "trav" to "traverse", "res" to "residence", "r" to "rue",
        "avda" to "avenida", "c" to "calle", "mal" to "marechal", "gal" to "general", "pdt" to "president",
    )
    private val STOP = setOf("de", "du", "des", "la", "le", "les", "l", "d", "a", "au", "aux", "et", "en", "sur", "the", "el", "del", "y")

    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(Locale.FRANCE), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
            .replace(Regex("[^a-z0-9, ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun tokens(s: String): Set<String> =
        norm(s).split(Regex("[ ,]+")).map { ABBREV[it] ?: it }.filter { it.isNotEmpty() && it !in STOP }.toSet()

    private fun relevance(q: String, h: Hit) = relevance(tokens(q), h)

    /** Part des mots de la recherche retrouvés dans le nom ou l'adresse du résultat (0 à 1). */
    private fun relevance(qTokens: Set<String>, h: Hit): Double {
        if (qTokens.isEmpty()) return 0.0
        val t = tokens(h.name + " " + h.address)
        val joined = t.joinToString(" ")
        val hit = qTokens.count { w -> w in t || (w.length >= 4 && joined.contains(w)) }
        val nameBonus = if (tokens(h.name).any { it in qTokens && it.length > 2 }) 0.1 else 0.0
        return hit.toDouble() / qTokens.size + nameBonus
    }

    private fun duplicate(a: Hit, b: Hit): Boolean {
        if (Geo.distance(a.lat, a.lon, b.lat, b.lon) > 80) return false
        val x = norm(a.name)
        val y = norm(b.name)
        return x == y || x.contains(y) || y.contains(x)
    }

    /** « CARREFOUR MARKET » → « Carrefour Market ». */
    private fun nice(s: String): String {
        if (s.any { it.isLowerCase() }) return s.trim()
        return s.lowercase(Locale.FRANCE).split(" ").joinToString(" ") { w ->
            if (w in STOP || w.length <= 1) w else w.replaceFirstChar { it.titlecase(Locale.FRANCE) }
        }.replaceFirstChar { it.titlecase(Locale.FRANCE) }.trim()
    }
}
