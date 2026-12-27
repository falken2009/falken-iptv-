package com.king365.fire

import kotlinx.coroutines.sync.withPermit
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

// ---------- Réglages enregistrés ----------

object Prefs {
    private lateinit var sp: SharedPreferences

    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        sp = context.getSharedPreferences("king365", Context.MODE_PRIVATE)
        sort = CatalogSort.entries.firstOrNull { it.name == sp.getString("sort", null) } ?: CatalogSort.RECENT
        groupSagas = sp.getBoolean("groupSagas", true)
        userAgentName = sp.getString("userAgent", "Falken IPTV")?.takeIf { it in Http.agents } ?: "Falken IPTV"
        theme = KingThemeChoice.entries.firstOrNull { it.name == sp.getString("theme", null) } ?: KingThemeChoice.RED
        profiles = loadProfiles()
        currentProfile = sp.getString("currentProfile", "default")?.takeIf { id -> profiles.any { it.id == id } }
            ?: profiles.first().id
        subscriptions = loadSubscriptions()
        lockedCategories = sp.getStringSet("lockedCategories", emptySet())?.toSet() ?: emptySet()
        hasPin = !sp.getString("pin", null).isNullOrEmpty()
        // Clé enregistrée dans les Réglages, sinon celle intégrée à l'appli
        tmdbKey = (sp.getString("tmdbKey", "") ?: "").ifBlank { BuildConfig.TMDB_KEY }
        loadProfileData()
    }

    /// « xtream » ou « m3u »
    var mode: String
        get() = sp.getString("mode", "xtream") ?: "xtream"
        set(v) = sp.edit().putString("mode", v).apply()

    var m3uUrl: String
        get() = sp.getString("m3uUrl", "") ?: ""
        set(v) = sp.edit().putString("m3uUrl", v).apply()

    var userAgentName by mutableStateOf("Falken IPTV")
        private set

    /// Clé gratuite de themoviedb.org : sagas et jaquettes manquantes
    var tmdbKey by mutableStateOf("")
        private set

    fun updateTmdbKey(key: String) {
        tmdbKey = key.trim()
        sp.edit().putString("tmdbKey", tmdbKey).apply()
    }

    fun updateUserAgent(name: String) {
        userAgentName = name
        sp.edit().putString("userAgent", name).apply()
    }

    var server: String
        get() = sp.getString("server", "") ?: ""
        set(v) = sp.edit().putString("server", v).apply()

    var username: String
        get() = sp.getString("username", "") ?: ""
        set(v) = sp.edit().putString("username", v).apply()

    var password: String
        get() = sp.getString("password", "") ?: ""
        set(v) = sp.edit().putString("password", v).apply()

    fun clearLogin() {
        sp.edit().remove("password").remove("m3uUrl").apply()
    }

    // ---------- Thème ----------

    var theme by mutableStateOf(KingThemeChoice.RED)
        private set

    fun updateTheme(value: KingThemeChoice) {
        theme = value
        appContext?.let { AppIcon.apply(it, value) }
        sp.edit().putString("theme", value.name).apply()
    }

    // ---------- Profils ----------

    data class Profile(val id: String, val name: String, val color: Int)

    var profiles by mutableStateOf(listOf<Profile>())
        private set
    var currentProfile by mutableStateOf("default")
        private set

    val profile: Profile get() = profiles.firstOrNull { it.id == currentProfile } ?: profiles.first()

    private fun loadProfiles(): List<Profile> {
        val list = runCatching {
            val a = JSONArray(sp.getString("profiles", "[]") ?: "[]")
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                Profile(o.optString("id"), o.optString("name"), o.optInt("color"))
            }
        }.getOrDefault(emptyList())
        return list.ifEmpty { listOf(Profile("default", "Moi", 0)) }
    }

    private fun saveProfiles() {
        val a = JSONArray()
        profiles.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("color", it.color)) }
        sp.edit().putString("profiles", a.toString()).apply()
    }

    fun selectProfile(id: String) {
        currentProfile = id
        sp.edit().putString("currentProfile", id).apply()
        loadProfileData()
    }

    fun addProfile(name: String) {
        val clean = name.trim().ifEmpty { "Profil ${profiles.size + 1}" }
        profiles = profiles + Profile(java.util.UUID.randomUUID().toString(), clean, profiles.size % 8)
        saveProfiles()
    }

    fun deleteProfile(id: String) {
        if (profiles.size <= 1) return
        profiles = profiles.filter { it.id != id }
        saveProfiles()
        if (currentProfile == id) selectProfile(profiles.first().id)
    }

    /// Clé propre au profil actif (le profil d'origine garde les anciennes clés)
    private fun pkey(base: String) = if (currentProfile == "default") base else "$base.$currentProfile"

    private fun loadProfileData() {
        favorites = sp.getStringSet(pkey("favorites"), emptySet())?.toSet() ?: emptySet()
        watchlist = loadWatchlist()
        progressTick++
    }

    // ---------- Favoris (identifiants de chaînes) ----------

    var favorites by mutableStateOf(setOf<String>())
        private set

    fun isFavorite(id: String) = id in favorites

    fun toggleFavorite(id: String) {
        favorites = if (id in favorites) favorites - id else favorites + id
        sp.edit().putStringSet(pkey("favorites"), favorites).apply()
        Sauvegarde.saveAsync()
    }

    // ---------- Tri et regroupement des films ----------

    var sort by mutableStateOf(CatalogSort.RECENT)
        private set

    fun updateSort(value: CatalogSort) {
        sort = value
        sp.edit().putString("sort", value.name).apply()
    }

    var groupSagas by mutableStateOf(true)
        private set

    fun updateGroupSagas(value: Boolean) {
        groupSagas = value
        sp.edit().putBoolean("groupSagas", value).apply()
    }

    // ---------- Reprise de lecture : position et durée en millisecondes ----------

    data class Progress(
        val key: String,
        val position: Long,
        val duration: Long,
        val title: String?,
        val image: String?,
        val url: String?,
        val seriesId: String? = null
    ) {
        val fraction: Float get() = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    }

    /// Change à chaque sauvegarde : les écrans qui affichent la reprise se mettent à jour
    var progressTick by mutableStateOf(0)
        private set

    private fun progressJson(): JSONObject =
        runCatching { JSONObject(sp.getString(pkey("progress"), "{}") ?: "{}") }.getOrDefault(JSONObject())

    private fun toProgress(key: String, o: JSONObject) = Progress(
        key, o.optLong("p"), o.optLong("d"),
        o.str("n"), o.str("i"), o.str("u"), o.str("s")
    )

    fun progress(key: String): Progress? {
        val o = progressJson().optJSONObject(key) ?: return null
        val p = toProgress(key, o)
        return if (p.position > 30_000 && p.fraction < 0.95f) p else null
    }

    /// Films et épisodes commencés, du plus récent au plus ancien
    fun inProgress(limit: Int = 20): List<Progress> {
        val all = progressJson()
        return all.keys().asSequence().toList()
            .mapNotNull { k -> all.optJSONObject(k)?.let { k to it } }
            .sortedByDescending { it.second.optLong("t") }
            .map { toProgress(it.first, it.second) }
            .filter { it.url != null && it.position > 30_000 && it.fraction < 0.95f }
            .take(limit)
    }

    fun isWatched(key: String) = sp.getStringSet(pkey("watched"), emptySet())?.contains(key) == true

    fun saveProgress(key: String, position: Long, duration: Long, item: PlayItem? = null) {
        if (duration < 60_000 || position < 0) return
        val all = progressJson()
        if (position.toFloat() / duration >= 0.95f) {
            all.remove(key)
            val watched = (sp.getStringSet(pkey("watched"), emptySet()) ?: emptySet()) + key
            sp.edit().putStringSet(pkey("watched"), watched).apply()
        } else if (position > 30_000) {
            val old = all.optJSONObject(key)
            all.put(key, JSONObject()
                .put("p", position).put("d", duration).put("t", System.currentTimeMillis())
                .put("n", item?.title ?: old?.str("n"))
                .put("i", item?.image ?: old?.str("i"))
                .put("u", item?.url ?: old?.str("u"))
                .put("s", item?.seriesId ?: old?.str("s")))
        }
        // Garde les 300 plus récents
        if (all.length() > 300) {
            val keys = all.keys().asSequence().toList()
                .sortedBy { all.optJSONObject(it)?.optLong("t") ?: 0L }
            keys.take(all.length() - 300).forEach { all.remove(it) }
        }
        sp.edit().putString(pkey("progress"), all.toString()).apply()
        progressTick++
    }

    /// Épisode terminé (passé au générique) : marqué « vu », il quitte la rangée « Reprendre »
    fun markWatched(key: String) {
        val watched = (sp.getStringSet(pkey("watched"), emptySet()) ?: emptySet()) + key
        sp.edit().putStringSet(pkey("watched"), watched).apply()
        clearProgress(key)
    }

    // ---------- Générique de fin des séries ----------

    /// Proposer l'épisode suivant dès le générique
    var skipCredits: Boolean
        get() = sp.getBoolean("skipCredits", true)
        set(v) = sp.edit().putBoolean("skipCredits", v).apply()

    private fun creditsJson(): JSONObject =
        runCatching { JSONObject(sp.getString("credits", "{}") ?: "{}") }.getOrDefault(JSONObject())

    /// Durée du générique de cette série (ms avant la fin), apprise quand on passe à l'épisode suivant
    fun credits(series: String): Long? = creditsJson().optLong(series, 0L).takeIf { it > 0 }

    fun learnCredits(series: String, ms: Long) {
        sp.edit().putString("credits", creditsJson().put(series, ms).toString()).apply()
    }

    fun clearProgress(key: String) {
        val all = progressJson()
        all.remove(key)
        sp.edit().putString(pkey("progress"), all.toString()).apply()
        progressTick++
    }

    // ---------- À voir plus tard ----------

    data class WatchEntry(
        val kind: String,            // « movie » ou « series »
        val itemId: String,
        val name: String,
        val image: String?,
        val rating: Double,
        val ext: String?,
        val categoryId: String?,
        val year: Int?
    ) {
        val id get() = "$kind-$itemId"
        fun movie() = Movie(itemId, name, image, ext ?: "mp4", rating, categoryId, year, null)
        fun series() = SeriesItem(itemId, name, image, rating, categoryId)
    }

    var watchlist by mutableStateOf(listOf<WatchEntry>())
        private set

    private fun loadWatchlist(): List<WatchEntry> = runCatching {
        val a = JSONArray(sp.getString(pkey("watchlist"), "[]") ?: "[]")
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            WatchEntry(
                o.optString("k"), o.optString("id"), o.optString("n"), o.str("i"),
                o.optDouble("r", 0.0), o.str("e"), o.str("c"), o.str("y")?.toIntOrNull()
            )
        }
    }.getOrDefault(emptyList())

    fun inWatchlist(id: String) = watchlist.any { it.id == id }

    /// Date du dernier changement de « Ma liste » : la synchronisation garde la liste la plus récente
    var watchlistStamp: Long
        get() = sp.getLong(pkey("watchlistStamp"), 0L)
        set(v) = sp.edit().putLong(pkey("watchlistStamp"), v).apply()

    private fun persistWatchlist() {
        val a = JSONArray()
        watchlist.forEach {
            a.put(JSONObject().put("k", it.kind).put("id", it.itemId).put("n", it.name).put("i", it.image)
                .put("r", it.rating).put("e", it.ext).put("c", it.categoryId).put("y", it.year?.toString()))
        }
        sp.edit().putString(pkey("watchlist"), a.toString()).apply()
    }

    fun toggleWatchlist(entry: WatchEntry) {
        watchlist = if (inWatchlist(entry.id)) watchlist.filter { it.id != entry.id } else listOf(entry) + watchlist
        persistWatchlist()
        watchlistStamp = System.currentTimeMillis()
        Sauvegarde.saveAsync()
        Sync.syncAsync()
    }

    /// Remplace « Ma liste » par celle reçue de la synchronisation (plus récente)
    fun replaceWatchlist(list: List<WatchEntry>, stamp: Long) {
        watchlist = list
        persistWatchlist()
        watchlistStamp = stamp
    }

    // ---------- Sauvegarde des favoris (chaînes, films, séries) ----------

    fun exportBackup(): String {
        val root = JSONObject()
        (profiles.map { it.id } + "default").distinct().forEach { id ->
            val suffix = if (id == "default") "" else ".$id"
            root.put(id, JSONObject()
                .put("favorites", JSONArray(sp.getStringSet("favorites$suffix", emptySet())?.toList() ?: emptyList<String>()))
                .put("watchlist", JSONArray(sp.getString("watchlist$suffix", "[]") ?: "[]")))
        }
        return root.toString()
    }

    /// Remet les favoris sauvegardés (sans effacer ceux qui existent déjà) ; vrai si quelque chose a été remis
    fun importBackup(text: String): Boolean {
        val root = JSONObject(text)
        var restored = false
        val known = profiles.map { it.id } + "default"
        for (id in root.keys()) {
            if (id !in known) continue
            val suffix = if (id == "default") "" else ".$id"
            val o = root.getJSONObject(id)
            val favs = o.optJSONArray("favorites")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            val current = sp.getStringSet("favorites$suffix", emptySet())?.toSet() ?: emptySet()
            val savedList = o.optJSONArray("watchlist")
            val edit = sp.edit()
            if (favs.isNotEmpty()) { edit.putStringSet("favorites$suffix", current + favs); restored = true }
            if (savedList != null && savedList.length() > 0 && (sp.getString("watchlist$suffix", "[]") ?: "[]") == "[]") {
                edit.putString("watchlist$suffix", savedList.toString()); restored = true
            }
            edit.apply()
        }
        if (restored) loadProfileData()
        return restored
    }

    // ---------- Plusieurs abonnements ----------

    data class Subscription(
        val id: String,
        val name: String,
        val mode: String,
        val server: String,
        val username: String,
        val password: String,
        val m3uUrl: String
    )

    var subscriptions by mutableStateOf(listOf<Subscription>())
        private set

    private fun loadSubscriptions(): List<Subscription> = runCatching {
        val a = JSONArray(sp.getString("subscriptions", "[]") ?: "[]")
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            Subscription(o.optString("id"), o.optString("name"), o.optString("mode"), o.optString("server"),
                o.optString("user"), o.optString("pass"), o.optString("m3u"))
        }
    }.getOrDefault(emptyList())

    private fun saveSubscriptions(push: Boolean = true) {
        val a = JSONArray()
        subscriptions.forEach {
            a.put(JSONObject().put("id", it.id).put("name", it.name).put("mode", it.mode).put("server", it.server)
                .put("user", it.username).put("pass", it.password).put("m3u", it.m3uUrl))
        }
        sp.edit().putString("subscriptions", a.toString()).apply()
        if (push) Sync.syncAsync()
    }

    /// Ajoute les abonnements reçus de la synchronisation qui n'existent pas encore ici ; vrai s'il y en a eu
    fun mergeSubscriptions(received: List<Subscription>): Boolean {
        val fresh = received.filter { r ->
            subscriptions.none { it.mode == r.mode && (if (r.mode == "m3u") it.m3uUrl == r.m3uUrl else it.server == r.server && it.username == r.username) }
        }.map { it.copy(id = java.util.UUID.randomUUID().toString()) }
        if (fresh.isEmpty()) return false
        subscriptions = subscriptions + fresh
        saveSubscriptions(push = false)
        return true
    }

    fun isCurrent(sub: Subscription) = sub.mode == mode &&
        (if (mode == "m3u") sub.m3uUrl == m3uUrl else sub.server == server && sub.username == username)

    /// Mémorise l'abonnement qui vient de se connecter avec succès
    fun rememberCurrentSubscription() {
        val existing = subscriptions.firstOrNull { isCurrent(it) }
        if (existing != null) {
            if (mode == "xtream" && existing.password != password) {
                subscriptions = subscriptions.map { if (it.id == existing.id) it.copy(password = password) else it }
                saveSubscriptions()
            }
            return
        }
        val host = runCatching {
            java.net.URL(if (mode == "m3u") m3uUrl else if (server.startsWith("http")) server else "http://$server").host
        }.getOrNull() ?: "Abonnement"
        val name = if (mode == "m3u") "Playlist $host" else "$host · $username"
        subscriptions = subscriptions + Subscription(
            java.util.UUID.randomUUID().toString(), name, mode, server, username,
            if (mode == "xtream") password else "", m3uUrl
        )
        saveSubscriptions()
    }

    fun applySubscription(sub: Subscription) {
        mode = sub.mode
        server = sub.server
        username = sub.username
        password = sub.password
        m3uUrl = sub.m3uUrl
    }

    fun deleteSubscription(id: String) {
        subscriptions = subscriptions.filter { it.id != id }
        saveSubscriptions()
    }

    // ---------- Dernière chaîne regardée ----------

    /// Démarrer directement sur la dernière chaîne, comme une box
    var startOnLastChannel: Boolean
        get() = sp.getBoolean("startOnLast", false)
        set(v) = sp.edit().putBoolean("startOnLast", v).apply()

    /// Chaînes en direct lues directement avec VLC (son et formats plus fiables)
    var liveWithVlc: Boolean
        get() = sp.getBoolean("liveWithVlc", true)
        set(v) = sp.edit().putBoolean("liveWithVlc", v).apply()

    /// Chaîne en cours, pour la rouvrir au prochain démarrage et pour le bouton « chaîne précédente »
    var lastChannel: PlayItem? = null
        private set
    var previousChannel: PlayItem? = null
        private set

    fun rememberChannel(item: PlayItem) {
        if (!item.live || item.url.isBlank()) return
        if (lastChannel?.url == item.url) return
        previousChannel = lastChannel
        lastChannel = item
        sp.edit()
            .putString(pkey("lastChannelUrl"), item.url)
            .putString(pkey("lastChannelTitle"), item.title)
            .putString(pkey("lastChannelLogo"), item.logo ?: "")
            .putString(pkey("lastChannelId"), item.streamId ?: "")
            .apply()
    }

    /// Dernière chaîne enregistrée au démarrage précédent
    fun savedChannel(): PlayItem? {
        val url = sp.getString(pkey("lastChannelUrl"), null)?.takeIf { it.isNotBlank() } ?: return null
        return PlayItem(
            title = sp.getString(pkey("lastChannelTitle"), null) ?: "Chaîne",
            url = url,
            live = true,
            streamId = sp.getString(pkey("lastChannelId"), null)?.takeIf { it.isNotBlank() },
            logo = sp.getString(pkey("lastChannelLogo"), null)?.takeIf { it.isNotBlank() }
        )
    }

    // ---------- Contrôle parental ----------

    var hasPin by mutableStateOf(false)
        private set
    /// Déverrouillé jusqu'à ce que l'appli passe en arrière-plan
    var unlocked by mutableStateOf(false)
    var lockedCategories by mutableStateOf(setOf<String>())
        private set

    fun checkPin(pin: String) = pin == sp.getString("pin", null)

    fun setPin(pin: String?) {
        sp.edit().putString("pin", pin ?: "").apply()
        hasPin = !pin.isNullOrEmpty()
        unlocked = false
    }

    fun isProtected(category: String?) = hasPin && category != null && Catalog.fold(category) in lockedCategories

    fun isLocked(category: String?) = !unlocked && isProtected(category)

    fun toggleLock(category: String) {
        val key = Catalog.fold(category)
        lockedCategories = if (key in lockedCategories) lockedCategories - key else lockedCategories + key
        sp.edit().putStringSet("lockedCategories", lockedCategories).apply()
    }

    // ---------- Rappels ----------

    data class Reminder(val id: String, val channelName: String, val url: String, val title: String, val start: Long)

    fun reminders(): List<Reminder> = runCatching {
        val a = JSONArray(sp.getString("reminders", "[]") ?: "[]")
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            Reminder(o.optString("id"), o.optString("c"), o.optString("u"), o.optString("t"), o.optLong("s"))
        }.filter { it.start > System.currentTimeMillis() - 3_600_000 }
    }.getOrDefault(emptyList())

    fun saveReminders(list: List<Reminder>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("c", it.channelName).put("u", it.url).put("t", it.title).put("s", it.start)) }
        sp.edit().putString("reminders", a.toString()).apply()
        reminderTick++
    }

    var reminderTick by mutableStateOf(0)
        private set
}

