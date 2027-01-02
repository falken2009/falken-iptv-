package com.king365.fire

import android.content.Context
import android.net.Uri
import android.view.KeyEvent
import android.widget.FrameLayout
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

// ---------- Lecteur VLC (secours) ----------

/// Deuxième lecteur, utilisé quand celui de la Fire TV n'arrive pas à lire une chaîne
/// (écran noir, pause, format non pris en charge) : VLC lit pratiquement tous les flux.
class VlcEngine(context: Context) {
    private val libVlc = LibVLC(
        context.applicationContext,
        arrayListOf("--network-caching=800", "--live-caching=800", "--clock-jitter=0", "--clock-synchro=0", "--stats",
            // Sortie son OpenSL ES : se remet mieux que AudioTrack quand le format du son change (M6…)
            "--aout=opensles", "--no-spdif")
    )
    val player = MediaPlayer(libVlc)

    /// Arrêter / lancer un flux peut bloquer plusieurs secondes (réseau) : on le fait hors de l'écran,
    /// sinon l'image se fige, le zapping traîne et Android finit par fermer l'appli
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile var busy = false
        private set
    @Volatile private var released = false
    @Volatile private var generation = 0

    /// Chaînes en direct : relais qui saute ce que le serveur renvoie en double après une coupure
    @Volatile private var relay: TsRelay? = null

    /// Lien à ouvrir : celui du relais pour un direct en .ts, sinon le lien lui-même
    private fun through(url: String, live: Boolean): String {
        val last = url.substringBefore('?').substringAfterLast('/')
        val ts = last.endsWith(".ts", ignoreCase = true) || (last.isNotEmpty() && last.all { it.isDigit() })
        if (!live || !ts || !url.startsWith("http", ignoreCase = true)) return url
        return runCatching {
            val r = relay ?: TsRelay({ Http.userAgent }, { Journal.log(it) }).also { relay = it }
            r.open(url)
        }.getOrElse { Journal.log("Relais indisponible"); url }
    }

    /// Autre sortie son de la Fire TV (AudioTrack), pour les chaînes muettes avec la sortie habituelle
    @Volatile var otherOutput = false
    private var outputInUse = false

    /// Chaîne au son difficile : réserve plus grande et recalage d'horloge normal de VLC (son et image ensemble),
    /// et bonne piste son choisie dès l'ouverture
    @Volatile var careful = false
    @Volatile var startTrack = 0
    /// Fluidité : 0 = normal (0,8 s de réserve), 1 = 2,5 s, 2 = 5 s. Pour les chaînes qui arrivent par à-coups
    @Volatile var smooth = 0
    /// Décalage du son réglé à la main (ms, positif = son plus tard)
    @Volatile var delayMs = 0
    /// Change à chaque ouverture : le décalage est à redonner à VLC
    val opening: Int get() = generation

    fun applyDelay(): Boolean =
        runCatching { ready && player.setAudioDelay(delayMs * 1000L) }.getOrDefault(false)

    /// live : VLC ne doit pas rouvrir le flux tout seul après une coupure. Il le faisait en silence, et le
    /// serveur renvoyait les dernières secondes (la même pub plusieurs fois) : c'est l'appli qui s'en charge.
    fun play(url: String, startAtMs: Long? = null, live: Boolean = true) {
        if (released) return   // touche appuyée pendant la fermeture du lecteur : plantait
        val gen = ++generation
        busy = true
        Journal.log("VLC ouvre ${url.substringBefore('?').substringAfterLast('/').take(30)}")
        worker.execute {
            // Zapping rapide : seul le dernier choix est lancé
            if (released || gen != generation) { busy = false; return@execute }
            runCatching {
                player.stop()
                // Après l'arrêt de VLC : la connexion au serveur se ferme avant d'ouvrir la suivante
                relay?.close()
                val media = Media(libVlc, Uri.parse(through(url, live)))
                media.setHWDecoderEnabled(true, false)
                media.addOption(":http-user-agent=${Http.userAgent}")
                media.addOption(if (live) ":no-http-reconnect" else ":http-reconnect")
                // Démarrage rapide : petite mémoire tampon, pas d'attente de synchronisation d'horloge
                if (live && (careful || smooth > 0)) {
                    media.addOption(":network-caching=${when (smooth) { 0 -> 2000; 1 -> 2500; else -> 5000 }}")
                    media.addOption(":clock-jitter=5000")
                    media.addOption(":clock-synchro=-1")
                    if (startTrack > 0) media.addOption(":audio-track=$startTrack")
                } else {
                    media.addOption(":network-caching=800")
                    media.addOption(":clock-jitter=0")
                    media.addOption(":clock-synchro=0")
                }
                startAtMs?.let { media.addOption(":start-time=${it / 1000}") }
                if (otherOutput != outputInUse) {
                    outputInUse = otherOutput
                    player.setAudioOutput(if (otherOutput) "android_audiotrack" else "opensles_android")
                }
                player.media = media
                media.release()
                player.play()
            }.onFailure { Journal.log("VLC erreur ${it.javaClass.simpleName}") }
            busy = false
        }
    }

