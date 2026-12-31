package com.king365.fire

import android.content.Context
import android.util.Xml
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * Guide de secours au format XMLTV.
 * Utilisé quand le fournisseur répond « [] » aux demandes de programmes par chaîne :
 * 1) le guide complet du fournisseur (xmltv.php), 2) sinon le guide public français xmltvfr.fr.
 * Le fichier est lu au fil de l'eau et seules les chaînes de l'abonnement sont gardées.
 */
object XmlTv {
    private const val PUBLIC_FR = "https://xmltvfr.fr/xmltv/xmltv.xml.gz"
    private const val REFRESH_MS = 6 * 3_600_000L

    private val lock = Mutex()
    private var loadedAt = 0L
    /// Programmes par identifiant de chaîne XMLTV
    private var byId: Map<String, List<Programme>> = emptyMap()
    /// Nom simplifié → identifiant XMLTV
    private var byName: Map<String, String> = emptyMap()
    var status = ""
        private set

    fun clear() { loadedAt = 0L }

    // ----- Historique : les programmes passés restent connus pour le replay -----
    // Le guide public ne contient que les jours à venir : en le gardant chaque jour sur la Fire TV,
    // le replay retrouve au fil des jours le vrai nom des émissions passées (15 jours gardés).
    private var historyFile: File? = null

    fun init(context: Context) {
        historyFile = File(context.filesDir, "guide-historique.txt")
    }

    /// Mémoire : le guide gardait 15 jours et tous les résumés de toutes les chaînes, et grossissait chaque jour.
    /// Les petites clés Fire TV n'avaient plus de place et l'appli se fermait pendant une chaîne.
    private const val MAX_PROGRAMMES = 60_000
    private const val MAX_DESC = 300

    /// Résumé utile : émissions en cours ou à venir dans la journée
    private fun usefulDesc(desc: String?, start: Long, stop: Long, now: Long): String? =
        if (desc != null && stop > now - 2 * 3_600_000L && start < now + 24 * 3_600_000L) desc.take(MAX_DESC) else null

    /// Une ligne par émission passée : chaîne, début, fin, heure du serveur, titre
    private fun oldLine(line: String): Pair<String, Programme>? {
        val f = line.split('\t')
        if (f.size < 5) return null
        return f[0] to Programme(f[4], null, f[1].toLongOrNull() ?: return null, f[2].toLongOrNull() ?: return null, f[3], true)
    }

    /// Lit l'historique au fil de l'eau (jamais tout le fichier en mémoire)
    private fun readHistory(accept: (String, Programme) -> Unit) {
        val f = historyFile ?: return
        if (f.exists()) runCatching {
            f.bufferedReader().useLines { lines -> lines.forEach { l -> oldLine(l)?.let { (id, p) -> accept(id, p) } } }
        }
        // Ancien format : repris une fois, puis supprimé
        val old = File(f.parentFile, "guide-historique.json")
        if (old.exists()) {
            runCatching {
                android.util.JsonReader(old.bufferedReader()).use { j ->
                    j.beginObject()
                    while (j.hasNext()) {
                        val id = j.nextName()
                        j.beginArray()
                        while (j.hasNext()) {
                            j.beginArray()
                            val start = j.nextLong(); val stop = j.nextLong(); val title = j.nextString()
                            j.skipValue()
                            val server = j.nextString()
                            while (j.hasNext()) j.skipValue()
                            j.endArray()
                            accept(id, Programme(title, null, start, stop, server, true))
                        }
                        j.endArray()
                    }
                }
            }
            old.delete()
        }
    }

    private fun writeHistory(data: Map<String, List<Programme>>, past: Map<String, Int>) {
        val f = historyFile ?: return
        val tmp = File(f.parentFile, f.name + ".tmp")
        runCatching {
            tmp.bufferedWriter().use { w ->
                for ((id, list) in data) {
                    if (id !in past) continue
                    for (p in list) {
                        w.append(id).append('\t').append(p.start.toString()).append('\t').append(p.stop.toString()).append('\t')
                            .append(p.serverStart).append('\t').append(p.title.replace('\t', ' ').replace('\n', ' ')).append('\n')
                    }
                }
            }
            tmp.renameTo(f)
        }
    }

    /// Nouveau guide + émissions passées des chaînes qui ont le replay (`past` : jours de replay par chaîne)
    private fun merge(fresh: Map<String, List<Programme>>, past: Map<String, Int>): Map<String, List<Programme>> {
        val now = System.currentTimeMillis()
        val known = HashMap<String, HashSet<Long>>()
        val result = HashMap<String, ArrayList<Programme>>()
        var total = 0
        for ((id, list) in fresh) {
            result[id] = ArrayList(list)
            total += list.size
            if (id in past) known[id] = list.mapTo(HashSet()) { it.start }
        }
        readHistory { id, p ->
            val days = past[id]
            if (days != null && total < MAX_PROGRAMMES && p.stop > now - days * 86_400_000L && p.start < now &&
                known.getOrPut(id) { HashSet() }.add(p.start)
            ) {
                result.getOrPut(id) { ArrayList() }.add(p)
                total++
            }
        }
        return result.mapValues { (_, l) -> l.sortedBy { it.start } }
    }

