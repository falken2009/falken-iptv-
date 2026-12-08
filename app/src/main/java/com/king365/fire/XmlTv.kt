package com.king365.fire

import android.content.Context
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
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
        historyFile = File(context.filesDir, "guide-historique.json")
    }

    private fun readHistory(): Map<String, List<Programme>> = runCatching {
        val f = historyFile?.takeIf { it.exists() } ?: return emptyMap()
        val root = JSONObject(f.readText())
        root.keys().asSequence().associateWith { id ->
            val arr = root.getJSONArray(id)
            (0 until arr.length()).map { i ->
                val p = arr.getJSONArray(i)
                Programme(
                    title = p.getString(2), desc = p.optString(3).ifEmpty { null },
                    start = p.getLong(0), stop = p.getLong(1), serverStart = p.getString(4), hasArchive = true
                )
            }
        }
    }.getOrDefault(emptyMap())

    private fun writeHistory(data: Map<String, List<Programme>>) {
        val f = historyFile ?: return
        runCatching {
            val root = JSONObject()
            for ((id, list) in data) {
                val arr = JSONArray()
                for (p in list) arr.put(JSONArray().put(p.start).put(p.stop).put(p.title).put(p.desc?.take(300) ?: "").put(p.serverStart))
                root.put(id, arr)
            }
            f.writeText(root.toString())
        }
    }

    /// Ancien historique + nouveau guide, sans doublons, 15 jours maximum
    private fun merge(old: Map<String, List<Programme>>, fresh: Map<String, List<Programme>>): Map<String, List<Programme>> {
        val now = System.currentTimeMillis()
        val limit = now - 15L * 86_400_000
        return (old.keys + fresh.keys).associateWith { id ->
            val byStart = LinkedHashMap<Long, Programme>()
            old[id].orEmpty().forEach { if (it.stop > limit) byStart[it.start] = it }
            fresh[id].orEmpty().forEach { byStart[it.start] = it }
            byStart.values.map { it.copy(hasArchive = it.start < now) }.sortedBy { it.start }
        }.filterValues { it.isNotEmpty() }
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
        val sources = listOfNotNull(Session.api?.xmltvUrl()?.let { "fournisseur" to it }, "xmltvfr.fr" to PUBLIC_FR)
        val failures = ArrayList<String>()
        for ((label, source) in sources) {
            status = "Chargement du guide complet ($label)…"
            val result = runCatching { load(source, wantedIds, wantedNames) }
            val programmes = result.getOrNull()?.first.orEmpty()
            if (programmes.isNotEmpty()) {
                val merged = merge(readHistory(), programmes)
                writeHistory(merged)
                byId = merged
                byName = result.getOrNull()?.second.orEmpty()
                loadedAt = System.currentTimeMillis()
                status = "Guide complet : ${programmes.size} chaînes ($label)"
                return
            }
            failures += "$label : " + (result.exceptionOrNull()?.let { friendlyMessage(it) } ?: "aucune chaîne reconnue")
        }
        status = "Guide complet indisponible · " + failures.joinToString(" · ")
        if (byId.isEmpty()) byId = readHistory()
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
        wantedNames: Set<String>
    ): Pair<Map<String, List<Programme>>, Map<String, String>> {
        val (conn, input) = open(source)
        val now = System.currentTimeMillis()
        val from = now - 15L * 86_400_000
        val to = now + 3L * 86_400_000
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
                                // Lit les noms affichés de la chaîne
                                val depth = p.depth
                                while (!(p.next() == XmlPullParser.END_TAG && p.depth == depth)) {
                                    if (p.eventType == XmlPullParser.START_TAG && p.name == "display-name") {
                                        val n = simplify(p.nextText())
                                        if (n in wantedNames) { keep = true; names.putIfAbsent(n, id) }
                                    }
                                }
                                if (keep) keepIds.add(id)
                            }
                            "programme" -> {
                                val id = p.getAttributeValue(null, "channel") ?: ""
                                if (id !in keepIds) { skip(p); event = p.next(); continue }
                                val startText = p.getAttributeValue(null, "start") ?: ""
                                val stopText = p.getAttributeValue(null, "stop") ?: ""
                                val start = parse(startText, stamp, stampNoZone)
                                val stop = parse(stopText, stamp, stampNoZone)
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
                                        title = title, desc = desc, start = start, stop = stop,
                                        serverStart = serverTime(startText, start), hasArchive = start < now
                                    )
                                )
                            }
                        }
                    }
                    event = p.next()
                }
            }
        } finally {
            conn.disconnect()
        }
        return result.mapValues { (_, list) -> list.sortedBy { it.start } } to names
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
    private fun serverTime(text: String, millis: Long): String {
        val zone = Regex("([+-])(\\d{2})(\\d{2})\\s*$").find(text.trim())?.let {
            TimeZone.getTimeZone("GMT${it.groupValues[1]}${it.groupValues[2]}:${it.groupValues[3]}")
        } ?: TimeZone.getDefault()
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = zone }.format(Date(millis))
    }
}