    /// VLC peut répondre tout de suite (ni en train de changer de vidéo, ni fermé)
    val ready: Boolean get() = !busy && !released

    fun stop() {
        if (released) return
        busy = true
        worker.execute {
            if (!released) runCatching { player.stop() }
            relay?.close()
            busy = false
        }
    }

    /// Compteurs de lecture (son décodé, images affichées) pour repérer un son coupé
    fun stats(): Pair<Int, Int>? = runCatching {
        if (busy || released) return null
        val media = player.media ?: return null
        val s = media.stats
        media.release()
        // Tampons son réellement joués (decodedAudio peut avancer alors que plus rien ne sort)
        s?.let { it.playedAbuffers to it.displayedPictures }
    }.getOrNull()

    /// Images affichées et images perdues (trop en retard pour être montrées)
    fun pictures(): Pair<Int, Int>? = runCatching {
        if (busy || released) return null
        val media = player.media ?: return null
        val s = media.stats
        media.release()
        s?.let { it.displayedPictures to it.lostPictures }
    }.getOrNull()

    /// Octets reçus depuis le début de la lecture (pour mesurer le débit)
    fun readBytes(): Long? = runCatching {
        if (busy || released) return null
        val media = player.media ?: return null
        val s = media.stats
        media.release()
        s?.readBytes?.toLong()
    }.getOrNull()

    /// Pistes son proposées par la chaîne (numéros VLC)
    fun audioTrackIds(): List<Int> = runCatching {
        if (busy || released) emptyList() else player.audioTracks?.map { it.id }?.filter { it != -1 } ?: emptyList()
    }.getOrDefault(emptyList())

    fun currentAudioTrack(): Int = runCatching { if (busy || released) -1 else player.audioTrack }.getOrDefault(-1)

    fun selectAudioTrack(id: Int): Boolean =
        runCatching { !busy && !released && player.setAudioTrack(id) }.getOrDefault(false)

    /// Pour le journal : format des pistes son (Dolby, AAC…)
    fun audioInfo(): String = runCatching {
        val media = player.media ?: return "?"
        val list = (0 until media.trackCount).mapNotNull { media.getTrack(it) }
            .filterIsInstance<org.videolan.libvlc.interfaces.IMedia.AudioTrack>()
            .map { "${it.codec} ${it.channels}c ${it.language ?: ""}".trim() }
        media.release()
        list.joinToString(", ").ifEmpty { "aucune piste" }
    }.getOrDefault("?")

    /// Piste son désactivée après un changement dans le flux : on remet la première disponible
    fun restoreAudioTrack(): Boolean = runCatching {
        if (busy || released) return false
        if (player.audioTrack != -1) return false
        val track = player.audioTracks?.firstOrNull { it.id != -1 } ?: return false
        player.setAudioTrack(track.id)
    }.getOrDefault(false)

    /// Son bloqué : on éteint et on rallume la piste, sans rouvrir la chaîne (donc sans revenir en arrière)
    fun resetAudio(): Boolean = runCatching {
        if (busy || released) return false
        val now = player.audioTrack
        val id = if (now != -1) now else player.audioTracks?.firstOrNull { it.id != -1 }?.id ?: return false
        player.setAudioTrack(-1)
        player.setAudioTrack(id)
    }.getOrDefault(false)