// ---------- Session en cours et caches ----------

object Session {
    var api: XtreamApi? = null
    /// Chaîne à ouvrir après avoir touché un rappel
    /// Ce que la recherche doit couvrir : « all », « movies » ou « series »
    var searchScope = "all"
    var pendingPlay by mutableStateOf<PlayItem?>(null)
    var account: Account? = null

    var liveCategories: List<Category> = emptyList()
    var liveChannels: List<LiveChannel> = emptyList()
    var vodCategories: List<Category> = emptyList()
    var seriesCategories: List<Category> = emptyList()
    val moviesByCategory = HashMap<String, List<Movie>>()
    val seriesByCategory = HashMap<String, List<SeriesItem>>()
    var allMovies: List<Movie>? = null
    var allSeries: List<SeriesItem>? = null

    /// Connexion par playlist M3U : pas de films, séries, replay ni compte
    val isM3U: Boolean get() = Prefs.mode == "m3u"

    fun restore(): Boolean {
        if (isM3U) {
            api = null
            return Prefs.m3uUrl.isNotBlank()
        }
        if (Prefs.server.isBlank() || Prefs.username.isBlank() || Prefs.password.isBlank()) return false
        api = XtreamApi(Prefs.server, Prefs.username, Prefs.password)
        return true
    }

