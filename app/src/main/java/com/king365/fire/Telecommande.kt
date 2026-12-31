package com.king365.fire

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Télécommande vocale : l'appli iPhone, sur le même Wi-Fi, envoie la phrase dictée et la télé l'exécute.
 *
 * Seul un téléphone connecté au même abonnement est accepté : la télé envoie un nombre au hasard, le téléphone
 * signe sa phrase avec. L'abonnement lui-même ne circule jamais.
 */
object Telecommande {
    private const val PORT = 47365
    private const val TYPE = "_falkeniptv._tcp."

    @Volatile private var server: ServerSocket? = null
    private var nsd: NsdManager? = null
    private var listener: NsdManager.RegistrationListener? = null

    /// Remplis par les écrans quand ils sont affichés
    @Volatile var nav: Navigator? = null
    @Volatile var lecteur: ((String) -> Unit)? = null
    @Volatile var ouvrir: ((PlayItem) -> Unit)? = null

    @Volatile private var wanted = false

    fun start(context: Context) {
        wanted = true
        val app = context.applicationContext
        // Hors de l'écran : l'ouverture du réseau peut prendre un instant
        Thread { open(app) }.start()
    }

    @Synchronized
    private fun open(context: Context) {
        if (!wanted || server != null) return
        val s = runCatching { ServerSocket(PORT) }.recoverCatching { ServerSocket(0) }.getOrNull() ?: return
        server = s
        Thread {
            while (!s.isClosed) {
                val client = runCatching { s.accept() }.getOrNull() ?: continue
                Thread { runCatching { client.use { serve(it) } } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
        runCatching {
            val name = android.provider.Settings.Global.getString(context.contentResolver, "device_name") ?: "Télé"
            val info = NsdServiceInfo().apply { serviceName = name.take(40); serviceType = TYPE; port = s.localPort }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo) {}
                override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Journal.log("Télécommande : annonce refusée ($code)") }
                override fun onServiceUnregistered(i: NsdServiceInfo) {}
                override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
            }
            nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
            listener = l
            nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        }
    }

    fun stop() {
        wanted = false
        Thread { close() }.start()
    }

    @Synchronized
    private fun close() {
        if (wanted) return
        listener?.let { l -> runCatching { nsd?.unregisterService(l) } }
        listener = null
        runCatching { server?.close() }
        server = null
    }

    /// Adresse à taper sur le téléphone s'il ne trouve pas la télé tout seul
    fun address(): String? = runCatching {
        val ip = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        val port = server?.localPort
        if (ip == null || port == null) null else if (port == PORT) ip else "$ip:$port"
    }.getOrNull()

    private fun secret(): ByteArray {
        val text = if (Session.isM3U) "m3u|${Prefs.m3uUrl.trim()}" else "xtream|${Prefs.username.trim()}|${Prefs.password.trim()}"
        return MessageDigest.getInstance("SHA-256").digest("falken-telecommande|$text".toByteArray())
    }