    /// « TF1 HD », « FR: TF1 FHD », « TF1.fr » → « tf1 »
    fun simplify(name: String): String {
        var n = Normalizer.normalize(name.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
        n = n.replace(Regex("^\\s*\\|?[a-z]{2,3}\\s*[:|\\-]\\s*"), "")   // « FR: », « FR | »
            .replace(Regex("\\.(fr|be|ch|ca|uk|com)$"), "")
            .replace(Regex("\\b(fhd|uhd|hd|sd|4k|hevc|h265|h264|1080p?|720p?|backup|direct|live)\\b"), " ")
            .replace("+", "plus")
            .replace(Regex("[^a-z0-9]"), "")
        return n
    }

    /// Programmes d'une chaîne (charge le guide si besoin)
    suspend fun forChannel(channel: LiveChannel): List<Programme> {
        ensure()
        channel.epgId?.let { id -> byId[id]?.let { return it } }
        val key = byName[simplify(channel.name)]
            ?: byId.keys.firstOrNull { simplify(it) == simplify(channel.name) } ?: return emptyList()
        return byId[key] ?: emptyList()
    }

    /// Le téléchargement tourne à part : quitter le guide ou faire défiler ne l'interrompt plus
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Deferred<Unit>? = null

    private suspend fun ensure() {
        if (System.currentTimeMillis() - loadedAt < REFRESH_MS) return
        val running = lock.withLock {
            if (System.currentTimeMillis() - loadedAt < REFRESH_MS) return
            job?.takeIf { it.isActive } ?: scope.async { download() }.also { job = it }
        }
        running.await()
    }

    private fun download() {
        val channels = Session.liveChannels
        if (channels.isEmpty()) return
        val wantedIds = channels.mapNotNull { it.epgId }.toHashSet()
        val wantedNames = channels.map { simplify(it.name) }.filter { it.isNotEmpty() }.toHashSet()
        // Seules les chaînes avec replay ont besoin des jours passés
        val archive = HashMap<String, Int>()
        for (c in channels) if (c.hasArchive) {
            val days = c.archiveDays.coerceIn(1, 15)
            for (k in listOfNotNull(c.epgId, "nom:" + simplify(c.name))) archive[k] = maxOf(archive[k] ?: 0, days)
        }
        val sources = listOfNotNull(Session.api?.xmltvUrl()?.let { "fournisseur" to it }, "xmltvfr.fr" to PUBLIC_FR)
        val failures = ArrayList<String>()
        for ((label, source) in sources) {
            status = "Chargement du guide complet ($label)…"
            val result = runCatching { load(source, wantedIds, wantedNames, archive) }
            val programmes = result.getOrNull()?.first.orEmpty()
            if (programmes.isNotEmpty()) {
                val past = result.getOrNull()?.third.orEmpty()
                val merged = merge(programmes, past)
                writeHistory(merged, past)
                byId = merged
                byName = result.getOrNull()?.second.orEmpty()
                loadedAt = System.currentTimeMillis()
                status = "Guide complet : ${programmes.size} chaînes ($label)"
                return
            }
            failures += "$label : " + (result.exceptionOrNull()?.let { friendlyMessage(it) } ?: "aucune chaîne reconnue")
        }
        status = "Guide complet indisponible · " + failures.joinToString(" · ")
        if (byId.isEmpty()) {
            val all = HashMap<String, ArrayList<Programme>>()
            var total = 0
            readHistory { id, p -> if (total < MAX_PROGRAMMES) { all.getOrPut(id) { ArrayList() }.add(p); total++ } }
            byId = all
        }
        loadedAt = System.currentTimeMillis() - REFRESH_MS + 10 * 60_000 // nouvel essai dans 10 min
    }

    private fun open(start: String): Pair<HttpURLConnection, InputStream> {
        var url = URL(start)
        repeat(6) {
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", Http.userAgent)
            conn.setRequestProperty("Accept-Encoding", "gzip")
            val code = conn.responseCode
            if (code in 300..399) {
                url = URL(url, conn.getHeaderField("Location") ?: throw HttpException(code))
                conn.disconnect()
                return@repeat
            }
            if (code !in 200..299) { conn.disconnect(); throw HttpException(code) }
            val raw = BufferedInputStream(conn.inputStream, 64 * 1024)
            // Fichier compressé (.gz) ou réponse gzip : on le reconnaît à ses deux premiers octets
            raw.mark(2)
            val gz = raw.read() == 0x1f && raw.read() == 0x8b
            raw.reset()
            return conn to (if (gz) GZIPInputStream(raw, 64 * 1024) else raw)
        }
        throw java.io.IOException("Trop de redirections.")
    }

    private fun load(
        source: String,
        wantedIds: Set<String>,
        wantedNames: Set<String>,
        archive: Map<String, Int>
    ): Triple<Map<String, List<Programme>>, Map<String, String>, Map<String, Int>> {
        val (conn, input) = open(source)
        val now = System.currentTimeMillis()
        val to = now + 2L * 86_400_000
        /// Jours passés à garder par chaîne (replay)
        val past = HashMap<String, Int>()
        val titles = HashMap<String, String>()   // « Journal » écrit une seule fois en mémoire
        var total = 0
        val keepIds = HashSet<String>()
        val names = HashMap<String, String>()
        val result = HashMap<String, MutableList<Programme>>()
        val stamp = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        val stampNoZone = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
        try {
            input.use { stream ->
                val p = Xml.newPullParser()
                p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                p.setInput(stream, null)
                var event = p.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        when (p.name) {
                            "channel" -> {
                                val id = p.getAttributeValue(null, "id") ?: ""
                                var keep = id in wantedIds || simplify(id) in wantedNames
                                if (keep) names.putIfAbsent(simplify(id), id)
                                var days = maxOf(archive[id] ?: 0, archive["nom:" + simplify(id)] ?: 0)
                                // Lit les noms affichés de la chaîne
                                val depth = p.depth
                                while (!(p.next() == XmlPullParser.END_TAG && p.depth == depth)) {
                                    if (p.eventType == XmlPullParser.START_TAG && p.name == "display-name") {
                                        val n = simplify(p.nextText())
                                        if (n in wantedNames) { keep = true; names.putIfAbsent(n, id); days = maxOf(days, archive["nom:$n"] ?: 0) }
                                    }
                                }
                                if (keep) keepIds.add(id)
                                if (keep && days > 0) past[id] = days
                            }
                            "programme" -> {
                                val id = p.getAttributeValue(null, "channel") ?: ""
                                if (id !in keepIds || total >= MAX_PROGRAMMES) { skip(p); event = p.next(); continue }
                                val startText = p.getAttributeValue(null, "start") ?: ""
                                val stopText = p.getAttributeValue(null, "stop") ?: ""
                                val start = parse(startText, stamp, stampNoZone)
                                val stop = parse(stopText, stamp, stampNoZone)
                                val from = now - (past[id]?.let { it * 86_400_000L } ?: (3 * 3_600_000L))
                                if (start == null || stop == null || stop < from || start > to) {
                                    skip(p); event = p.next(); continue
                                }
                                var title = "Programme"
                                var desc: String? = null
                                val depth = p.depth
                                while (!(p.next() == XmlPullParser.END_TAG && p.depth == depth)) {
                                    if (p.eventType != XmlPullParser.START_TAG) continue
                                    when (p.name) {
                                        "title" -> title = p.nextText().ifBlank { title }
                                        "desc" -> desc = p.nextText().ifBlank { null }
                                        else -> skip(p)
                                    }
                                }
                                result.getOrPut(id) { ArrayList() }.add(
                                    Programme(
                                        title = titles.getOrPut(title) { title }, desc = usefulDesc(desc, start, stop, now), start = start, stop = stop,
                                        serverStart = serverTime(startText, start), hasArchive = start < now
                                    )
                                )
                                total++
                            }
                        }
                    }
                    event = p.next()
                }
            }
        } finally {
            conn.disconnect()
        }
        return Triple(result.mapValues { (_, list) -> list.sortedBy { it.start } }, names, past)
    }

    private fun skip(p: XmlPullParser) {
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    private fun parse(text: String, withZone: SimpleDateFormat, noZone: SimpleDateFormat): Long? {
        val t = text.trim()
        return runCatching { withZone.parse(t)?.time }.getOrNull()
            ?: runCatching { noZone.parse(t.take(14))?.time }.getOrNull()
    }

    /// Heure « du serveur » pour le lien de replay : celle écrite dans le guide (son fuseau, souvent +0100)
    private val zoneEnd = Regex("([+-])(\\d{2})(\\d{2})\\s*$")
    private val serverFormats = HashMap<String, SimpleDateFormat>()

    private fun serverTime(text: String, millis: Long): String {
        val zone = zoneEnd.find(text)?.let { "GMT${it.groupValues[1]}${it.groupValues[2]}:${it.groupValues[3]}" } ?: ""
        // Un seul formateur par fuseau (un par émission remplissait la mémoire)
        val f = serverFormats.getOrPut(zone) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                timeZone = if (zone.isEmpty()) TimeZone.getDefault() else TimeZone.getTimeZone(zone)
            }
        }
        return f.format(Date(millis))
    }
}
