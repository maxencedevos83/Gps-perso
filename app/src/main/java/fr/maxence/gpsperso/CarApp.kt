package fr.maxence.gpsperso

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.AppManager
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.versioning.CarAppApiLevels
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarText
import androidx.car.app.model.Toggle
import androidx.car.app.model.DateTimeWithZone
import androidx.car.app.model.Distance
import androidx.car.app.model.DurationSpan
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.Maneuver as CarManeuver
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutePreviewNavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.TimeZone

/** Point d'entrée Android Auto. */
class GpsCarAppService : CarAppService() {
    // Appli personnelle installée hors Play Store : on accepte tous les hôtes (Android Auto en mode développeur).
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onCreateSession(): Session = GpsCarSession()
}

class GpsCarSession : Session() {
    private var carMap: CarMap? = null

    override fun onCreateScreen(intent: Intent): Screen {
        Nav.init(carContext)
        if (!Nav.hasLocationPermission()) return PermissionScreen(carContext)
        Nav.attach(this)
        val m = CarMap(carContext)
        carMap = m
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(m)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                m.release()
                // Voiture coupée ou téléphone débranché : on retient la place de stationnement
                Nav.lastLocation?.let { Nav.saveParking(it.latitude, it.longitude) }
                Nav.detach(this@GpsCarSession)
                if (CarUi.carMap === m) CarUi.carMap = null
            }
        })
        val screen = NavScreen(carContext, m).also { CarUi.carMap = m }
        handleNavigateIntent(intent)
        return screen
    }

    /** « Ok Google, va à… » : l'Assistant de la voiture envoie la destination à l'appli. */
    override fun onNewIntent(intent: Intent) {
        if (handleNavigateIntent(intent)) carContext.getCarService(androidx.car.app.ScreenManager::class.java).popToRoot()
    }

    /**
     * Intention CarContext.ACTION_NAVIGATE : « geo:lat,lon?q=texte » ou « geo:0,0?q=adresse ».
     * Avec des coordonnées on part directement, sinon on cherche l'adresse (Photon) puis on démarre.
     */
    private fun handleNavigateIntent(intent: Intent): Boolean {
        if (intent.action != CarContext.ACTION_NAVIGATE) return false
        val uri = intent.data ?: return false
        val ssp = uri.schemeSpecificPart ?: return false
        val coords = ssp.substringBefore('?')
        val query = ssp.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("q=") }?.removePrefix("q=")
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }?.trim()?.ifBlank { null }
        val ll = coords.split(',').mapNotNull { it.trim().toDoubleOrNull() }
        val lat = ll.getOrNull(0)
        val lon = ll.getOrNull(1)
        val main = Handler(Looper.getMainLooper())
        fun go(place: Place) {
            if (!Nav.setDestination(place, autoStart = true)) {
                CarToast.makeText(carContext, "Position GPS pas encore trouvée", CarToast.LENGTH_LONG).show()
            } else CarToast.makeText(carContext, "En route vers ${place.name}", CarToast.LENGTH_SHORT).show()
        }
        if (lat != null && lon != null && (lat != 0.0 || lon != 0.0)) {
            // Le texte peut être « lat,lon (Nom) » : on garde le nom s'il y en a un
            val name = query?.substringAfter('(', "")?.substringBefore(')')?.ifBlank { null } ?: query ?: "Destination"
            go(Place(name, "", lat, lon))
            return true
        }
        val q = query ?: return false
        CarToast.makeText(carContext, "Recherche de « $q »…", CarToast.LENGTH_SHORT).show()
        val near = Nav.lastLocation
        Nav.io.execute {
            val found = try { Net.search(q, near?.latitude, near?.longitude).firstOrNull() } catch (e: Exception) { null }
            main.post {
                if (found == null) CarToast.makeText(carContext, "« $q » introuvable", CarToast.LENGTH_LONG).show()
                else go(found)
            }
        }
        return true
    }
}

/** Localisation pas encore autorisée : il faut ouvrir l'appli une fois sur le téléphone. */
class PermissionScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template =
        MessageTemplate.Builder("Ouvrez GPS Perso sur le téléphone et autorisez la localisation, puis relancez l'appli ici.")
            .setTitle("GPS Perso")
            .setHeaderAction(Action.APP_ICON)
            .build()
}

/** Petits outils communs aux écrans voiture. */
object CarUi {
    private val main = Handler(Looper.getMainLooper())
    /** Carte de la voiture (pour réappliquer le cadrage après un réglage). */
    var carMap: CarMap? = null

    /** Nombre de lignes qu'Android Auto accepte dans une liste (souvent 6 en roulant). */
    fun listLimit(ctx: CarContext): Int = try {
        if (ctx.carAppApiLevel >= CarAppApiLevels.LEVEL_2)
            ctx.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        else 6
    } catch (e: Exception) { 6 }

    fun post(action: () -> Unit) = main.post(action)

    /** Icône dessinée à partir d'un caractère (flèche de manœuvre, +, −...). */
    fun textIcon(text: String, tint: Boolean = false): CarIcon {
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size * 0.8f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val y = size / 2f - (paint.descent() + paint.ascent()) / 2f
        Canvas(bmp).drawText(text, size / 2f, y, paint)
        val b = CarIcon.Builder(IconCompat.createWithBitmap(bmp))
        if (tint) b.setTint(CarColor.DEFAULT)
        return b.build()
    }

    fun distance(m: Double): Distance = when {
        m >= 10_000 -> Distance.create(Math.round(m / 1000.0).toDouble(), Distance.UNIT_KILOMETERS)
        m >= 1000 -> Distance.create(Math.round(m / 100.0) / 10.0, Distance.UNIT_KILOMETERS_P1)
        m >= 100 -> Distance.create(Math.round(m / 10.0) * 10.0, Distance.UNIT_METERS)
        else -> Distance.create(Math.round(m / 5.0) * 5.0, Distance.UNIT_METERS)
    }

    fun action(title: String, onClick: () -> Unit): Action =
        Action.Builder().setTitle(title).setOnClickListener { onClick() }.build()