    fun logout() {
        Prefs.clearLogin()
        api = null
        clearCaches()
    }

    fun clearCaches() {
        account = null
        liveCategories = emptyList()
        liveChannels = emptyList()
        vodCategories = emptyList()
        seriesCategories = emptyList()
        moviesByCategory.clear()
        seriesByCategory.clear()
        allMovies = null
        allSeries = null
        Epg.clear()
    }

    suspend fun ensureLive() {
        if (liveChannels.isNotEmpty()) return
        // Copie gardée sur l'appareil : l'appli s'ouvre tout de suite, la liste à jour arrive ensuite
        if (CatalogCache.chargerChaines()) {
            rafraichirChainesEnFond()
            return
        }
        chargerChaines()
        CatalogCache.enregistrerChaines()
    }

    private val fond = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    /// Va chercher la liste à jour sans faire attendre l'écran
    private fun rafraichirChainesEnFond() {
        fond.launch {
            runCatching {
                chargerChaines()
                CatalogCache.enregistrerChaines()
            }
        }
    }

    /// Films et séries complets, repris de la copie gardée sur l'appareil quand elle existe
    suspend fun ensureVod() {
        if (allMovies != null && allSeries != null) return
        if (api == null) return
        if (CatalogCache.chargerVod() && allMovies != null && allSeries != null) {
            fond.launch { runCatching { chargerVod(); CatalogCache.enregistrerVod() } }
            return
        }
        chargerVod()
        CatalogCache.enregistrerVod()
    }