    private fun serve(client: Socket) {
        client.soTimeout = 15_000
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val out = client.getOutputStream()
        out.write("$nonce\n".toByteArray()); out.flush()
        // « signature phrase-en-base64 »
        val line = StringBuilder()
        val input = client.getInputStream()
        while (line.length < 2_000) {
            val c = input.read()
            if (c < 0) return
            if (c == '\n'.code) break
            line.append(c.toChar())
        }
        val parts = line.toString().trim().split(' ')
        val phrase = parts.getOrNull(1)?.let { runCatching { android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }.getOrNull() } ?: return
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret(), "HmacSHA256")) }
        val expected = mac.doFinal("$nonce|".toByteArray() + phrase).joinToString("") { "%02x".format(it) }
        val answer = if (!MessageDigest.isEqual(expected.toByteArray(), parts[0].toByteArray())) {
            "KO Le téléphone et la télé n'ont pas le même abonnement."
        } else runCatching { runBlocking { withTimeout(25_000) { execute(String(phrase)) } } }
            .getOrElse { "KO La télé n'a pas réussi : réessaie." }
        Journal.log("Téléphone : « ${String(phrase).take(40)} » → ${answer.drop(3).take(60)}")
        out.write("${answer.replace('\n', ' ')}\n".toByteArray()); out.flush()
    }

    private suspend fun execute(phrase: String): String {
        val nav = nav ?: return "KO Ouvre d'abord l'accueil de Falken IPTV sur la télé."
        when (val o = Ordres.comprendre(phrase)) {
            null -> return "KO Je n'ai pas compris."
            is Ordre.Lecteur -> return withContext(Dispatchers.Main) {
                lecteur?.let { it(o.action); "OK ${o.action.replaceFirstChar { c -> c.uppercase() }}" } ?: "KO Aucune vidéo en cours sur la télé."
            }
            Ordre.Accueil -> return withContext(Dispatchers.Main) { nav.home(); "OK Accueil" }
            Ordre.Retour -> return withContext(Dispatchers.Main) { nav.back(); "OK Retour" }
            is Ordre.Titre -> {
                if (o.genre == null || o.genre == "chaine") {
                    Session.ensureLive()
                    val locked = Session.liveCategories.filter { Prefs.isLocked(it.name) }.map { it.id }.toSet()
                    val list = Session.liveChannels.filter { it.categoryId !in locked }
                    val i = Ordres.chaine(o.texte, list.map { it.name }, XmlTv::simplify) { Prefs.isFavorite(list[it].url ?: list[it].id) }
                    if (i >= 0) {
                        val ch = list[i]
                        val item = liveItemFor(ch, list.filter { it.categoryId == ch.categoryId }.distinctBy { it.id })
                        return withContext(Dispatchers.Main) { play(nav, item); "OK ${ch.name}" }
                    }
                    if (o.genre == "chaine") return "KO Chaîne « ${o.texte} » introuvable."
                }
                return title(nav, o)
            }
        }
    }

    private suspend fun title(nav: Navigator, o: Ordre.Titre): String {
        Session.ensureVod()
        val lockedMovies = Session.vodCategories.filter { Prefs.isLocked(it.name) }.map { it.id }.toSet()
        val lockedSeries = Session.seriesCategories.filter { Prefs.isLocked(it.name) }.map { it.id }.toSet()
        val movies = if (o.genre == "serie") emptyList() else Session.allMovies.orEmpty().filter { it.categoryId !in lockedMovies }
        val series = if (o.genre == "film") emptyList() else Session.allSeries.orEmpty().filter { it.categoryId !in lockedSeries }
        val m = Ordres.titre(o.texte, movies.map { it.name })
        val s = Ordres.titre(o.texte, series.map { it.name })
        return withContext(Dispatchers.Main) {
            when {
                // Titre exact d'une série, et pas d'un film
                s != null && (m == null || (s.second && !m.second)) -> {
                    leavePlayer(nav); nav.go(Screen.SeriesDetail(series[s.first])); "OK Série ${series[s.first].name}"
                }
                m != null && m.second -> {
                    val movie = movies[m.first]
                    val key = "movie-${movie.id}"
                    val url = Session.api?.movieUrl(movie) ?: return@withContext "KO Film indisponible."
                    play(nav, PlayItem(movie.name, url, resumeKey = key, startAt = Prefs.progress(key)?.position, image = movie.icon))
                    "OK Film ${movie.name}"
                }
                // Titre approchant : on ouvre la fiche, sans lancer
                m != null -> { leavePlayer(nav); nav.go(Screen.MovieDetail(movies[m.first])); "OK Fiche de ${movies[m.first].name}" }
                else -> "KO Rien trouvé pour « ${o.texte} »."
            }
        }
    }

    /// Une vidéo tourne déjà : on change dans le même lecteur (une seule connexion au fournisseur)
    private fun play(nav: Navigator, item: PlayItem) {
        ouvrir?.let { it(item); return }
        nav.go(Screen.Play(item))
    }

    private fun leavePlayer(nav: Navigator) { if (nav.current is Screen.Play) nav.back() }
}
