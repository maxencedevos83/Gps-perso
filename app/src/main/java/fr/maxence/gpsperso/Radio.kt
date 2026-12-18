package fr.maxence.gpsperso

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/**
 * Radio d'autoroute 107.7 en direct (flux Internet officiels de Radio VINCI Autoroutes, Sanef 107.7
 * et Autoroute Info). Lecture à la demande, ou automatique dès que l'on roule sur autoroute
 * (Réglages › Voix et annonces). Les annonces du GPS baissent la radio le temps de parler.
 */
object Radio {

    class Station(val id: String, val name: String, val url: String)

    /** Flux vérifiés depuis l'annuaire radio-browser (déc. 2026). */
    val stations = listOf(
        Station("vinci_cote_azur", "VINCI Autoroutes · Côte d'Azur (A8)", "http://str0.creacast.com/radio_vinci_autoroutes_7"),
        Station("vinci_alpes_provence", "VINCI Autoroutes · Alpes Provence (A8, A50, A51, A57)", "http://str0.creacast.com/radio_vinci_autoroutes_6"),
        Station("vinci_rhone", "VINCI Autoroutes · Auvergne Vallée du Rhône (A7, A9 nord, A89)", "http://str0.creacast.com/radio_vinci_autoroutes_5"),
        Station("vinci_languedoc", "VINCI Autoroutes · Languedoc Roussillon (A9, A61, A75)", "http://str0.creacast.com/radio_vinci_autoroutes_4"),
        Station("vinci_sud_ouest", "VINCI Autoroutes · Sud Ouest (A62, A63, A64)", "http://str0.creacast.com/radio_vinci_autoroutes_3"),
        Station("vinci_ouest_centre", "VINCI Autoroutes · Ouest Centre (A10, A11, A71, A85)", "https://sc.creacast.com/rva-cofiroute-1"),
        Station("aprr_sud", "Autoroute Info · Alpes (A41, A43, A48, A40)", "https://media.autorouteinfo.fr/direct_sud.mp3"),
        Station("aprr_nord", "Autoroute Info · Bourgogne, Est (A6, A31, A36, A39)", "http://media.autorouteinfo.fr:8000/direct_nord.mp3"),
        Station("sanef_idf", "Sanef 107.7 · Île-de-France, Nord, Normandie", "https://sanef.ice.infomaniak.ch/sanef1077-idf.mp3"),
        Station("sanef_est", "Sanef 107.7 · Est (A4, A26)", "https://sanef.ice.infomaniak.ch/sanef1077-est.mp3"),
    )

    /** RMC en direct, lancée par le bouton musique du téléphone (hors liste des stations 107.7). */
    val rmc = Station("rmc", "RMC en direct", "https://audio.bfmtv.com/rmcradio_128.mp3")

    fun playRmc() {
        stoppedByUser = false
        startedAuto = false
        start(rmc)
    }

    /** Station de la région où l'on roule (découpage approximatif des réseaux). */
    fun stationFor(lat: Double, lon: Double): Station {
        val id = when {
            lat < 44.4 && lon >= 6.55 -> "vinci_cote_azur"
            lat < 44.8 && lon >= 5.2 -> "vinci_alpes_provence"
            lat < 44.4 && lon >= 1.9 -> "vinci_languedoc"
            lat < 45.4 && lon < 1.9 -> "vinci_sud_ouest"
            lat < 46.2 && lon >= 5.3 -> "aprr_sud"
            lat < 46.3 && lon >= 2.6 -> "vinci_rhone"
            lat < 48.3 && lon < 2.6 -> "vinci_ouest_centre"
            lat >= 48.3 && lon >= 3.6 -> "sanef_est"
            lat >= 48.3 -> "sanef_idf"
            else -> "aprr_nord"
        }
        return stations.first { it.id == id }
    }

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    var current: Station? = null; private set
    val playing: Boolean get() = player != null
    /** Lancée toute seule à l'entrée sur l'autoroute (et donc arrêtée à la sortie). */
    private var startedAuto = false
    /** Coupée à la main sur l'autoroute : on ne la relance pas avant la prochaine autoroute. */
    private var stoppedByUser = false
    private var retries = 0
    var listener: (() -> Unit)? = null