    fun iconAction(icon: String, onClick: () -> Unit): Action =
        Action.Builder().setIcon(textIcon(icon, tint = true)).setOnClickListener { onClick() }.build()

    /** Types de manœuvre Valhalla vers ceux d'Android Auto (conduite à droite). */
    fun maneuverType(valhalla: Int): Int = when (valhalla) {
        1, 2, 3 -> CarManeuver.TYPE_DEPART
        4 -> CarManeuver.TYPE_DESTINATION
        5 -> CarManeuver.TYPE_DESTINATION_RIGHT
        6 -> CarManeuver.TYPE_DESTINATION_LEFT
        7, 8, 17, 22, 29 -> CarManeuver.TYPE_STRAIGHT
        9 -> CarManeuver.TYPE_TURN_SLIGHT_RIGHT
        10 -> CarManeuver.TYPE_TURN_NORMAL_RIGHT
        11 -> CarManeuver.TYPE_TURN_SHARP_RIGHT
        12 -> CarManeuver.TYPE_U_TURN_RIGHT
        13 -> CarManeuver.TYPE_U_TURN_LEFT
        14 -> CarManeuver.TYPE_TURN_SHARP_LEFT
        15 -> CarManeuver.TYPE_TURN_NORMAL_LEFT
        16 -> CarManeuver.TYPE_TURN_SLIGHT_LEFT
        18 -> CarManeuver.TYPE_ON_RAMP_NORMAL_RIGHT
        19 -> CarManeuver.TYPE_ON_RAMP_NORMAL_LEFT
        20 -> CarManeuver.TYPE_OFF_RAMP_NORMAL_RIGHT
        21 -> CarManeuver.TYPE_OFF_RAMP_NORMAL_LEFT
        23 -> CarManeuver.TYPE_KEEP_RIGHT
        24 -> CarManeuver.TYPE_KEEP_LEFT
        25 -> CarManeuver.TYPE_MERGE_SIDE_UNSPECIFIED
        26 -> CarManeuver.TYPE_ROUNDABOUT_ENTER_CCW
        27 -> CarManeuver.TYPE_ROUNDABOUT_EXIT_CCW
        28 -> CarManeuver.TYPE_FERRY_BOAT
        37 -> CarManeuver.TYPE_MERGE_RIGHT
        38 -> CarManeuver.TYPE_MERGE_LEFT
        else -> CarManeuver.TYPE_UNKNOWN
    }

    fun step(m: Maneuver): Step {
        val b = Step.Builder(shortCue(m)).setManeuver(carManeuver(m))
        m.sign?.takeIf { it.isNotBlank() }?.let { b.setRoad(it) }
        val lanes = m.lanes
        if (!lanes.isNullOrEmpty()) {
            lanes.forEach { lane ->
                val lb = androidx.car.app.navigation.model.Lane.Builder()
                val preferred = if (lane.valid) lane.indications.firstOrNull { Lane.laneArrow(it) == m.arrow } else null
                lane.indications.ifEmpty { listOf("straight") }.forEach { ind ->
                    lb.addDirection(androidx.car.app.navigation.model.LaneDirection.create(laneShape(ind), lane.valid && (preferred == null || ind == preferred)))
                }
                b.addLane(lb.build())
            }
            b.setLanesImage(lanesIcon(m, lanes))
        }
        return b.build()
    }

    /**
     * Texte court pour la carte de direction d'Android Auto (elle grandit avec le texte et cachait
     * la carte) : « 4e sortie » au rond-point, sinon le nom de la route ; la phrase complète est dite à voix haute.
     */
    private fun shortCue(m: Maneuver): String {
        val road = m.sign?.takeIf { it.isNotBlank() } ?: m.toStreets.firstOrNull { it.isNotBlank() }
        if (m.kind == Maneuver.Kind.ROUNDABOUT && m.roundaboutExit > 0) {
            val n = m.roundaboutExit
            val exit = if (n == 1) "1re sortie" else "${n}e sortie"
            return if (road != null) "$exit · $road" else exit
        }
        return road ?: m.instruction
    }

    /** Rond-point : numéro de la sortie et son angle réel, pour que la carte d'Android Auto l'affiche. */
    private fun carManeuver(m: Maneuver): CarManeuver {
        val exit = m.roundaboutExit
        if (m.kind == Maneuver.Kind.ROUNDABOUT && exit > 0) {
            try {
                val real = m.exitAngle
                val b = if (real != null) {
                    // exitAngle : 0 = tout droit, 90 = à droite ; Android Auto : angle parcouru depuis l'entrée (sens inverse des aiguilles)
                    var a = Math.round(180.0 - real).toInt() % 360
                    if (a <= 0) a += 360
                    CarManeuver.Builder(CarManeuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE)
                        .setRoundaboutExitNumber(exit).setRoundaboutExitAngle(a.coerceIn(1, 360))
                } else CarManeuver.Builder(CarManeuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW).setRoundaboutExitNumber(exit)
                return b.setIcon(textIcon(m.arrow)).build()
            } catch (e: Exception) {
                // valeurs refusées par la bibliothèque : flèche simple
            }
        }
        return CarManeuver.Builder(maneuverType(m.type)).setIcon(textIcon(m.arrow)).build()
    }

    private fun laneShape(i: String) = when (i) {
        "slight right" -> androidx.car.app.navigation.model.LaneDirection.SHAPE_SLIGHT_RIGHT
        "right" -> androidx.car.app.navigation.model.LaneDirection.SHAPE_NORMAL_RIGHT
        "sharp right" -> androidx.car.app.navigation.model.LaneDirection.SHAPE_SHARP_RIGHT
        "slight left" -> androidx.car.app.navigation.model.LaneDirection.SHAPE_SLIGHT_LEFT
        "left" -> androidx.car.app.navigation.model.LaneDirection.SHAPE_NORMAL_LEFT
        "sharp left" -> androidx.car.app.navigation.model.LaneDirection.SHAPE_SHARP_LEFT
        "uturn" -> androidx.car.app.navigation.model.LaneDirection.SHAPE_U_TURN_LEFT
        else -> androidx.car.app.navigation.model.LaneDirection.SHAPE_STRAIGHT
    }