    private suspend fun chargerVod() {
        val api = api ?: return
        if (vodCategories.isEmpty()) runCatching { vodCategories = api.vodCategories() }
        if (seriesCategories.isEmpty()) runCatching { seriesCategories = api.seriesCategories() }
        allMovies = runCatching { api.allMovies() }.getOrNull() ?: allMovies ?: emptyList()
        allSeries = runCatching { api.allSeries() }.getOrNull() ?: allSeries ?: emptyList()
    }

    private suspend fun chargerChaines() {
        if (isM3U) {
            val playlist = M3U.parse(Http.text(Prefs.m3uUrl, timeoutMs = 120_000))
            if (playlist.channels.isEmpty()) throw java.io.IOException("Aucune chaîne trouvée dans la playlist.")
            liveCategories = playlist.categories
            liveChannels = playlist.channels
            return
        }
        val api = api ?: return
        liveCategories = api.liveCategories()
        liveChannels = api.liveStreams()
    }
}

/// Programmes en cours et suivants, gardés 10 minutes
object Epg {
    private val cache = HashMap<String, Pair<Long, List<Programme>>>()

    /// Dernier résultat du fournisseur (affiché en bas du guide pour comprendre les cases vides)
    var debug by androidx.compose.runtime.mutableStateOf("")

