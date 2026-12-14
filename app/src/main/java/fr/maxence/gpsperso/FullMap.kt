package fr.maxence.gpsperso

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Carte complète France + Espagne hors ligne : un seul fichier PMTiles (OpenStreetMap, zoom 0 à 14)
 * fabriqué par le workflow « Fabriquer la carte » et publié dans la release carte-fr-es.
 * Il est découpé en morceaux de moins de 2 Go (limite GitHub) que l'appli recolle au fil du
 * téléchargement, avec reprise là où elle s'était arrêtée. Polices, icônes et styles viennent à part
 * (carte-extras.zip). Une fois installée, la carte s'affiche sans aucun réseau.
 */
object FullMap {
    private const val USER_AGENT = "GPSPerso/0.1 (application personnelle Android)"

    @Volatile var running = false
        private set
    @Volatile var doneBytes = 0L
        private set
    @Volatile var totalBytes = 0L
        private set
    @Volatile var status = ""
        private set
    @Volatile private var cancel = false

    /** Appelé sur le fil principal quand la carte vient d'être installée (pour recharger le style). */
    var onReady: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val styleCache = HashMap<Boolean, String>()

    fun dir(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "carte")
    /** Carte installée et complète (même si l'utilisateur l'a désactivée). */
    fun installed(ctx: Context): Boolean = MAP.isInstalled(ctx)

    /** Date de la carte installée (AAAA-MM-JJ), ou null. */
    fun installedDate(ctx: Context): String? = MAP.date(ctx)

    fun installedBytes(ctx: Context): Long = MAP.bytes(ctx) + ROUTING.bytes(ctx)

    fun partialBytes(ctx: Context): Long = MAP.partialBytes(ctx) + ROUTING.partialBytes(ctx)

    /**
     * Style MapLibre (JSON) qui lit la carte locale, ou null si elle n'est pas installée ou désactivée :
     * l'appelant garde alors le style en ligne d'OpenFreeMap.
     */
    fun styleJson(ctx: Context, dark: Boolean): String? {
        if (!Settings(ctx).useFullMap || !installed(ctx)) return null
        styleCache[dark]?.let { return it }
        val f = File(dir(ctx), "styles/${if (dark) "dark" else "liberty"}.json")
        if (!f.exists()) return null
        val json = try { f.readText().replace("{DIR}", dir(ctx).absolutePath) } catch (e: Exception) { return null }
        styleCache[dark] = json
        return json
    }

    fun start(ctx: Context, allowMobile: Boolean) {
        if (running) return
        Settings(ctx).fullMapAllowMobile = allowMobile
        try {
            ctx.startForegroundService(Intent(ctx, MapDownloadService::class.java))
        } catch (e: Exception) {
            status = "Téléchargement refusé par Android : rouvrez l'appli et réessayez"
        }
    }

    fun stop() { cancel = true }

    fun delete(ctx: Context) {
        cancel = true
        styleCache.clear()
        OfflineRouter.reset()
        dir(ctx).deleteRecursively()
        doneBytes = 0; totalBytes = 0; status = ""
    }

    fun formatSize(bytes: Long): String =
        if (bytes >= 1_000_000_000L) String.format(Locale.FRANCE, "%.1f Go", bytes / 1e9)
        else String.format(Locale.FRANCE, "%.0f Mo", bytes / 1e6)

    /**
     * Téléchargement complet (dans le service, fil d'arrière-plan) : la carte, puis le graphe
     * d'itinéraires (s'il est publié). progress(fait, total) sur l'ensemble.
     */
    internal fun run(ctx: Context, progress: (Long, Long) -> Unit): String? {
        running = true
        cancel = false
        try {
            val d = dir(ctx).apply { mkdirs() }
            status = "Recherche de la carte…"
            val packs = ArrayList<Pair<Pack, JSONObject>>()
            for (pack in listOf(MAP, ROUTING)) {
                val m = try {
                    JSONObject(String(fetch(pack.base + pack.manifest), Charsets.UTF_8))
                } catch (e: IOException) {
                    if (pack === MAP) throw e else null // graphe pas encore publié : la carte seule
                } ?: continue
                if (pack.isInstalled(ctx) && pack.version(ctx) == versionOf(m)) continue
                packs += pack to m
            }
            if (packs.isEmpty()) {
                status = "Déjà à jour"
                return null
            }
            totalBytes = packs.sumOf { (_, m) -> m.getLong("total") + (m.optJSONObject("extras")?.getLong("size") ?: 0L) }
            doneBytes = 0
            val need = totalBytes - packs.sumOf { (p, m) -> p.partialBytes(ctx, versionOf(m)) } + 300_000_000L
            if (d.usableSpace < need) {
                return "Pas assez de place : il faut ${formatSize(need)} libres (${formatSize(d.usableSpace)} disponibles)"
            }
            for ((pack, m) in packs) {
                val before = doneBytes
                downloadPack(ctx, pack, m) { done -> doneBytes = before + done; progress(doneBytes, totalBytes) }
                if (pack === MAP) { styleCache.clear(); main.post { onReady?.invoke() } }
                if (pack === ROUTING) OfflineRouter.reset()
            }
            status = ""
            return null
        } catch (e: Exception) {
            return if (cancel) "Téléchargement mis en pause" else (e.message ?: e.javaClass.simpleName)
        } finally {
            running = false
        }
    }