    /** Image des voies : flèches blanches pour les voies à prendre, grises pour les autres. */
    private fun lanesIcon(m: Maneuver, lanes: List<Lane>): CarIcon {
        val cell = 64
        val bmp = Bitmap.createBitmap(cell * lanes.size, cell, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = cell * 0.8f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val y = cell / 2f - (paint.descent() + paint.ascent()) / 2f
        lanes.forEachIndexed { i, lane ->
            val preferred = if (lane.valid) lane.indications.firstOrNull { Lane.laneArrow(it) == m.arrow } else null
            paint.color = if (lane.valid) Color.WHITE else Color.GRAY
            canvas.drawText(lane.arrow(preferred), cell * i + cell / 2f, y, paint)
        }
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }

    /** Lance un trajet depuis la voiture : choix entre les trajets proposés, puis « Démarrer ». */
    fun go(screen: Screen, place: Place) {
        if (Nav.setDestination(place)) {
            val sm = screen.screenManager
            sm.popToRoot()
            sm.push(RoutePreviewScreen(screen.carContext))
        } else {
            CarToast.makeText(screen.carContext, "Position GPS pas encore disponible", CarToast.LENGTH_LONG).show()
        }
    }

    fun distanceLabel(lat: Double, lon: Double): String? =
        Nav.lastLocation?.let { "à " + Geo.formatDistance(Geo.distance(it.latitude, it.longitude, lat, lon)) }
}

/** Écran principal : la carte, la prochaine manœuvre, l'heure d'arrivée. */
class NavScreen(carContext: CarContext, private val carMap: CarMap) : Screen(carContext), Nav.Listener {

    private val navManager = carContext.getCarService(NavigationManager::class.java)
    private var computing = false
    private var lastInvalidate = 0L

