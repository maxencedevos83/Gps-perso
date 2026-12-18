package fr.maxence.gpsperso

/**
 * Type de la route où l'on roule, pour l'afficher comme les panneaux français :
 * autoroute (fond bleu), voie rapide (route à accès réglementé, pictogramme voiture),
 * route nationale (fond vert), départementale (fond blanc, cartouche jaune).
 */
enum class RoadKind(val label: String, val panel: String, val banner: String) {
    MOTORWAY("Autoroute", "#1D4F9F", "#1D4F9F"),
    EXPRESSWAY("Voie rapide", "#00774A", "#00774A"),
    NATIONAL("Route nationale", "#00774A", "#00774A"),
    DEPARTMENTAL("Départementale", "#FFFFFF", "#3C4043"),
    LOCAL("Route", "#FFFFFF", "#3C4043"),
}

data class Road(val kind: RoadKind, val ref: String?) {
    /** Panneau à montrer : pas pour une petite route sans numéro. */
    val worthShowing: Boolean get() = ref != null || kind == RoadKind.MOTORWAY || kind == RoadKind.EXPRESSWAY || kind == RoadKind.NATIONAL

    /** Référence écrite comme sur les cartouches : « A 7 », « N 104 ». */
    val refText: String? get() = ref?.let { Regex("^([A-Z]+)(\\d.*)$").replace(it, "$1 $2") }

    companion object {
        private val REF = Regex("^(RN|RD|A|N|D|E|M)(\\d{1,4}[A-Z]?)$")

        /** « A 7;E 15 » → « A7 » (on garde de préférence la référence française, pas l'européenne). */
        fun normRef(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val refs = raw.split(';', ',', '/').mapNotNull { part ->
                val t = part.trim().uppercase().replace(" ", "").replace(".", "")
                REF.find(t)?.let { m ->
                    val letter = when (m.groupValues[1]) { "RN" -> "N"; "RD" -> "D"; else -> m.groupValues[1] }
                    letter + m.groupValues[2]
                }
            }
            return refs.firstOrNull { !it.startsWith("E") } ?: refs.firstOrNull()
        }

        /**
         * highway : classe OSM / Valhalla (motorway, trunk, primary...). Une « trunk » limitée à
         * 100 km/h ou plus (ou marquée motorroad) est une voie rapide ; sinon on suit la lettre.
         */
        fun classify(highway: String?, rawRef: String?, limit: Int?, motorroad: Boolean = false): Road {
            val ref = normRef(rawRef)
            val h = highway.orEmpty().removeSuffix("_link")
            val letter = ref?.firstOrNull()
            val kind = when {
                h == "motorway" -> RoadKind.MOTORWAY
                letter == 'A' && (h.isEmpty() || h == "trunk") -> RoadKind.MOTORWAY
                motorroad || (h == "trunk" && (limit == null || limit >= 100)) -> RoadKind.EXPRESSWAY
                letter == 'N' || letter == 'E' || h == "trunk" -> RoadKind.NATIONAL
                letter == 'D' || letter == 'M' -> RoadKind.DEPARTMENTAL
                else -> RoadKind.LOCAL
            }
            return Road(kind, ref)
        }
    }
}