    fun clear() { cache.clear(); XmlTv.clear() }

    /// Le guide demande une chaîne par ligne : beaucoup de fournisseurs refusent trop de demandes à la fois
    private val gate = kotlinx.coroutines.sync.Semaphore(3)

    suspend fun short(streamId: String): List<Programme> {
        val now = System.currentTimeMillis()
        cache[streamId]?.let { if (now - it.first < 10 * 60_000) return it.second }
        val list = gate.withPermit {
            var result = emptyList<Programme>()
            for (attempt in 0..2) {
                val answer = runCatching { Session.api?.shortEpg(streamId) ?: emptyList() }
                    .onFailure { debug = "Chaîne $streamId : erreur " + (it.message ?: it.javaClass.simpleName).take(120) }
                result = answer.getOrDefault(emptyList())
                // Réponse vide mais valide (« [] ») : inutile d'insister
                if (result.isNotEmpty() || answer.isSuccess) break
                kotlinx.coroutines.delay(600L * (attempt + 1))
            }
            result
        }.ifEmpty {
            // Le fournisseur répond « [] » chaîne par chaîne : on passe par le guide complet (XMLTV)
            val channel = Session.liveChannels.firstOrNull { it.id == streamId }
            val fromXml = channel?.let { runCatching { XmlTv.forChannel(it) }.getOrDefault(emptyList()) } ?: emptyList()
            debug = XmlTv.status + if (channel != null) " · ${channel.name} : ${fromXml.size} programme(s)" else ""
            fromXml
        }
        if (list.isNotEmpty()) cache[streamId] = System.currentTimeMillis() to list
        return list
    }

    fun nowAndNext(list: List<Programme>, now: Long = System.currentTimeMillis()): Pair<Programme?, Programme?> {
        val current = list.firstOrNull { it.isOn(now) }
        val next = list.firstOrNull { it.start >= (current?.stop ?: now) }
        return current to next
    }
}

// ---------- Tri, sagas et recherche ----------

enum class CatalogSort(val label: String) {
    AZ("A → Z"), ZA("Z → A"), RECENT("Derniers ajouts"), RATING("Mieux notés"), ORIGINAL("Fournisseur")
}

object Catalog {
    private val bracketPrefix = Regex("""^\s*[\[(|][A-Za-z0-9 ]{2,8}[\])|]\s*""")
    private val dashPrefix = Regex("""^\s*[A-Z0-9]{2,6}\s*[-:|]\s*""")
    private val accents = Regex("\\p{Mn}+")

    /// Enlève « FR - », « |FR| », « [VOSTFR] », « 4K - »… en gardant les majuscules
    fun stripPrefix(name: String): String {
        var s = bracketPrefix.replaceFirst(name, "")
        s = dashPrefix.replaceFirst(s, "")
        return s.dropWhile { !it.isLetterOrDigit() }
    }

    fun fold(s: String): String =
        accents.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase().trim()

    fun sortKey(name: String) = fold(stripPrefix(name))