    init {
        navManager.setNavigationManagerCallback(object : NavigationManagerCallback {
            override fun onStopNavigation() = Nav.stopNavigation()
        })
        carMap.onFollowingChanged = { invalidate() }
        carMap.onReport = { screenManager.push(ReportScreen(carContext)) }
        Nav.addListener(this)
        if (Nav.navigating) safe { navManager.navigationStarted() }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                Nav.removeListener(this@NavScreen)
                if (Nav.navigating) safe { navManager.navigationEnded() }
            }
        })
    }

    private fun safe(block: () -> Unit) = try { block() } catch (e: Exception) { }

    override fun onRouteReady(r: Route, isReroute: Boolean) { computing = false; invalidate() }
    override fun onWeather(warnings: List<Weather.Warning>) = invalidate()
    override fun onRouteError(message: String, isReroute: Boolean) {
        computing = false
        if (!isReroute) CarToast.makeText(carContext, "Itinéraire introuvable", CarToast.LENGTH_LONG).show()
        invalidate()
    }
    override fun onRouteCleared() { computing = false; invalidate() }
    override fun onNavigationStarted() { safe { navManager.navigationStarted() }; invalidate() }
    override fun onNavigationStopped() { safe { navManager.navigationEnded() }; invalidate() }
    override fun onEtaChanged() = invalidate()
    override fun onMessage(text: String) = CarToast.makeText(carContext, text, CarToast.LENGTH_SHORT).show()

    override fun onProgress(p: Nav.Progress) {
        // Rafraîchi au plus une fois par seconde (la voiture limite les mises à jour).
        val now = System.currentTimeMillis()
        if (now - lastInvalidate < 1000) return
        lastInvalidate = now
        invalidate()
    }

    private var dangerAlertedId: String? = null

    /**
     * Zone de danger : petite fenêtre d'Android Auto avec « Ne plus annoncer » (leurre), comme le
     * bouton du téléphone. La fenêtre d'alerte elle-même est dessinée sur la carte (CarMap).
     */
    override fun onAlert(alert: Alert?, distance: Double?) {
        if (alert == null || !Nav.isDangerZone(alert) || alert.id == dangerAlertedId) return
        dangerAlertedId = alert.id
        if (carContext.carAppApiLevel < CarAppApiLevels.LEVEL_5) return
        val id = alert.id
        safe {
            val app = carContext.getCarService(AppManager::class.java)
            val popup = androidx.car.app.model.Alert.Builder(DANGER_ALERT, CarText.create("⚠ Zone de danger"), 10_000)
                .setSubtitle(CarText.create("Leurre ? Vous pouvez ne plus l'annoncer"))
                .addAction(Action.Builder().setTitle("Ne plus annoncer").setOnClickListener {
                    Nav.ignoreAlert(id)
                    safe { app.dismissAlert(DANGER_ALERT) }
                    CarToast.makeText(carContext, "Cette zone ne sera plus annoncée", CarToast.LENGTH_SHORT).show()
                }.build())
                .addAction(Action.Builder().setTitle("OK").setOnClickListener { safe { app.dismissAlert(DANGER_ALERT) } }.build())
                .build()
            app.showAlert(popup)
        }
    }

    /** Recalcul hors itinéraire : fenêtre « Faites demi-tour » ou « Nouvel itinéraire · +5 min ». */
    override fun onReroute(info: Nav.RerouteInfo) {
        invalidate()
        if (carContext.carAppApiLevel < CarAppApiLevels.LEVEL_5) {
            CarToast.makeText(carContext, info.text, CarToast.LENGTH_LONG).show()
            return
        }
        safe {
            val app = carContext.getCarService(AppManager::class.java)
            val subtitle = if (info.uTurn) "Vous gagnez ${Geo.formatDuration(info.gainSeconds)} par rapport à continuer"
                else "Le trajet s'est allongé après la sortie de l'itinéraire"
            val popup = androidx.car.app.model.Alert.Builder(REROUTE_ALERT, CarText.create(info.text), if (info.uTurn) 12_000 else 8_000)
                .setSubtitle(CarText.create(subtitle))
                .addAction(Action.Builder().setTitle("OK").setOnClickListener { safe { app.dismissAlert(REROUTE_ALERT) } }.build())
                .build()
            app.showAlert(popup)
        }
    }

    /** « Police toujours là ? » après l'avoir dépassée : Oui / Non d'un toucher, comme Waze. */
    override fun onAlertPassed(alert: Alert) {
        if (carContext.carAppApiLevel < CarAppApiLevels.LEVEL_5) return
        safe {
            val app = carContext.getCarService(AppManager::class.java)
            val popup = androidx.car.app.model.Alert.Builder(CONFIRM_ALERT, CarText.create("${alert.type.label} toujours là ?"), 10_000)
                .addAction(Action.Builder().setTitle("Oui").setOnClickListener {
                    Nav.confirmAlert(alert, true)
                    safe { app.dismissAlert(CONFIRM_ALERT) }
                }.build())
                .addAction(Action.Builder().setTitle("Non").setOnClickListener {
                    Nav.confirmAlert(alert, false)
                    safe { app.dismissAlert(CONFIRM_ALERT) }
                }.build())
                .build()
            app.showAlert(popup)
        }
    }

    /** Trajet plus rapide trouvé : Accepter / Ignorer (sans réponse, il est ignoré). */
    override fun onFasterRoute(r: Route, savedSeconds: Int) {
        if (carContext.carAppApiLevel < CarAppApiLevels.LEVEL_5) {
            CarToast.makeText(carContext, "Trajet plus rapide : −${Geo.formatDuration(savedSeconds.toDouble())} (☰ Menu pour le prendre)", CarToast.LENGTH_LONG).show()
            return
        }
        safe {
            val app = carContext.getCarService(AppManager::class.java)
            val popup = androidx.car.app.model.Alert.Builder(FASTER_ALERT,
                CarText.create("Trajet plus rapide : −${Geo.formatDuration(savedSeconds.toDouble())}"), 15_000)
                .setSubtitle(CarText.create("Bouchon sur le trajet actuel"))
                .addAction(Action.Builder().setTitle("Prendre").setOnClickListener {
                    Nav.acceptFasterRoute()
                    safe { app.dismissAlert(FASTER_ALERT) }
                }.build())
                .addAction(Action.Builder().setTitle("Ignorer").setOnClickListener {
                    Nav.declineFasterRoute()
                    safe { app.dismissAlert(FASTER_ALERT) }
                }.build())
                .setCallback(object : androidx.car.app.model.AlertCallback {
                    override fun onCancel(reason: Int) { if (reason == androidx.car.app.model.AlertCallback.REASON_TIMEOUT) Nav.declineFasterRoute() }
                    override fun onDismiss() {}
                })
                .build()
            app.showAlert(popup)
        }
    }

    private companion object {
        const val DANGER_ALERT = 1
        const val CONFIRM_ALERT = 2
        const val FASTER_ALERT = 3
        const val REROUTE_ALERT = 4
    }

    override fun onGetTemplate(): Template {
        val b = NavigationTemplate.Builder()
        val strip = ActionStrip.Builder()
        val route = Nav.route
        val dest = Nav.destination
        if (Nav.navigating && route != null) {
            // Un seul bouton « Menu », qu'Android Auto cache pendant le guidage et réaffiche d'un toucher
            strip.addAction(CarUi.action("☰ Menu") { screenManager.push(NavMenuScreen(carContext)) })
            // Bascule 3D / 2D en un geste (le bouton affiche la vue actuelle, comme sur le téléphone)
            strip.addAction(CarUi.action(if (Nav.settings.map3d) "3D" else "2D") {
                val threeD = Buildings.toggle(Nav.settings)
                CarToast.makeText(carContext, if (threeD) "Vue 3D" else "Vue 2D (à plat)", CarToast.LENGTH_SHORT).show()
                invalidate()
            })
            val p = Nav.lastProgress
            val man = p?.maneuver
            if (p == null || man == null) {
                b.setNavigationInfo(RoutingInfo.Builder().setLoading(true).build())
            } else {
                val info = RoutingInfo.Builder().setCurrentStep(CarUi.step(man), CarUi.distance(p.maneuverDistance))
                // Pas de ligne « Puis » : la carte de direction reste petite (la suite est annoncée à la voix)
                b.setNavigationInfo(info.build())
                val color = when {
                    p.trafficDelay >= 600 -> CarColor.RED
                    p.trafficDelay >= 180 -> CarColor.YELLOW
                    else -> CarColor.GREEN
                }
                b.setDestinationTravelEstimate(
                    TravelEstimate.Builder(CarUi.distance(p.remaining), DateTimeWithZone.create(p.arrivalMillis, TimeZone.getDefault()))
                        .setRemainingTimeSeconds(p.remainingTime.toLong().coerceAtLeast(0))
                        .setRemainingTimeColor(color)
                        .build()
                )
            }
        } else {
            strip.addAction(CarUi.action("Aller à") { screenManager.push(DestinationsScreen(carContext)) })
            if (route != null && dest != null) {
                strip.addAction(CarUi.action("Démarrer") { Nav.startNavigation() })
                strip.addAction(CarUi.action("Annuler") { Nav.clearRoute() })
                val traffic = if (Nav.trafficActive() && Nav.trafficDelay >= 60) " · bouchons +${Geo.formatDuration(Nav.trafficDelay)}" else ""
                b.setNavigationInfo(
                    MessageInfo.Builder(dest.name)
                        .setText("${Geo.formatDuration(Nav.etaSeconds)} · ${Geo.formatDistance(route.totalDistance)}$traffic" +
                            (Nav.weatherWarnings.firstOrNull()?.let { "\n${it.line}" } ?: ""))
                        .build()
                )
            } else if (dest != null) {
                b.setNavigationInfo(MessageInfo.Builder("Calcul de l'itinéraire…").setText(dest.name).build())
            } else {
                strip.addAction(CarUi.action("Signaler") { screenManager.push(ReportScreen(carContext)) })
            }
        }
        if (!(Nav.navigating && route != null)) strip.addAction(CarUi.action("Réglages") { screenManager.push(SettingsScreen(carContext)) })
        b.setActionStrip(strip.build())
        val mapStrip = ActionStrip.Builder()
            .addAction(Action.PAN)
            .addAction(CarUi.iconAction("+") { carMap.zoom(1.0) })
            .addAction(CarUi.iconAction("−") { carMap.zoom(-1.0) })
        // Sourdine en un geste (les autres choix sont dans Réglages › Annonces vocales)
        if (!carMap.following) mapStrip.addAction(CarUi.iconAction("◎") { carMap.recenter() })
        else mapStrip.addAction(CarUi.iconAction(if (Nav.settings.voiceMode == "mute") "🔇" else "🔊") {
            if (Nav.settings.voiceMode == "mute") {
                Nav.settings.voiceMode = "all"
                CarToast.makeText(carContext, "Annonces vocales activées", CarToast.LENGTH_SHORT).show()
            } else {
                Nav.settings.voiceMode = "mute"
                Voice.stop()
                CarToast.makeText(carContext, "Muet", CarToast.LENGTH_SHORT).show()
            }
            invalidate()
        })
        b.setMapActionStrip(mapStrip.build())
        return b.build()
    }
}