    /** Un fichier découpé en morceaux dans une release GitHub, recollé sur le téléphone avec reprise. */
    class Pack(val label: String, tag: String, val manifest: String, val fileName: String) {
        val base = "https://github.com/maxencedevos83/gps-perso/releases/download/$tag/"
        fun file(ctx: Context) = File(FullMap.dir(ctx), fileName)
        fun partial(ctx: Context) = File(FullMap.dir(ctx), "$fileName.tmp")
        fun ok(ctx: Context) = File(FullMap.dir(ctx), "$fileName.ok")
        fun pending(ctx: Context) = File(FullMap.dir(ctx), "$fileName.en-cours")
        fun isInstalled(ctx: Context) = ok(ctx).exists() && file(ctx).exists()
        fun date(ctx: Context): String? = try { JSONObject(ok(ctx).readText()).optString("date").ifBlank { null } } catch (e: Exception) { null }
        fun version(ctx: Context): String? = try { JSONObject(ok(ctx).readText()).optString("version").ifBlank { null } } catch (e: Exception) { null }
        fun bytes(ctx: Context): Long = if (isInstalled(ctx)) file(ctx).length() else 0L
        fun partialBytes(ctx: Context, date: String? = null): Long {
            val f = partial(ctx)
            if (!f.exists()) return 0L
            if (date != null && (try { pending(ctx).readText() } catch (e: Exception) { "" }) != date) return 0L
            return f.length()
        }
    }

    /**
     * Identifiant d'une fabrication : date + nom du premier morceau (qui contient le numéro de la
     * fabrication). Deux fabrications du même jour ne sont donc jamais recollées ensemble.
     */
    private fun versionOf(m: JSONObject): String =
        m.optString("date") + "|" + (m.optJSONArray("parts")?.optJSONObject(0)?.optString("name") ?: "")

    val MAP = Pack("Carte", "carte-fr-es", "carte.json", "fr-es.pmtiles")
    val ROUTING = Pack("Itinéraires", "routage-fr-es", "routage.json", "valhalla.tar")