    fun init(context: Context) {
        if (!::app.isInitialized) app = context.applicationContext
    }

    private fun chosen(): Station? {
        val s = Nav.settings.radioStation
        if (s != "auto") stations.firstOrNull { it.id == s }?.let { return it }
        val loc = Nav.lastLocation ?: return stations.first()
        return stationFor(loc.latitude, loc.longitude)
    }

    /** Bouton radio : lecture ou arrêt. */
    fun toggle(): Boolean {
        if (playing) {
            stop()
            stoppedByUser = Highway.onMotorway
        } else {
            stoppedByUser = false
            startedAuto = false
            start()
        }
        return playing
    }

    fun onMotorwayChanged(onMotorway: Boolean) {
        if (!::app.isInitialized) return
        if (onMotorway) {
            if (Nav.settings.radioMode == "auto" && !playing && !stoppedByUser) {
                startedAuto = true
                start()
                Nav.message("📻 Autoroute : ${current?.name ?: "radio 107.7"}")
            }
        } else {
            stoppedByUser = false
            if (startedAuto && playing) stop()
            startedAuto = false
        }
    }

    /** Plus de carte ni de guidage : la radio lancée toute seule s'arrête aussi. */
    fun stopIfAuto() {
        if (::app.isInitialized && startedAuto && playing) stop()
    }

    /** Région changée en roulant (mode automatique) : on passe à la bonne station. */
    fun maybeSwitchRegion() {
        if (!playing || Nav.settings.radioStation != "auto" || current?.id == rmc.id) return
        val want = chosen() ?: return
        if (want.id != current?.id) start()
    }

    fun start(station: Station? = chosen()) {
        val st = station ?: return
        release()
        current = st
        if (!requestFocus()) {
            Nav.message("Radio : le son est pris par une autre appli")
            current = null
            return
        }
        try {
            val p = MediaPlayer()
            p.setAudioAttributes(attributes)
            p.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
            p.setDataSource(st.url)
            p.setOnPreparedListener { it.start(); retries = 0; notifyChanged() }
            p.setOnErrorListener { _, _, _ ->
                retryLater(st)
                true
            }
            // Flux coupé (tunnel, zone blanche) : on relance
            p.setOnCompletionListener { retryLater(st) }
            player = p
            p.prepareAsync()
        } catch (e: Exception) {
            Nav.message("Radio indisponible : ${e.message}")
            stop()
        }
        notifyChanged()
    }

    private fun retryLater(st: Station) {
        release()
        if (retries++ >= 5) {
            Nav.message("${st.name} : pas de réseau, lecture arrêtée")
            stop()
            return
        }
        main.postDelayed({ if (current?.id == st.id && player == null) start(st) }, 5_000L * retries)
    }

    fun stop() {
        release()
        current = null
        startedAuto = false
        retries = 0
        abandonFocus()
        notifyChanged()
    }

    private fun release() {
        player?.let { p ->
            try { p.stop() } catch (e: Exception) {}
            p.release()
        }
        player = null
    }

    private fun notifyChanged() = main.post { listener?.invoke() }

    // ---------- Priorité audio ----------

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> main.post { stop() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> player?.setVolume(0.12f, 0.12f)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> player?.setVolume(0f, 0f)
            AudioManager.AUDIOFOCUS_GAIN -> player?.setVolume(1f, 1f)
        }
    }

    private fun requestFocus(): Boolean {
        if (focus != null) return true
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
        val ok = am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (ok) focus = req
        return ok
    }

    private fun abandonFocus() {
        val req = focus ?: return
        (app.getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(req)
        focus = null
    }
}