/** « Aller à » : recherche, maison, récents, POIs, agenda. */
class DestinationsScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val s = Nav.settings
        val list = ItemList.Builder()
        list.addItem(row("🔍  Rechercher une adresse") { screenManager.push(SearchScreen(carContext)) })
        if (s.hasHome) list.addItem(row("🏠  Maison", s.homeName) { CarUi.go(this, Place("Maison", s.homeName, s.homeLat, s.homeLon)) })
        list.addItem(row("🕘  Adresses récentes") {
            screenManager.push(PlacesScreen(carContext, "Adresses récentes", Nav.recentStore.all()))
        })
        list.addItem(row("⭐  Mes POIs") {
            val pois = Nav.poiStore.all().map { it.toPlace() }.sortedBy { p ->
                Nav.lastLocation?.let { Geo.distance(it.latitude, it.longitude, p.lat, p.lon) } ?: 0.0
            }
            screenManager.push(PlacesScreen(carContext, "Mes POIs", pois))
        })
        list.addItem(row("📅  Mon agenda") { screenManager.push(AgendaScreen(carContext)) })
        list.addItem(row("⛽  Stations-service") { screenManager.push(StationsScreen(carContext)) })
        @Suppress("DEPRECATION")
        return ListTemplate.Builder()
            .setTitle("Aller à")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }

    private fun row(title: String, text: String? = null, onClick: () -> Unit): Row {
        val r = Row.Builder().setTitle(title).setBrowsable(text == null).setOnClickListener { onClick() }
        if (!text.isNullOrBlank()) r.addText(text)
        return r.build()
    }
}

/** Liste de lieux : toucher un lieu lance le guidage. */
class PlacesScreen(carContext: CarContext, private val title: String, private val places: List<Place>) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder().setNoItemsMessage("Aucun lieu")
        places.take(20).forEach { p ->
            val r = Row.Builder().setTitle(p.name).setOnClickListener { CarUi.go(this, p) }
            val sub = listOfNotNull(p.address.ifBlank { null }, CarUi.distanceLabel(p.lat, p.lon)).joinToString(" · ")
            if (sub.isNotBlank()) r.addText(sub)
            list.addItem(r.build())
        }
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** Recherche d'adresse (clavier disponible à l'arrêt, selon la voiture). */
class SearchScreen(carContext: CarContext) : Screen(carContext) {
    private var results: List<Place> = emptyList()
    private var loading = false
    private var searched = false

    override fun onGetTemplate(): Template {
        val b = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) {}
            override fun onSearchSubmitted(searchText: String) = search(searchText)
        })
            .setHeaderAction(Action.BACK)
            .setSearchHint("Adresse, société, lieu, ville…")
            .setShowKeyboardByDefault(results.isEmpty())
        if (loading) {
            b.setLoading(true)
        } else {
            val list = ItemList.Builder()
            if (searched) list.setNoItemsMessage("Aucun résultat")
            results.forEach { p ->
                val r = Row.Builder().setTitle(p.name).setOnClickListener { CarUi.go(this, p) }
                val sub = listOfNotNull(p.address.ifBlank { null }, CarUi.distanceLabel(p.lat, p.lon)).joinToString(" · ")
                if (sub.isNotBlank()) r.addText(sub)
                list.addItem(r.build())
            }
            b.setItemList(list.build())
        }
        return b.build()
    }

    private fun search(q: String) {
        if (q.isBlank()) return
        loading = true
        invalidate()
        val loc = Nav.lastLocation
        Nav.io.execute {
            val found = try { Net.search(q, loc?.latitude, loc?.longitude) } catch (e: Exception) { emptyList() }
            CarUi.post {
                results = found
                loading = false
                searched = true
                invalidate()
            }
        }
    }
}

/** Rendez-vous avec une adresse dans l'agenda. */
class AgendaScreen(carContext: CarContext) : Screen(carContext) {
    private var events: List<AgendaEvent>? = null

    init {
        Nav.io.execute {
            val found = try { Agenda.upcoming(carContext) } catch (e: Exception) { emptyList() }
            CarUi.post { events = found; invalidate() }
        }
    }

    override fun onGetTemplate(): Template {
        @Suppress("DEPRECATION")
        val b = ListTemplate.Builder().setTitle("Mon agenda").setHeaderAction(Action.BACK)
        val evts = events ?: return b.setLoading(true).build()
        val list = ItemList.Builder().setNoItemsMessage("Aucun rendez-vous avec une adresse")
        evts.take(20).forEach { e ->
            list.addItem(
                Row.Builder().setTitle("${e.whenLabel()} · ${e.title}").addText(e.location)
                    .setOnClickListener { open(e) }.build()
            )
        }
        return b.setSingleList(list.build()).build()
    }