    /// Ordre naturel : « Film 2 » avant « Film 10 »
    fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val si = i
                val sj = j
                while (i < a.length && a[i].isDigit()) i++
                while (j < b.length && b[j].isDigit()) j++
                val na = a.substring(si, i).trimStart('0').ifEmpty { "0" }
                val nb = b.substring(sj, j).trimStart('0').ifEmpty { "0" }
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
            } else {
                if (ca != cb) return ca - cb
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    /// Catégorie spéciale « Derniers ajouts », en tête des films et des séries
    val RECENT = Category("__recent", "🆕 Derniers ajouts")

    fun <T> sort(
        items: List<T>,
        sort: CatalogSort,
        name: (T) -> String,
        rating: (T) -> Double,
        added: (T) -> Long? = { null }
    ): List<T> =
        when (sort) {
            CatalogSort.ORIGINAL -> items
            CatalogSort.RECENT -> items.sortedByDescending { added(it) ?: 0L }
            CatalogSort.RATING -> items.sortedByDescending(rating)
            CatalogSort.AZ, CatalogSort.ZA -> {
                val keyed = items.map { sortKey(name(it)) to it }
                val sorted = keyed.sortedWith { x, y -> naturalCompare(x.first, y.first) }.map { it.second }
                if (sort == CatalogSort.ZA) sorted.reversed() else sorted
            }
        }

    // Sagas

    sealed interface MovieEntry {
        data class Single(val movie: Movie) : MovieEntry
        data class Saga(val name: String, val movies: List<Movie>) : MovieEntry
    }

    private val stopwords = setOf(
        "le", "la", "les", "l", "un", "une", "des", "de", "du", "d", "et", "a", "au", "aux", "en",
        "mon", "ma", "mes", "ton", "ta", "tes", "son", "sa", "ses", "notre", "votre", "leur",
        "the", "an", "of", "and", "in", "on", "to", "my", "his", "her"
    )
    private val yearInParens = Regex("""\s*[(\[]\s*(19|20)\d{2}\s*[)\]]""")
    private val yearAtEnd = Regex("""\s+(19|20)\d{2}\s*$""")
    private val subtitle = Regex("""\s*(:|\s[-–—]\s)""")
    private val sequel = Regex(
        """\s+((partie|part|chapitre|chapter|episode|épisode|volume|vol\.?|tome)\s*)?(\d{1,2}|[ivx]{1,4}|deux|trois|quatre|cinq|six|sept|huit|neuf|dix|two|three|four|five|seven|eight|nine|ten)\s*$""",
        RegexOption.IGNORE_CASE
    )

    private data class Base(val display: String, val key: String, val pair: Pair<String, String>?)

    /// Mentions de qualité ou de langue : « Avatar 4K », « Avatar [MULTI] »
    private val qualityTags = Regex(
        """(?i)[\[(|]?\b(4k|uhd|fhd|hd|sd|hdr10|hdr|multi|vostfr|vff|vf|1080p|720p|2160p|hevc|h265|x265|x264)\b[\])|]?"""
    )

    private val numberWords = mapOf(
        "deux" to "2", "trois" to "3", "quatre" to "4", "cinq" to "5", "six" to "6", "sept" to "7",
        "huit" to "8", "neuf" to "9", "dix" to "10", "two" to "2", "three" to "3", "four" to "4",
        "five" to "5", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10"
    )

    /// « Les quatre fantastiques » = « Les 4 fantastiques » : les nombres en lettres deviennent des chiffres
    private fun digits(text: String) =
        text.split(" ").joinToString(" ") { numberWords[it] ?: it }

    private fun base(name: String): Base {
        var s = stripPrefix(name)
        s = qualityTags.replace(s, " ").replace(Regex("\\s{2,}"), " ").trim()
        s = yearInParens.replace(s, "")
        s = yearAtEnd.replace(s, "")
        subtitle.find(s)?.let { s = s.substring(0, it.range.first) }
        s = sequel.replace(s, "").trim()
        if (s.isEmpty()) s = name
        val words = s.split(" ").filter { it.isNotEmpty() }
        var pair: Pair<String, String>? = null
        if (words.size > 2) {
            val first = fold(words[0]).filter { it.isLetter() }
            val second = fold(words[1]).filter { it.isLetter() }
            if (first.length > 1 && second.length > 1 && first !in stopwords && second !in stopwords) {
                val display = words[0] + " " + words[1]
                pair = display to fold(display)
            }
        }
        return Base(s, digits(fold(s)), pair)
    }

    /// Premiers mots trop courants pour dire que deux films appartiennent à la même saga
    private val genericLeads = setOf(
        "mission", "operation", "histoire", "histoires", "detective", "legende", "legendes", "princesse",
        "premier", "premiere", "dernier", "derniere", "derniers", "nouveau", "nouvelle", "voyage",
        "secret", "secrets", "journee", "sorciere", "maison", "famille", "ensemble", "tellement",
        "retour", "revenge", "american", "christmas", "noel", "mariage", "vacances", "professeur"
    )

    /// Premier mot du titre quand il est assez rare pour désigner un univers :
    /// « Jurassic Park » et « Jurassic World », « Transformers » et « Transformers : Age of Extinction »
    private fun leadWord(display: String): Pair<String, String>? {
        val word = display.split(" ").firstOrNull { it.isNotEmpty() } ?: return null
        val folded = fold(word).filter { it.isLetter() }
        if (folded.length < 6 || folded in stopwords || folded in genericLeads) return null
        return folded to word.replaceFirstChar { it.uppercase() }
    }

    /// Grandes franchises dont les films n'ont pas le même nom : (nom affiché, mots qui les reconnaissent)
    private val franchises = listOf(
        "Batman" to listOf("batman", "dark knight"),
        "Superman" to listOf("superman", "man of steel"),
        "Spider-Man" to listOf("spider man", "spiderman", "amazing spider"),
        "X-Men" to listOf("x men", "wolverine", "deadpool"),
        "Marvel (MCU)" to listOf(
            "avengers", "iron man", "captain america", "thor", "hulk", "black widow", "guardians of the galaxy",
            "gardiens de la galaxie", "ant man", "doctor strange", "black panther", "captain marvel", "eternals",
            "les eternels", "shang chi", "the marvels"
        ),
        "Star Wars" to listOf("star wars", "rogue one", "mandalorian"),
        "Harry Potter" to listOf("harry potter", "fantastic beasts", "animaux fantastiques"),
        "Le Seigneur des anneaux" to listOf("seigneur des anneaux", "lord of the rings", "le hobbit", "the hobbit"),
        "Fast & Furious" to listOf("fast furious", "fast and furious", "fast and the furious", "furious 7", "tokyo drift", "2 fast 2 furious"),
        "James Bond" to listOf("james bond", "007"),
        "Mission Impossible" to listOf("mission impossible"),
        "Les 4 Fantastiques" to listOf("fantastic four", "4 fantastiques", "quatre fantastiques", "fantastic 4"),
        "Jurassic Park" to listOf("jurassic")
    )

    private fun words(text: String) = " " + fold(text).map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").replace(Regex(" +"), " ").trim() + " "

    /// Franchise reconnue dans un titre (ou dans le nom de saga TMDB) : la plus tôt citée l'emporte
    private fun franchiseOf(text: String): String? {
        val t = words(text)
        return franchises
            .mapNotNull { (name, terms) ->
                val at = terms.mapNotNull { term -> t.indexOf(words(term)).takeIf { it >= 0 } }.minOrNull()
                if (at == null) null else at to name
            }
            .minByOrNull { it.first }?.second
    }

    /// Ordre de l'histoire (et non de sortie) des grandes franchises. Le terme le plus long gagne :
    /// « iron man 2 » l'emporte sur « iron man ». Les autres sagas restent dans l'ordre de sortie.
    private val storyOrder: Map<String, List<List<String>>> = mapOf(
        "Marvel (MCU)" to listOf(
            listOf("captain america first avenger", "captain america the first avenger", "captain america le premier vengeur"),
            listOf("captain marvel"), listOf("iron man"), listOf("iron man 2"),
            listOf("incredible hulk", "incroyable hulk"), listOf("thor"), listOf("avengers", "the avengers"),
            listOf("thor the dark world", "thor le monde des tenebres"), listOf("iron man 3"),
            listOf("captain america the winter soldier", "captain america winter soldier", "captain america le soldat de l hiver"),
            listOf("guardians of the galaxy", "les gardiens de la galaxie"),
            listOf("guardians of the galaxy vol 2", "les gardiens de la galaxie vol 2", "gardiens de la galaxie 2"),
            listOf("avengers age of ultron", "avengers l ere d ultron"), listOf("ant man", "ant man 1"),
            listOf("captain america civil war"), listOf("black widow"), listOf("black panther"), listOf("doctor strange"),
            listOf("thor ragnarok"), listOf("ant man and the wasp", "ant man et la guepe"),
            listOf("avengers infinity war"), listOf("avengers endgame"), listOf("shang chi"),
            listOf("eternals", "les eternels"),
            listOf("doctor strange in the multiverse of madness", "doctor strange multiverse"),
            listOf("black panther wakanda forever"), listOf("thor love and thunder"),
            listOf("ant man and the wasp quantumania", "ant man quantumania"),
            listOf("guardians of the galaxy vol 3", "les gardiens de la galaxie vol 3", "gardiens de la galaxie 3"),
            listOf("the marvels")
        ),
        "Star Wars" to listOf(
            listOf("menace fantome", "phantom menace"), listOf("attaque des clones", "attack of the clones"),
            listOf("clone wars"), listOf("revanche des sith", "revenge of the sith"), listOf("solo"),
            listOf("rogue one"), listOf("un nouvel espoir", "a new hope"),
            listOf("l empire contre attaque", "empire strikes back"), listOf("retour du jedi", "return of the jedi"),
            listOf("reveil de la force", "force awakens"), listOf("derniers jedi", "last jedi"),
            listOf("ascension de skywalker", "rise of skywalker")
        ),
        "Le Seigneur des anneaux" to listOf(
            listOf("un voyage inattendu", "unexpected journey"), listOf("desolation de smaug", "desolation of smaug"),
            listOf("bataille des cinq armees", "battle of the five armies"),
            listOf("communaute de l anneau", "fellowship of the ring"), listOf("les deux tours", "the two towers"),
            listOf("retour du roi", "return of the king")
        ),
        "Fast & Furious" to listOf(
            listOf("the fast and the furious", "fast and furious 1"), listOf("2 fast 2 furious", "fast 2 furious"),
            listOf("fast furious", "fast and furious"), listOf("fast five", "fast furious 5", "fast and furious 5"),
            listOf("fast furious 6", "fast and furious 6", "furious 6"),
            listOf("the fast and the furious tokyo drift", "tokyo drift"),
            listOf("furious 7", "fast furious 7"), listOf("fate of the furious", "furious 8", "fast furious 8"),
            listOf("f9", "fast 9"), listOf("fast x")
        )
    )

    private fun storyRank(franchise: String, name: String): Int? {
        val order = storyOrder[franchise] ?: return null
        val t = " " + digits(words(name).trim()) + " "
        var best: Int? = null
        var bestLen = 0
        order.forEachIndexed { rank, terms ->
            terms.forEach { term ->
                val w = " " + digits(words(term).trim()) + " "
                if (t.contains(w) && w.length > bestLen) { best = rank; bestLen = w.length }
            }
        }
        return best
    }

    fun groupSagas(list: List<Movie>): List<MovieEntry> {
        // Un même film en plusieurs qualités : on ne garde que la meilleure copie
        val movies = Duplicates.keepBest(list, { it.name }, { it.year })
        val bases = movies.map { base(it.name) }
        val pairCount = bases.mapNotNull { it.pair?.second }.groupingBy { it }.eachCount()
        val leads = bases.map { leadWord(it.display) }
        val leadCount = leads.filterNotNull().groupingBy { it.first }.eachCount()
        val heuristic = bases.mapIndexed { i, b ->
            val p = b.pair
            val lead = leads[i]
            when {
                // Deux titres ou plus qui partagent un premier mot rare : même univers
                lead != null && (leadCount[lead.first] ?: 0) >= 2 -> lead
                p != null && (pairCount[p.second] ?: 0) >= 2 -> p.second to p.first
                else -> b.key to b.display
            }
        }
        // Saga trouvée sur Internet (TMDB) en priorité ; un film non trouvé rejoint quand même
        // la saga TMDB qui porte son nom (« Deadpool » → « Deadpool »)
        val online = movies.map { Tmdb.collection(it) }
        val onlineByName = online.filterNotNull().associate { fold(it.second) to it }
        // Un film que TMDB n'a pas rattaché mais dont le titre contient le nom d'une saga connue
        // dans cette liste (« Le Prince de Sang-Mêlé » reste à part, mais « Harry Potter : le film » rejoint Harry Potter)
        val sagaNames = onlineByName.entries.filter { it.key.count { c -> c.isLetter() } >= 6 }
        val sagaKeys = heuristic.mapIndexed { i, h ->
            online[i] ?: onlineByName[h.first] ?: run {
                val title = " " + fold(bases[i].display).filter { it.isLetterOrDigit() || it == ' ' } + " "
                sagaNames.firstOrNull { title.contains(" " + it.key.filter { c -> c.isLetterOrDigit() || c == ' ' } + " ") }?.value ?: h
            }
        }
        // Grandes franchises (Batman, Superman…) : tous leurs films ensemble, quels que soient leurs titres
        val firstKeys = sagaKeys.mapIndexed { i, k ->
            franchiseOf(movies[i].name + " " + (online[i]?.second ?: ""))?.let { "fr:$it" to it } ?: k
        }
        // « Deadpool & Wolverine », « Alien vs Predator » : un titre qui commence par le nom d'un autre film
        // (au moins 5 lettres) rejoint sa saga
        val known = firstKeys.associate { it.first to it.second }
        val keys = firstKeys.map { k ->
            val parent = known.keys
                .filter { it != k.first && it.count { c -> c.isLetter() } >= 5 && k.first.startsWith("$it ") }
                .minByOrNull { it.length }
            if (parent != null) parent to (known[parent] ?: k.second) else k
        }
        val buckets = LinkedHashMap<String, MutableList<Movie>>()
        val names = HashMap<String, String>()
        movies.zip(keys).forEach { (m, k) ->
            buckets.getOrPut(k.first) { mutableListOf() }.add(m)
            names.putIfAbsent(k.first, k.second)
        }
        val emitted = HashSet<String>()
        val entries = ArrayList<MovieEntry>()
        movies.zip(keys).forEach { (m, k) ->
            val members = buckets[k.first] ?: emptyList()
            if (members.size >= 2) {
                if (emitted.add(k.first)) {
                    val ordered = members.sortedWith { a, b ->
                        val fr = k.first.removePrefix("fr:")
                        val ra = if (k.first.startsWith("fr:")) storyRank(fr, a.name) else null
                        val rb = if (k.first.startsWith("fr:")) storyRank(fr, b.name) else null
                        if (ra != null && rb != null && ra != rb) return@sortedWith ra - rb
                        // Ordre de sortie : date exacte de TMDB, sinon l'année du fournisseur
                        val da = Tmdb.releaseDate(a) ?: a.year?.let { "$it-01-01" }
                        val db = Tmdb.releaseDate(b) ?: b.year?.let { "$it-01-01" }
                        val byDate = if (da != null && db != null) da.compareTo(db) else 0
                        if (byDate != 0) byDate else naturalCompare(sortKey(a.name), sortKey(b.name))
                    }
                    entries.add(MovieEntry.Saga(names[k.first] ?: m.name, ordered))
                }
            } else {
                entries.add(MovieEntry.Single(m))
            }
        }
        return entries
    }

    /// Titre contenant tous les mots tapés (sans accents, sans majuscules, sans « FR - » devant)
    fun matchesQuery(name: String, cleaned: String): Boolean {
        if (cleaned.isEmpty()) return true
        val title = sortKey(name)
        return cleaned.split(" ").filter { it.isNotEmpty() }.all { title.contains(it) }
    }

    // Filtres des films

    fun matches(m: Movie, decade: Int?, minRating: Int?, genre: String?): Boolean {
        if (decade != null) {
            val y = m.year ?: return false
            if (decade == 1990) { if (y >= 2000) return false } else if (y < decade || y >= decade + 10) return false
        }
        if (minRating != null && m.rating < minRating) return false
        if (genre != null && m.genre?.contains(genre, ignoreCase = true) != true) return false
        return true
    }

    fun genres(movies: List<Movie>): List<String> = movies.asSequence()
        .flatMap { (it.genre ?: "").split(',', '/', '|').asSequence() }
        .map { g -> g.trim().replaceFirstChar { it.uppercase() } }
        .filter { it.length > 1 }
        .distinct()
        .sorted()
        .toList()

    // Recherche (texte ou dictée)

    private val fillers = listOf(
        "je voudrais regarder", "je voudrais voir", "je veux regarder", "je veux voir",
        "est-ce que tu as", "tu as", "mets moi", "mets-moi", "mets", "lance", "joue",
        "regarder", "cherche", "trouve", "le film", "la serie", "les films", "les series",
        "un film", "une serie", "film", "serie", "s'il te plait", "stp"
    )
    private val numbers = mapOf(
        "un" to "1", "deux" to "2", "trois" to "3", "quatre" to "4", "cinq" to "5",
        "six" to "6", "sept" to "7", "huit" to "8", "neuf" to "9", "dix" to "10"
    )
    private val punctuation = Regex("""[^\p{L}\p{N}' -]""")

    fun cleanQuery(text: String): String {
        var s = punctuation.replace(fold(text), " ").trim().replace(Regex("\\s+"), " ")
        var changed = true
        while (changed) {
            changed = false
            for (f in fillers) {
                if (s == f || s.startsWith("$f ")) {
                    s = s.removePrefix(f).trim()
                    changed = true
                }
            }
        }
        return s.split(" ").filter { it.isNotEmpty() }.joinToString(" ") { numbers[it] ?: it }
    }

    fun <T> rank(items: List<T>, query: String, name: (T) -> String, limit: Int = 40): List<T> {
        val words = query.split(" ").filter { it.length > 1 || it.toIntOrNull() != null }
        if (words.isEmpty()) return emptyList()
        return items.mapNotNull { item ->
            val key = sortKey(name(item))
            if (!words.all { key.contains(it) }) return@mapNotNull null
            var score = 0
            if (key == query) score += 300
            if (key.startsWith(query)) score += 150
            if (key.startsWith(words[0])) score += 50
            score -= key.length / 3
            score to item
        }.sortedByDescending { it.first }.take(limit).map { it.second }
    }
}

/// Icône et bannière de l'appli (écran d'accueil du Fire Stick) dans la couleur du thème
object AppIcon {
    private fun alias(theme: KingThemeChoice) =
        "com.king365.fire.Launcher" + theme.name.lowercase().replaceFirstChar { it.uppercase() }

    fun apply(context: Context, theme: KingThemeChoice) {
        runCatching {
            val pm = context.packageManager
            val enabled = android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            val disabled = android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            val flags = android.content.pm.PackageManager.DONT_KILL_APP
            // D'abord activer la nouvelle icône, ensuite seulement désactiver les autres
            pm.setComponentEnabledSetting(android.content.ComponentName(context.packageName, alias(theme)), enabled, flags)
            KingThemeChoice.entries.filter { it != theme }.forEach { other ->
                pm.setComponentEnabledSetting(android.content.ComponentName(context.packageName, alias(other)), disabled, flags)
            }
        }
    }
}