    fun release() {
        if (released) return
        runCatching { player.setEventListener(null) }
        runCatching { player.detachViews() }
        released = true
        worker.execute {
            runCatching { player.stop() }
            relay?.release()
            runCatching {
                player.release()
                libVlc.release()
            }
        }
        worker.shutdown()
    }
}

/// Réglage du son qui marche pour une chaîne (rang de la piste, autre sortie) : repris directement la fois suivante
object SoundMemory {
    private var prefs: android.content.SharedPreferences? = null
    fun init(context: Context) { prefs = context.getSharedPreferences("sonChaines", Context.MODE_PRIVATE) }
    private fun key(url: String) = url.substringBefore('?').substringAfterLast('/').substringBeforeLast('.')
    fun get(url: String): Pair<Int, Boolean>? =
        prefs?.getString(key(url), null)?.split('|')?.let { (it[0].toIntOrNull() ?: 0) to (it.getOrNull(1) == "1") }
    fun set(url: String, track: Int, other: Boolean) {
        prefs?.edit()?.putString(key(url), "$track|${if (other) 1 else 0}")?.apply()
    }
    /// Fluidité retenue pour cette chaîne : 0 à 2 = VLC avec plus ou moins de réserve, 3 = lecteur de la Fire TV
    fun smooth(url: String): Int = prefs?.getInt("f-" + key(url), 0) ?: 0
    fun setSmooth(url: String, level: Int) { prefs?.edit()?.putInt("f-" + key(url), level)?.apply() }
    fun forget(url: String) { prefs?.edit()?.remove(key(url))?.remove("d-" + key(url))?.apply() }
    /// Décalage du son réglé pour cette chaîne (ms)
    fun delay(url: String): Int = prefs?.getInt("d-" + key(url), 0) ?: 0
    fun setDelay(url: String, ms: Int) { prefs?.edit()?.putInt("d-" + key(url), ms)?.apply() }
}

/// Mémorise les chaînes que le lecteur de la Fire TV n'arrive pas à lire : elles démarrent
/// directement avec VLC la fois suivante
object VlcMemory {
    private val set = java.util.Collections.synchronizedSet(HashSet<String>())
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences("vlcChannels", Context.MODE_PRIVATE)
        set.addAll(prefs?.getStringSet("urls", emptySet()) ?: emptySet())
    }

    private fun id(url: String) = url.substringBefore('?').substringAfter("://").substringBeforeLast('.')

    fun contains(url: String) = id(url) in set

    /// Extensions que le lecteur de la Fire TV ne sait pas lire
    private val vlcOnly = setOf("avi", "wmv", "flv", "divx", "xvid", "mpg", "mpeg", "vob", "rmvb", "rm", "3gp", "m2ts", "ogv", "asf")

    fun needsVlc(url: String) = url.substringBefore('?').substringAfterLast('.', "").lowercase() in vlcOnly

    fun remember(url: String) {
        if (set.add(id(url))) prefs?.edit()?.putStringSet("urls", set.toList().takeLast(500).toSet())?.apply()
    }
}

/// Écran VLC qui reçoit les touches de la télécommande
class VlcView(context: Context) : FrameLayout(context) {
    val layout = VLCVideoLayout(context)

    /// Image affichée, réduite (VLC est branché sur une TextureView pour pouvoir la lire)
    fun frame(w: Int = 32, h: Int = 18): android.graphics.Bitmap? {
        fun find(v: android.view.View): android.view.TextureView? = when (v) {
            is android.view.TextureView -> v
            is android.view.ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) }
            else -> null
        }
        val t = find(layout) ?: return null
        return if (t.isAvailable) runCatching { t.getBitmap(w, h) }.getOrNull() else null
    }
    var onKey: ((Int) -> Boolean)? = null

    init {
        addView(layout, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        keepScreenOn = true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && onKey?.invoke(event.keyCode) == true) return true
        // Les relâchements des touches gérées ne doivent pas aller plus loin
        if (event.action == KeyEvent.ACTION_UP && event.keyCode in handledKeys) return true
        return super.dispatchKeyEvent(event)
    }

    private val handledKeys = setOf(
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND
    )
}