    private fun open(e: AgendaEvent) {
        val loc = Nav.lastLocation
        CarToast.makeText(carContext, "Recherche de l'adresse…", CarToast.LENGTH_SHORT).show()
        Nav.io.execute {
            val place = try { Net.search(e.location, loc?.latitude, loc?.longitude).firstOrNull() } catch (ex: Exception) { null }
            CarUi.post {
                if (place == null) CarToast.makeText(carContext, "Adresse introuvable", CarToast.LENGTH_LONG).show()
                else CarUi.go(this, Place(e.title, e.location, place.lat, place.lon))
            }
        }
    }
}

/** Stations-service proches, les moins chères d'abord ; en guidage, la station devient une étape. */
class StationsScreen(carContext: CarContext) : Screen(carContext) {
    private var stations: List<NearbyPlace>? = null
    private var error = false

    init {
        val loc = Nav.lastLocation
        if (loc == null) stations = emptyList()
        else Nav.io.execute {
            val found = try { Nearby.stations(loc.latitude, loc.longitude, 10, Nav.settings.fuel) } catch (e: Exception) { error = true; emptyList() }
            val sorted = found.sortedWith(compareBy<NearbyPlace> { it.price == null }.thenBy { it.price ?: 0.0 })
            CarUi.post { stations = sorted; invalidate() }
        }
    }

    override fun onGetTemplate(): Template {
        val title = if (Nav.navigating) "Faire le plein (étape)" else "Stations-service"
        @Suppress("DEPRECATION")
        val b = ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK)
        val list = stations ?: return b.setLoading(true).build()
        val items = ItemList.Builder().setNoItemsMessage(if (error) "Prix indisponibles pour le moment" else "Aucune station à proximité")
        list.take(20).forEach { n ->
            val price = n.price?.let { "${Nearby.fmtPrice(it)} ${Nav.settings.fuel}" }
            val r = Row.Builder().setTitle(n.name).setOnClickListener {
                if (Nav.navigating) {
                    Nav.addStop(n.toPlace())
                    screenManager.popToRoot()
                } else CarUi.go(this, n.toPlace())
            }
            val sub = listOfNotNull(price, CarUi.distanceLabel(n.lat, n.lon)).joinToString(" · ")
            if (sub.isNotBlank()) r.addText(sub)
            items.addItem(r.build())
        }
        return b.setSingleList(items.build()).build()
    }
}

/** Signalement rapide depuis la voiture. */
class ReportScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        AlertType.reportable.forEach { type ->
            list.addItem(Row.Builder().setTitle(type.label).setOnClickListener {
                val loc = Nav.lastLocation
                if (loc != null) {
                    val alert = Nav.alertStore.add(type, loc.latitude, loc.longitude, Nav.movingHeading(loc))
                    Nav.markSpoken(alert.id)
                    Nav.alertsChanged()
                    CarToast.makeText(carContext, "${type.label} signalé", CarToast.LENGTH_SHORT).show()
                }
                screenManager.pop()
            }.build())
        }
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setTitle("Signaler").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** Sourdine depuis la voiture. */
class SoundScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        Voice.modes.forEach { (mode, label) ->
            val r = Row.Builder().setTitle(label).setOnClickListener {
                Nav.settings.voiceMode = mode
                if (mode == "mute") Voice.stop()
                screenManager.pop()
            }
            if (mode == Nav.settings.voiceMode) r.addText("✓ Choix actuel")
            list.addItem(r.build())
        }
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setTitle("Annonces vocales").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/**
 * Choix du trajet avant le départ, comme sur le téléphone : les trajets proposés (durée, distance,
 * péages, bouchons) sont listés, la carte montre le trajet choisi en bleu et les autres en gris.
 * Le guidage démarre avec « Démarrer », ou tout seul si la voiture se met à rouler.
 */
class RoutePreviewScreen(carContext: CarContext) : Screen(carContext), Nav.Listener {

    init {
        Nav.addListener(this)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = Nav.removeListener(this@RoutePreviewScreen)
        })
    }

    private fun close() {
        if (screenManager.top === this) screenManager.pop()
    }

    override fun onRouteReady(r: Route, isReroute: Boolean) = invalidate()
    override fun onRouteOptions(options: List<Route>) = invalidate()
    override fun onEtaChanged() = invalidate()
    override fun onRouteError(message: String, isReroute: Boolean) { if (!isReroute) close() }
    override fun onRouteCleared() = close()
    override fun onNavigationStarted() = close()

    override fun onLocation(loc: android.location.Location, first: Boolean) {
        // On est parti sans toucher « Démarrer » : on lance le guidage sur le trajet choisi.
        if (Nav.route != null && !Nav.navigating && loc.hasSpeed() && loc.speed > 5f) Nav.startNavigation()
    }

    override fun onGetTemplate(): Template {
        @Suppress("DEPRECATION")
        val b = RoutePreviewNavigationTemplate.Builder()
            .setTitle(Nav.destination?.name?.take(40) ?: "Itinéraire")
            .setHeaderAction(Action.BACK)
        val route = Nav.route ?: return b.setLoading(true).build()
        val options = Nav.routeOptions.ifEmpty { listOf(route) }.take(CarUi.listLimit(carContext).coerceAtLeast(1))
        val times = options.map { it.trafficTime ?: it.totalTime }
        val fastest = times.minOrNull() ?: 0.0
        val list = ItemList.Builder()
        options.forEachIndexed { i, r ->
            val time = times[i]
            val extra = if (time - fastest >= 60) "  (+${Geo.formatDuration(time - fastest)})" else if (options.size > 1) "  ⚡ le plus rapide" else ""
            val tolls = when {
                r.tollCost != null && r.tollCost!! > 0.05 -> String.format(java.util.Locale.FRANCE, "péages %.2f €", r.tollCost)
                r.tollCost != null || !r.hasToll -> "sans péage"
                else -> "péages"
            }
            val delay = r.trafficDelay
            val traffic = when {
                delay == null -> null
                delay >= 60 -> "bouchons +${Geo.formatDuration(delay)}"
                else -> "trafic fluide"
            }
            // Android Auto exige une durée (DurationSpan) ou une distance (DistanceSpan) dans chaque
            // ligne de ce modèle, sinon l'appli plante : le premier caractère est remplacé par la durée.
            val title = android.text.SpannableString("  · ${Geo.formatDistance(r.totalDistance)}$extra")
            title.setSpan(DurationSpan.create(time.toLong().coerceAtLeast(0)), 0, 1, android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            val row = Row.Builder()
                .setTitle(title)
                .addText(listOfNotNull(r.label?.let { "par $it" }, tolls, traffic).joinToString(" · "))
            list.addItem(row.build())
        }
        list.setSelectedIndex(options.indexOfFirst { it === route }.coerceAtLeast(0))
        list.setOnSelectedListener { i -> options.getOrNull(i)?.let { Nav.chooseRoute(it) } }
        return b.setItemList(list.build())
            .setNavigateAction(Action.Builder().setTitle("Démarrer").setOnClickListener { Nav.startNavigation() }.build())
            .build()
    }
}