    private fun downloadPack(ctx: Context, pack: Pack, m: JSONObject, progress: (Long) -> Unit) {
        val date = m.optString("date")
        val version = versionOf(m)
        val parts = m.getJSONArray("parts")
        // Morceau commencé d'une autre version : on repart de zéro.
        if ((try { pack.pending(ctx).readText() } catch (e: Exception) { "" }) != version) pack.partial(ctx).delete()
        pack.pending(ctx).writeText(version)

        var extrasSize = 0L
        m.optJSONObject("extras")?.let { extras ->
            status = "Polices et styles…"
            val zip = File(dir(ctx), "extras.zip")
            zip.delete()
            download(ctx, pack.base + extras.getString("name"), zip, 0L) { }
            unzip(zip, dir(ctx))
            zip.delete()
            extrasSize = extras.getLong("size")
        }
        val out = pack.partial(ctx)
        var start = 0L
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            val size = p.getLong("size")
            val have = (out.length() - start).coerceIn(0L, size)
            if (have < size) {
                status = "${pack.label} : morceau ${i + 1} sur ${parts.length()}"
                val offset = start
                download(ctx, pack.base + p.getString("name"), out, have) { written -> progress(extrasSize + offset + written) }
            }
            start += size
            if (out.length() != start) throw IOException("${pack.label} : morceau ${i + 1} incomplet")
        }
        if (out.length() != m.getLong("total")) throw IOException("${pack.label} : taille finale inattendue")
        pack.file(ctx).delete()
        if (!out.renameTo(pack.file(ctx))) throw IOException("${pack.label} : impossible de finaliser le fichier")
        pack.ok(ctx).writeText(JSONObject().put("date", date).put("version", version).put("size", pack.file(ctx).length()).toString())
        pack.pending(ctx).delete()
    }

    private fun fetch(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", USER_AGENT)
            if (conn.responseCode !in 200..299) throw IOException("Carte introuvable sur GitHub (HTTP ${conn.responseCode})")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Télécharge url dans target à partir de offset octets (en-tête Range), en ajoutant à la fin du fichier.
     * Réessaie en cas de coupure. written(octets déjà écrits pour cette url).
     */
    private fun download(ctx: Context, url: String, target: File, offset: Long, written: (Long) -> Unit) {
        val base = target.length() - offset
        var tries = 0
        while (true) {
            if (cancel) throw IOException("pause")
            if (!Settings(ctx).fullMapAllowMobile && isMetered(ctx)) {
                status = "En attente du Wi-Fi"
                throw IOException("En attente du Wi-Fi (ou autorisez les données mobiles)")
            }
            val have = target.length() - base
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                conn.setRequestProperty("User-Agent", USER_AGENT)
                if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
                val code = conn.responseCode
                if (code == 416) return // déjà complet
                if (have > 0 && code != 206) throw IOException("Reprise refusée par le serveur (HTTP $code)")
                if (code !in 200..299) throw IOException("HTTP $code")
                var count = have
                var lastReport = 0L
                FileOutputStream(target, true).use { fos ->
                    conn.inputStream.use { input ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            if (cancel) throw IOException("pause")
                            val n = input.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            count += n
                            if (count - lastReport > 8_000_000) { lastReport = count; written(count) }
                        }
                    }
                }
                written(count)
                return
            } catch (e: IOException) {
                if (cancel || e.message?.startsWith("En attente") == true || e.message?.startsWith("Reprise") == true) throw e
                if (++tries > 8) throw e
                status = "Connexion coupée, nouvel essai…"
                Thread.sleep(minOf(60_000L, 3_000L * tries * tries))
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun isMetered(ctx: Context): Boolean = try {
        ctx.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
    } catch (e: Exception) { false }

    private fun unzip(zip: File, dest: File) {
        val root = dest.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                val f = File(dest, entry.name)
                if (!f.canonicalPath.startsWith(root)) continue
                if (entry.isDirectory) { f.mkdirs(); continue }
                f.parentFile?.mkdirs()
                f.outputStream().use { zin.copyTo(it) }
            }
        }
    }
}

/** Service de premier plan : le téléchargement de plusieurs Go continue écran éteint ou appli fermée. */
class MapDownloadService : Service() {
    companion object {
        private const val CHANNEL = "carte"
        private const val NOTIF_ID = 43
        private const val ACTION_PAUSE = "fr.maxence.gpsperso.PAUSE_CARTE"
    }

    private val pool = Bg.pool("carte")
    private var wake: PowerManager.WakeLock? = null
    private var lastPercent = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Téléchargement de la carte", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            FullMap.stop()
            return START_NOT_STICKY
        }
        val n = build("Carte France + Espagne", "Préparation…", -1)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTIF_ID, n)
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (FullMap.running) return START_NOT_STICKY
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gpsperso:carte").apply { acquire(6 * 3600_000L) }
        pool.execute {
            val error = FullMap.run(this) { done, total ->
                val pct = if (total > 0) (done * 100 / total).toInt() else 0
                if (pct != lastPercent) {
                    lastPercent = pct
                    notifyNow(build("Carte France + Espagne · $pct %", "${FullMap.formatSize(done)} sur ${FullMap.formatSize(total)}", pct))
                }
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            notifyNow(
                if (error == null) build("Carte France + Espagne installée", "Elle s'affiche maintenant sans réseau", null)
                else build("Carte : téléchargement interrompu", "$error · relancez-le depuis Cartes hors ligne, il reprendra où il s'est arrêté", null)
            )
            try { wake?.release() } catch (e: Exception) { }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { wake?.takeIf { it.isHeld }?.release() } catch (e: Exception) { }
        super.onDestroy()
    }

    private fun notifyNow(n: Notification) {
        try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n) } catch (e: Exception) { }
    }

    /** percent : -1 = indéterminé, null = pas de barre (terminé). */
    private fun build(title: String, text: String, percent: Int?): Notification {
        val open = PendingIntent.getActivity(this, 0, Nav.launchIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
        if (percent != null) {
            val pause = PendingIntent.getService(this, 2, Intent(this, MapDownloadService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE)
            b.setOngoing(true)
                .setProgress(100, percent.coerceAtLeast(0), percent < 0)
                .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Pause", pause).build())
        } else {
            b.setAutoCancel(true)
        }
        return b.build()
    }
}
