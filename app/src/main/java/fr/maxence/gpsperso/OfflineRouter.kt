package fr.maxence.gpsperso

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.valhalla.valhalla.Valhalla
import com.valhalla.valhalla.config.ValhallaConfigFactory
import com.valhalla.valhalla.config.ValhallaConfigManager
import org.json.JSONObject
import java.io.File

/**
 * Itinéraires sans réseau : le même moteur Valhalla que le serveur en ligne, mais sur le téléphone,
 * avec le graphe France + Espagne téléchargé dans Cartes hors ligne (valhalla.tar). Les requêtes et
 * les réponses sont identiques (JSON Valhalla), donc tout le reste du guidage fonctionne pareil.
 */
object OfflineRouter {
    private lateinit var app: Context
    private var engine: Valhalla? = null
    private val lock = Any()

    fun init(ctx: Context) { app = ctx.applicationContext }

    /** Graphe téléchargé et prêt. */
    val available: Boolean
        get() = ::app.isInitialized && FullMap.ROUTING.isInstalled(app)

    /** Aucun réseau utilisable : inutile d'essayer le serveur en ligne. */
    val offline: Boolean
        get() = try {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) { false }

    /** action : "route" ou "trace_attributes". Renvoie la réponse JSON brute de Valhalla. */
    fun request(action: String, body: String): String = synchronized(lock) {
        val v = engine ?: open().also { engine = it }
        when (action) {
            "trace_attributes" -> v.traceAttributesRaw(body)
            else -> v.routeRaw(body)
        }
    }

    /** À appeler quand le graphe change (téléchargé ou supprimé). */
    fun reset() = synchronized(lock) {
        try { engine?.close() } catch (e: Exception) { }
        engine = null
    }

    private fun open(): Valhalla {
        val tar = FullMap.ROUTING.file(app).absolutePath
        // Configuration par défaut de la bibliothèque, pointée sur le graphe, avec un cache mémoire
        // raisonnable pour un téléphone (1 Go par défaut côté serveur).
        val manager = ValhallaConfigManager(app)
        manager.writeConfig(ValhallaConfigFactory.usingTileExtract(tar))
        val file = File(manager.getAbsolutePath())
        try {
            val json = JSONObject(file.readText())
            json.optJSONObject("mjolnir")?.apply {
                put("max_cache_size", 150_000_000L)
                put("tile_extract", tar)
                remove("tile_url")
            }
            file.writeText(json.toString())
        } catch (e: Exception) { }
        return Valhalla(file.absolutePath)
    }
}