/** Réglages accessibles depuis la voiture. */
class SettingsScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val s = Nav.settings
        val list = ItemList.Builder()
        list.addItem(row("🛣️  Info trafic et radio 107.7", if (Radio.playing) "📻 En écoute" else "Point trafic autoroute") {
            screenManager.push(HighwayScreen(carContext))
        })
        list.addItem(row("🔊  Annonces vocales", Voice.modes.firstOrNull { it.first == s.voiceMode }?.second) {
            screenManager.push(SoundScreen(carContext))
        })
        list.addItem(row("🗣️  Voix", VoiceScreen.currentLabel()) { screenManager.push(VoiceScreen(carContext)) })
        list.addItem(row("🔭  Distance de vue", CarChoices.zoom.firstOrNull { it.first == s.carZoom }?.second) {
            screenManager.push(ChoiceScreen(carContext, "Distance de vue", CarChoices.zoom, { s.carZoom }) {
                s.carZoom = it
                CarUi.carMap?.refreshCamera()
            })
        })
        val avoid = listOfNotNull(if (s.avoidTolls) "sans péage" else null, if (s.avoidHighways) "sans autoroute" else null)
        list.addItem(row("🏙️  Vue de la carte", if (s.map3d) "3D : inclinée, bâtiments en relief" else "2D : à plat") {
            Buildings.toggle(s)
            invalidate()
        })
        list.addItem(row("🛣️  Options d'itinéraire", avoid.joinToString(" · ").ifBlank { "Péages et autoroutes autorisés" }) {
            screenManager.push(RouteOptionsScreen(carContext))
        })
        list.addItem(row("⚠️  Zones de danger", CarChoices.danger.firstOrNull { it.first == s.dangerMode }?.second) {
            screenManager.push(ChoiceScreen(carContext, "Zones de danger", CarChoices.danger, { s.dangerMode }) {
                s.dangerMode = it
                Nav.alertsChanged()
            })
        })
        list.addItem(row("🔠  Taille d'affichage", CarChoices.size.firstOrNull { it.first == s.carSize }?.second) {
            screenManager.push(ChoiceScreen(carContext, "Taille d'affichage", CarChoices.size, { s.carSize }) {
                s.carSize = it
                CarToast.makeText(carContext, "Pris en compte à la prochaine connexion", CarToast.LENGTH_LONG).show()
            })
        })
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setTitle("Réglages").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }

    private fun row(title: String, text: String?, onClick: () -> Unit): Row {
        val r = Row.Builder().setTitle(title).setBrowsable(true).setOnClickListener { onClick() }
        if (!text.isNullOrBlank()) r.addText(text)
        return r.build()
    }
}

/** Autoroute : point trafic des 60 km à venir et radio 107.7 en direct. */
class HighwayScreen(carContext: CarContext) : Screen(carContext) {
    init {
        Radio.listener = { invalidate() }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { Radio.listener = null }
        })
    }

    override fun onGetTemplate(): Template {
        val s = Nav.settings
        val list = ItemList.Builder()
        list.addItem(Row.Builder().setTitle("🔊  Écouter le point trafic").setOnClickListener { Highway.bulletin(manual = true) }.build())
        val station = Radio.current?.name ?: if (s.radioStation == "auto") Nav.lastLocation?.let { Radio.stationFor(it.latitude, it.longitude).name } ?: "Station de la région"
            else Radio.stations.firstOrNull { it.id == s.radioStation }?.name ?: ""
        list.addItem(Row.Builder().setTitle(if (Radio.playing) "⏹  Arrêter la radio 107.7" else "📻  Écouter la radio 107.7").addText(station)
            .setOnClickListener { Radio.toggle(); invalidate() }.build())
        list.addItem(Row.Builder().setTitle("Radio automatique sur autoroute").setToggle(Toggle.Builder { checked ->
            s.radioMode = if (checked) "auto" else "manuel"
            if (checked && Highway.onMotorway && !Radio.playing) Radio.onMotorwayChanged(true)
            invalidate()
        }.setChecked(s.radioMode == "auto").build()).build())
        list.addItem(Row.Builder().setTitle("Point trafic parlé sur autoroute").setToggle(Toggle.Builder { checked ->
            s.highwayInfo = checked
            invalidate()
        }.setChecked(s.highwayInfo).build()).build())
        val lines = Highway.lines(Nav.lastLocation)
        val room = (CarUi.listLimit(carContext) - 4).coerceAtLeast(1)
        if (lines.isEmpty()) list.addItem(Row.Builder().setTitle("Rien à signaler sur 60 km").build())
        else lines.take(room).forEach { list.addItem(Row.Builder().setTitle(it.take(90)).build()) }
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setTitle("Info trafic autoroute").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

object CarChoices {
    val zoom = listOf(
        "proche" to "Proche (comme le téléphone)",
        "normal" to "Normale",
        "loin" to "Loin (conseillé)",
        "tres_loin" to "Très loin",
    )
    val danger = listOf(
        "exces" to "Seulement si je dépasse la limite",
        "toutes" to "Toutes les annoncer",
        "jamais" to "Ne jamais les annoncer",
    )
    val size = listOf(
        "normal" to "Normale",
        "grand" to "Grande (conseillé)",
        "tres_grand" to "Très grande",
    )
}

/** Liste de choix : toucher une ligne l'enregistre et revient au menu. */
class ChoiceScreen(
    carContext: CarContext,
    private val title: String,
    private val options: List<Pair<String, String>>,
    private val current: () -> String,
    private val onPick: (String) -> Unit,
) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        options.forEach { (key, label) ->
            val r = Row.Builder().setTitle(label).setOnClickListener {
                onPick(key)
                screenManager.pop()
            }
            if (key == current()) r.addText("✓ Choix actuel")
            list.addItem(r.build())
        }
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** Éviter péages et autoroutes ; le trajet en cours est recalculé. */
class RouteOptionsScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val s = Nav.settings
        val list = ItemList.Builder()
        list.addItem(Row.Builder().setTitle("Éviter les péages").setToggle(Toggle.Builder { checked ->
            s.avoidTolls = checked
            Nav.recomputeRoute()
            invalidate()
        }.setChecked(s.avoidTolls).build()).build())
        list.addItem(Row.Builder().setTitle("Éviter les autoroutes").setToggle(Toggle.Builder { checked ->
            s.avoidHighways = checked
            Nav.recomputeRoute()
            invalidate()
        }.setChecked(s.avoidHighways).build()).build())
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setTitle("Options d'itinéraire").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/**
 * Choix de la voix depuis la voiture : voix du téléphone, voix ElevenLabs du compte (clé saisie
 * sur le téléphone ou fournie à la compilation) ou voix Google Cloud. Un essai est joué au choix.
 */
class VoiceScreen(carContext: CarContext) : Screen(carContext) {
    companion object {
        fun currentLabel(): String {
            val s = Nav.settings
            return when {
                s.voiceSource == "eleven" && s.hasEleven && s.elevenVoice.isNotBlank() -> "ElevenLabs · ${s.elevenVoiceName}"
                s.voiceSource == "google" && s.hasGoogle -> "Google Cloud · ${s.googleVoice.removePrefix("fr-FR-")}"
                else -> "Voix du téléphone"
            }
        }
    }

    private var eleven: List<Voice.ElevenVoice>? = null
    private var elevenError: String? = null

    init {
        val s = Nav.settings
        if (s.hasEleven) Nav.io.execute {
            val found = try { Voice.elevenAccountVoices(s.elevenKey) } catch (e: Exception) { elevenError = Voice.elevenErrorLabel(e); emptyList() }
            CarUi.post { eleven = found; invalidate() }
        }
    }

    override fun onGetTemplate(): Template {
        val s = Nav.settings
        @Suppress("DEPRECATION")
        val b = ListTemplate.Builder().setTitle("Voix").setHeaderAction(Action.BACK)
        if (s.hasEleven && eleven == null) return b.setLoading(true).build()
        val limit = CarUi.listLimit(carContext).coerceAtLeast(3)
        val rows = ArrayList<Row>()
        rows += pick("Voix du téléphone", if (s.voiceSource == "device" || currentLabel() == "Voix du téléphone") "✓ Choix actuel" else null) {
            s.voiceSource = "device"
        }
        if (!s.hasEleven) {
            rows += Row.Builder().setTitle("ElevenLabs : clé manquante")
                .addText("Saisissez votre clé sur le téléphone : Réglages › Services connectés").build()
        } else {
            elevenError?.let { rows += Row.Builder().setTitle("ElevenLabs indisponible").addText(it.take(80)).build() }
            eleven.orEmpty().forEach { v ->
                val selected = s.voiceSource == "eleven" && s.elevenVoice == v.id
                rows += pick("ElevenLabs · ${v.name}", if (selected) "✓ Choix actuel" else v.details.ifBlank { null }) {
                    s.elevenVoice = v.id
                    s.elevenVoiceName = v.name
                    s.voiceSource = "eleven"
                }
            }
        }
        if (s.hasGoogle) {
            rows.add(1, pick("Google Cloud · ${s.googleVoice.removePrefix("fr-FR-")}", if (s.voiceSource == "google") "✓ Choix actuel" else null) {
                s.voiceSource = "google"
            })
        }
        val list = ItemList.Builder()
        rows.take(limit).forEach { list.addItem(it) }
        return b.setSingleList(list.build()).build()
    }

    private fun pick(title: String, text: String?, apply: () -> Unit): Row {
        val r = Row.Builder().setTitle(title).setOnClickListener {
            apply()
            Voice.stop()
            Voice.preview("Voix choisie. Dans 300 mètres, au rond-point, prenez la deuxième sortie.")
            invalidate()
        }
        if (!text.isNullOrBlank()) r.addText(text)
        return r.build()
    }
}

/** Menu du guidage : tout ce qui était dans la barre d'actions, regroupé derrière un seul bouton. */
class NavMenuScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        fun item(title: String, onClick: () -> Unit) =
            list.addItem(Row.Builder().setTitle(title).setOnClickListener { onClick() }.build())
        Nav.fasterRoute?.let {
            item("⚡  Prendre le trajet plus rapide") {
                Nav.acceptFasterRoute()
                screenManager.pop()
            }
        }
        item("⚠️  Signaler") { screenManager.push(ReportScreen(carContext)) }
        item("⛽  Ajouter une étape") { screenManager.push(StationsScreen(carContext)) }
        item("🛣️  Info trafic autoroute") { screenManager.push(HighwayScreen(carContext)) }
        item("🔊  Annonces vocales") { screenManager.push(SoundScreen(carContext)) }
        item("⚙️  Réglages") { screenManager.push(SettingsScreen(carContext)) }
        item("⏹  Arrêter le guidage") {
            Nav.stopNavigation()
            screenManager.pop()
        }
        return ListTemplate.Builder().setTitle("Menu").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}
