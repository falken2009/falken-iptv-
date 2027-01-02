package com.king365.fire

import android.annotation.SuppressLint
import android.content.Context
import android.view.KeyEvent
import androidx.compose.foundation.layout.widthIn
import org.videolan.libvlc.MediaPlayer
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.ForwardingPlayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay

/// Crée un lecteur ExoPlayer avec le bon identifiant d'appli et les redirections http ↔ https
@OptIn(UnstableApi::class)
fun buildExoPlayer(context: Context): ExoPlayer {
    val renderers = DefaultRenderersFactory(context)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        .setEnableDecoderFallback(true)
    val http = DefaultHttpDataSource.Factory()
        .setUserAgent(Http.userAgent)
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(12_000)
        .setReadTimeoutMs(25_000)
    // Flux TS des fournisseurs IPTV : sans ces options, certaines chaînes restent figées au démarrage
    val extractors = DefaultExtractorsFactory()
        .setTsExtractorFlags(
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
        )
        .setTsExtractorTimestampSearchBytes(1500 * 188)
    val sources = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http), extractors)
    // Démarre dès 1 seconde de vidéo reçue (chaînes plus rapides à lancer),
    // puis garde une bonne réserve pour encaisser les ralentissements du réseau
    val buffer = DefaultLoadControl.Builder()
        .setBufferDurationsMs(15_000, 50_000, 1_000, 2_500)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
    return ExoPlayer.Builder(context, renderers)
        .setMediaSourceFactory(sources)
        .setLoadControl(buffer)
        .build()
}

/// Lecteur qui transforme les flèches haut/bas en zapping et le bouton ≡ en minuteur de veille,
/// quand les commandes de lecture sont masquées
@OptIn(UnstableApi::class)
@SuppressLint("ViewConstructor")
class ZapPlayerView(context: Context) : PlayerView(context) {
    var onZap: ((Int) -> Unit)? = null
    var onMenu: (() -> Unit)? = null
    var onBack: (() -> Unit)? = null
    /// Replay : saut en avant ou en arrière (millisecondes) avec haut/bas, pour passer les pubs
    var onSkip: ((Long) -> Unit)? = null
    /// Direct : retour au début du programme en cours (et retour au direct ensuite)
    var onRestart: (() -> Unit)? = null
        set(value) {
            field = value
            restartButton.visibility = if (value != null) View.VISIBLE else View.GONE
        }
    /// Le menu de la vidéo s'affiche ou se cache (pour la barre d'infos de la chaîne)
    var onControllerVisible: ((Boolean) -> Unit)? = null

    /// Boutons ▲ ▼ à droite : ils apparaissent avec les commandes de lecture et se cachent avec elles
    private val sideBar = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun sideButton(label: String, description: String, action: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 24f
        setTextColor(android.graphics.Color.WHITE)
        gravity = Gravity.CENTER
        contentDescription = description
        isFocusable = true
        isClickable = true
        fun paint(focused: Boolean) {
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (focused) KingRed.toArgb() else 0xB3000000.toInt())
                setStroke(dp(2), if (focused) android.graphics.Color.WHITE else 0x40FFFFFF)
            }
            scaleX = if (focused) 1.1f else 1f
            scaleY = scaleX
        }
        paint(false)
        setOnFocusChangeListener { _, focused -> paint(focused) }
        setOnClickListener { action() }
    }

    private val restartButton: TextView by lazy {
        sideButton("⏮", "Début du programme") { onRestart?.invoke() }.apply { visibility = View.GONE }
    }

    init {
        listOf(
            sideButton("▲", "Chaîne précédente") { onZap?.invoke(-1) },
            sideButton("▼", "Chaîne suivante") { onZap?.invoke(1) },
            restartButton
        ).forEach { button ->
            sideBar.addView(button, LinearLayout.LayoutParams(dp(64), dp(64)).apply { bottomMargin = dp(14) })
        }
        addView(
            sideBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { marginEnd = dp(28) }
        )
        setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            val show = visibility == View.VISIBLE && (onZap != null || onRestart != null)
            sideBar.visibility = if (show) View.VISIBLE else View.GONE
            onControllerVisible?.invoke(visibility == View.VISIBLE)
            // Menu caché : le lecteur reprend la main, sinon les flèches ne zappent plus
            if (visibility != View.VISIBLE) keepFocus()
        })
    }

    /// Redonne le focus au lecteur (après un zapping ou quand le menu se cache)
    fun keepFocus(force: Boolean = false) {
        post {
            if (force || (!isControllerFullyVisible && (!hasFocus() || sideBar.hasFocus()))) {
                val before = descendantFocusability
                descendantFocusability = FOCUS_BLOCK_DESCENDANTS
                requestFocus()
                descendantFocusability = before
            }
        }
    }

    /// Carte « épisode suivant » affichée : OK = vrai, Retour = faux
    var onCard: ((Boolean) -> Unit)? = null
        set(value) {
            if (value != null && field == null) hideController()
            controllerAutoShow = value == null
            field = value
        }
    private var cardKey = 0
    /// Chaîne en direct lue par la Fire TV pour la fluidité : ⏪ revient au réglage normal (VLC)
    var onBackToVlc: (() -> Unit)? = null
    /// Fin d'un épisode : ▼ passe au suivant
    var onNext: (() -> Unit)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
        val down = event.action == KeyEvent.ACTION_DOWN
        // La touche doit avoir été enfoncée pendant que la carte était là
        if (cardKey == code && !down) { cardKey = 0; return true }
        if (cardKey == code && event.repeatCount > 0) return true
        onCard?.let { card ->
            if (down && event.repeatCount == 0 && (ok || code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE)) {
                cardKey = code
                card(ok)
                return true
            }
        }
        onBackToVlc?.let { back ->
            if (code == KeyEvent.KEYCODE_MEDIA_REWIND) {
                if (down && event.repeatCount == 0) back()
                return true
            }
        }
        onNext?.let { next ->
            if (down && event.repeatCount == 0 && code == KeyEvent.KEYCODE_DPAD_DOWN && !isControllerFullyVisible) {
                cardKey = code
                next()
                return true
            }
        }
        // Retour : quitte toujours la vidéo (le lecteur ne doit jamais garder cette touche)
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) onBack?.invoke()
            return true
        }
        // En direct, haut/bas zappent tout de suite, même avec le menu de la vidéo affiché
        // (sauf quand on se déplace dans les boutons ▲ ▼ de droite)
        val zap = onZap
        val zapKey = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
        if (zapKey && zap != null && !sideBar.hasFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                hideController()
                val up = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP
                zap(if (up) -1 else 1)
            }
            return true // le relâchement aussi : sinon le menu de la vidéo réapparaîtrait
        }
        val skip = onSkip
        if (zapKey && skip != null && zap == null && !sideBar.hasFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val up = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP
                skip(if (up) -SKIP_MS else SKIP_MS)
            }
            return true
        }
        val restart = onRestart
        if (restart != null && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && !isControllerFullyVisible) {
            if (event.action == KeyEvent.ACTION_DOWN) restart()
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && !isControllerFullyVisible) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> onMenu?.let { it(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

/// Saut du replay pour passer les pubs : 2 minutes
const val SKIP_MS = 120_000L

/// Lecteur plein écran : direct (TS, HLS), films et séries (MP4, MKV, AVI…), langues et sous-titres,
/// commandes Alexa, zapping, épisode suivant automatique et minuteur de veille
@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(item: PlayItem, onExit: () -> Unit) {
    val context = LocalContext.current
    var current by remember { mutableStateOf(item) }
    /// Chaîne en direct d'où on est parti pour revoir le programme depuis son début
    var liveOrigin by remember { mutableStateOf<PlayItem?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var upNext by remember { mutableStateOf<PlayItem?>(null) }
    var countdown by remember { mutableIntStateOf(10) }
    var sleepEnd by remember { mutableStateOf<Long?>(null) }
    var banner by remember { mutableStateOf<String?>(null) }
    /// Petite ligne de diagnostic en haut à droite (débit, autres qualités, version)
    var diag by remember { mutableStateOf("") }
    // Barre d'infos de la chaîne (en bas) : visible avec le menu de la vidéo
    var controlsVisible by remember { mutableStateOf(false) }
    var infoFlash by remember { mutableStateOf(false) }
    var infoTick by remember { mutableIntStateOf(0) }
    var programmes by remember { mutableStateOf<List<Programme>>(emptyList()) }
    var bannerTick by remember { mutableIntStateOf(0) }

    val player = remember { buildExoPlayer(context) }
    // Lecteur VLC de secours (créé seulement si besoin)
    var useVlc by remember { mutableStateOf(false) }
    var vlcPaused by remember { mutableStateOf(false) }
    var vlcRetries by remember { mutableIntStateOf(0) }
    val vlcHolder = remember { arrayOfNulls<VlcEngine>(1) }
    val vlcViewHolder = remember { arrayOfNulls<VlcView>(1) }
    fun vlc(): VlcEngine = vlcHolder[0] ?: VlcEngine(context).also { vlcHolder[0] = it }
    val voiceSession = remember { arrayOfNulls<android.media.session.MediaSession>(1) }
    val latest by rememberUpdatedState(current)

    fun saveProgress() {
        val playing = latest
        val key = playing.resumeKey ?: return
        vlcHolder[0]?.let { v ->
            if (useVlc) {
                if (v.busy) return   // vidéo en train de changer : la position est encore celle d'avant
                val length = v.player.length
                if (length > 0) Prefs.saveProgress(key, v.player.time, length, playing)
                return
            }
        }
        val duration = player.duration
        if (duration == C.TIME_UNSET || duration <= 0) return
        Prefs.saveProgress(key, player.currentPosition, duration, playing)
    }

    fun sibling(index: Int): PlayItem = current.siblings[index].copy(
        siblings = current.siblings, siblingIndex = index, autoNext = current.autoNext
    )

    /// Épisodes de la série, quand on a repris depuis « Continuer à regarder » (sans la liste)
    var queue by remember { mutableStateOf<List<PlayItem>>(emptyList()) }
    /// Générique de fin : carte affichée, compte à rebours (si la série est connue), fin d'épisode proche
    var creditsOn by remember { mutableStateOf(false) }
    var creditsLeft by remember { mutableIntStateOf(-1) }
    var creditsDismissed by remember { mutableStateOf(false) }
    var nearEnd by remember { mutableStateOf(false) }

    /// Épisode qui suit celui en cours, ou null
    fun nextEpisode(): PlayItem? {
        val now = latest
        if (now.live || !Premium.active) return null
        val list = if (now.autoNext) now.siblings else queue
        val i = if (now.autoNext) now.siblingIndex else list.indexOfFirst { it.resumeKey == now.resumeKey }
        if (i < 0 || i + 1 >= list.size) return null
        val next = list[i + 1]
        return next.copy(
            siblings = list, siblingIndex = i + 1, autoNext = true,
            startAt = next.resumeKey?.let { Prefs.progress(it)?.position }
        )
    }

    fun seriesKey(p: PlayItem) = p.seriesId ?: p.title.substringBefore(" · ")

    /// Temps restant et durée de la vidéo en cours (ms), ou null
    fun timeLeft(): Pair<Long, Long>? {
        val v = vlcHolder[0]
        val (pos, len) = if (useVlc) {
            if (v == null || v.busy) return null
            v.player.time to v.player.length
        } else player.currentPosition to player.duration
        return if (len > 0 && pos >= 0) (len - pos) to len else null
    }

    fun show(text: String) {
        banner = text
        bannerTick++
    }

    fun play(next: PlayItem) {
        saveProgress()
        upNext = null
        error = null
        creditsOn = false
        creditsDismissed = false
        nearEnd = false
        current = next
    }

    /// Passe à l'épisode suivant pendant le générique ; `learn` : retient où le générique commence
    fun skipToNext(learn: Boolean) {
        val next = nextEpisode() ?: return
        val now = latest
        if (learn) timeLeft()?.let { (left, _) -> if (left > 5_000) Prefs.learnCredits(seriesKey(now), left) }
        play(next)
        now.resumeKey?.let { Prefs.markWatched(it) }
        show("▶ ${next.title}")
    }

    var retries by remember { mutableIntStateOf(0) }
    /// Versions (HD, FHD, SD…) déjà essayées pour la chaîne en panne ; vidé quand on change de chaîne
    val qualityTried = remember { HashSet<String>() }
    /// ⏪ en direct : essaie une autre piste son, puis l'autre sortie son
    var soundPresses by remember { mutableIntStateOf(0) }
    /// Réglage du son ouvert avec ⏪ : heure de la dernière touche (0 = fermé)
    var soundPanel by remember { mutableLongStateOf(0L) }
    var soundDelay by remember { mutableIntStateOf(0) }
    /// ▲ dans le réglage : image plus fluide
    var smoothPresses by remember { mutableIntStateOf(0) }
    var lastZap by remember { mutableLongStateOf(0L) }
    var zapBurst by remember { mutableStateOf(false) }
    var lastRightPress by remember { mutableLongStateOf(0L) }

    /// Le lecteur de la Fire TV n'y arrive pas : on passe sur VLC (et on s'en souvient pour cette chaîne)
    fun switchToVlc() {
        if (useVlc) return
        VlcMemory.remember(latest.url)
        if (latest.live && SoundMemory.smooth(latest.url) == 3) SoundMemory.setSmooth(latest.url, 2)
        player.stop()
        error = null
        vlcRetries = 0
        useVlc = true
        show("Lecture avec VLC…")
    }

    // Lien en cours : celui de la chaîne, ou son autre format (.ts ⇄ .m3u8) si celui-là marche mieux
    var playingUrl by remember { mutableStateOf("") }

    fun reconnect() {
        retries++
        // Un essai sur deux dans l'autre format : beaucoup de chaînes ne marchent que dans l'un des deux
        val alt = LiveFormat.alternate(latest.url)
        val url = if (alt != null && playingUrl == latest.url) alt else latest.url
        if (alt != null) {
            if (url == alt) LiveFormat.remember(latest.url) else LiveFormat.forget(latest.url)
        }
        show(if (url != playingUrl && alt != null) "Essai dans un autre format…" else "Reconnexion…")
        playingUrl = url
        // Ferme d'abord l'ancienne connexion (abonnements limités à un écran)
        player.stop()
        player.setMediaItem(MediaItem.fromUri(url))
        player.playWhenReady = true
        player.prepare()
    }

    // (Re)charge la vidéo quand l'élément change (zapping, épisode suivant)
    LaunchedEffect(current) {
        retries = 0
        vlcRetries = 0
        vlcPaused = false
        // Mémorise la chaîne : redémarrage sur la dernière vue, et bouton « chaîne précédente »
        Prefs.rememberChannel(current)
        // Formats que le lecteur de la Fire TV ne lit pas (AVI, WMV, DivX…) : VLC directement, sans attendre l'échec
        // Chaîne qui a fermé l'appli deux fois : on repart sans réglage de son ; trois fois : lecteur de la Fire TV
        val crashes = if (current.live) Journal.Garde.crashes(current.url) else 0
        if (crashes == 2) SoundMemory.forget(current.url)
        useVlc = (current.live && Prefs.liveWithVlc && crashes < 3) || VlcMemory.contains(current.url) || VlcMemory.needsVlc(current.url)
        // Chaîne plus fluide avec le lecteur de la Fire TV
        if (current.live && SoundMemory.smooth(current.url) == 3 && !VlcMemory.needsVlc(current.url)) useVlc = false
        if (useVlc) {
            player.stop()
            return@LaunchedEffect
        }
        // Chaîne qui a déjà eu besoin de l'autre format : on commence directement par celui-là
        val start = if (current.live && LiveFormat.prefersAlternate(current.url))
            LiveFormat.alternate(current.url) ?: current.url else current.url
        playingUrl = start
        // Reprise : on demande directement la bonne position (au lieu de charger le début puis de sauter)
        val resumeAt = current.startAt
        if (resumeAt != null) player.setMediaItem(MediaItem.fromUri(start), resumeAt)
        else player.setMediaItem(MediaItem.fromUri(start))
        player.playWhenReady = true
        player.prepare()
    }

    // VLC : lance la chaîne (au passage sur VLC ou en zappant), se reconnecte, ou affiche un message clair
    LaunchedEffect(current, useVlc) {
        if (!useVlc) {
            vlcHolder[0]?.stop()
            return@LaunchedEffect
        }
        val engine = vlc()
        val failMessage = "Impossible de lire « ${current.title} ».\n" +
            "La chaîne est peut-être hors ligne, ou tous tes écrans sont utilisés " +
            "(vérifie dans Réglages → Tester la connexion)."
        var everPlayed = false
        var waited = 0
        var audioChanged = false
        /// Pannes de la chaîne : ne revient à 0 qu'après 30 s de lecture sans souci
        var failures = 0
        var stableSince = 0L
        /// Lien réellement ouvert (la chaîne, ou son autre format)
        val hls = if (current.live) LiveFormat.alternate(current.url)?.takeIf { ".m3u8" in it } else null
        var vlcUrl = current.url
        /// Coupures du serveur pendant une lecture qui marchait
        val cuts = ArrayList<Long>()

        fun retry(reason: String) {
            val now = latest
            // La chaîne marchait bien : on rouvre le même format. L'autre démarre en retard sur le direct
            // et faisait revoir plusieurs fois la même pub.
            val wasStable = stableSince != 0L && System.currentTimeMillis() - stableSince > 30_000
            stableSince = 0L
            Journal.log("VLC relance : $reason (${if (".m3u8" in vlcUrl) "HLS" else "TS"})")
            // Les coupures courtes sont recollées par le relais (TsRelay). On n'arrive ici que s'il a abandonné :
            // à la deuxième fois, on passe en HLS.
            if (wasStable) {
                val t = System.currentTimeMillis()
                cuts.removeAll { t - it > 10 * 60_000 }
                cuts.add(t)
                if (hls != null && vlcUrl != hls && cuts.size >= 2) {
                    vlcUrl = hls
                    Journal.log("Coupures répétées : passage en HLS")
                }
            }
            failures++
            if (vlcRetries >= 3 || (now.live && failures >= 4)) {
                // Chaîne en panne dans cette qualité : on essaie la même en FHD, SD, H265…
                if (now.live) {
                    now.streamId?.let { qualityTried.add(it) }
                    val other = qualityAlternative(now, qualityTried)
                    if (other != null) {
                        other.streamId?.let { qualityTried.add(it) }
                        engine.stop()
                        failures = 0
                        show("${qualityLabel(now.title)} indisponible : passage en ${qualityLabel(other.title)}")
                        play(other)
                        return
                    }
                }
                engine.stop()
                error = failMessage
                return
            }
            vlcRetries++
            // Un essai sur deux dans l'autre format de la chaîne (.ts ⇄ .m3u8)
            val alt = if (now.live) LiveFormat.alternate(now.url) else null
            show("Reconnexion…")
            waited = 0
            vlcUrl = when {
                wasStable -> vlcUrl
                alt != null && vlcUrl == now.url -> alt
                else -> now.url
            }
            engine.play(vlcUrl, live = now.live)
        }

        engine.player.setEventListener { ev ->
            when (ev.type) {
                MediaPlayer.Event.Playing -> {
                    everPlayed = true
                    vlcRetries = 0
                    error = null
                }
                MediaPlayer.Event.EncounteredError -> retry("erreur")
                // La chaîne change de piste son en cours de route : on remet une piste si elle a disparu
                MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted, MediaPlayer.Event.ESSelected ->
                    if (ev.esChangedType == org.videolan.libvlc.interfaces.IMedia.Track.Type.Audio) audioChanged = true
                MediaPlayer.Event.EndReached -> {
                    val now = latest
                    when {
                        now.live -> retry("flux coupé") // un direct ne se termine pas : le flux a coupé
                        nextEpisode() != null -> { creditsOn = false; upNext = nextEpisode() }
                        else -> onExit()
                    }
                }
            }
        }
        // Zapping : on attend que la télécommande se calme avant d'ouvrir la chaîne.
        // Si une autre chaîne est choisie entre-temps, cet effet est annulé et rien n'est ouvert
        // (ouvrir / fermer des flux à la chaîne faisait planter VLC).
        // Plusieurs changements d'affilée : on attend un peu plus avant d'ouvrir
        if (current.live) delay(if (zapBurst) 700 else 400)
        val savedSound = if (current.live) SoundMemory.get(current.url) else null
        engine.otherOutput = savedSound?.second == true
        engine.careful = savedSound != null
        engine.startTrack = savedSound?.first ?: 0
        engine.delayMs = if (current.live) SoundMemory.delay(current.url) else 0
        soundDelay = engine.delayMs
        soundPanel = 0L
        var delayedFor = -1
        var cleanReopen = false
        engine.smooth = if (current.live) SoundMemory.smooth(current.url).coerceAtMost(2) else 0
        var smoothSeen = smoothPresses
        var shown = -1
        var lost = -1
        val choppy = ArrayDeque<Boolean>()
        if (current.live) Journal.Garde.open(current.url)
        engine.play(vlcUrl, current.startAt, current.live)

        // Chaîne muette dès le départ : autres pistes son, puis autre sortie son, puis autre format
        var trackPending = savedSound?.first ?: 0
        var silent = 0
        var silentPictures = -1
        var tracksTried = 0
        var outputTried = false
        var formatTried = false
        var searching = false
        var gaveUp = false
        var pressesSeen = soundPresses

        /// Essai suivant ; faux quand tout a été essayé
        fun nextSound(manual: Boolean): Boolean {
            val ids = engine.audioTrackIds()
            silent = 0
            if (tracksTried + 1 < ids.size) {
                tracksTried++
                val now = ids.indexOf(engine.currentAudioTrack()).coerceAtLeast(0)
                val i = (now + 1) % ids.size
                engine.selectAudioTrack(ids[i])
                Journal.log("Son : essai de la piste ${i + 1} sur ${ids.size}")
                show("🔊 Piste son ${i + 1} sur ${ids.size}")
                if (manual) SoundMemory.set(latest.url, i, engine.otherOutput)
                return true
            }
            if (ids.isNotEmpty() && (manual || !outputTried)) {
                outputTried = true
                tracksTried = 0
                engine.otherOutput = !engine.otherOutput
                Journal.log("Son : autre sortie (${if (engine.otherOutput) "AudioTrack" else "OpenSL"})")
                show("🔊 Essai d'une autre sortie son…")
                if (manual) SoundMemory.set(latest.url, 0, engine.otherOutput)
                stableSince = 0L
                waited = 0
                engine.play(vlcUrl, live = true)
                return true
            }
            if (!manual && !formatTried && hls != null) {
                formatTried = true
                tracksTried = 0
                vlcUrl = if (vlcUrl == hls) latest.url else hls
                Journal.log("Son : essai de l'autre format")
                show("🔊 Essai dans un autre format…")
                stableSince = 0L
                waited = 0
                engine.play(vlcUrl, live = true)
                return true
            }
            return false
        }

        // Démarrage qui n'aboutit pas, ou direct figé : nouvel essai toutes les 8 secondes
        var lastAudio = -1
        var lastPictures = -1
        var mute = 0
        var softAudio = false
        var tick = 0
        var lastReconnect = 0L
        val reconnects = ArrayList<Long>()
        var frozenPictures = -1
        var frozenFor = 0
        var lastBytes = -1L
        var lowRate = 0
        var lastFrame: IntArray? = null
        var imageDiag = ""
        var placeholder = 0
        while (true) {
            delay(1_000)
            if (error != null || vlcPaused) { waited = 0; mute = 0; continue }
            if (engine.busy) continue   // chaîne en train de changer : on n'interroge pas VLC
            if (engine.player.isPlaying) {
                waited = 0
                val nowMs = System.currentTimeMillis()
                if (stableSince == 0L) stableSince = nowMs
                if (nowMs - stableSince > 30_000) failures = 0
                if (latest.live && nowMs - stableSince > 5 * 60_000) Journal.Garde.fine(latest.url)
                Journal.checkMemory()
                // Saccades : images perdues, ou trop peu d'images affichées, une bonne partie du temps
                if (latest.live) {
                    val p = engine.pictures()
                    if (p != null && shown >= 0 && p.first >= shown && nowMs - stableSince > 6_000) {
                        choppy.addLast(p.second - lost >= 2 || (p.first - shown) in 1..17)
                        while (choppy.size > 20) choppy.removeFirst()
                    }
                    if (p != null) { shown = p.first; lost = p.second }
                    val asked = smoothPresses != smoothSeen
                    smoothSeen = smoothPresses
                    val bad = choppy.count { it }
                    if (asked || (choppy.size >= 15 && bad >= 6 && engine.smooth < 2 && !searching)) {
                        val level = if (engine.smooth >= 2) 3 else engine.smooth + 1
                        Journal.log(if (asked) "Fluidité : niveau $level demandé" else "Saccades ($bad s sur ${choppy.size}) : niveau $level")
                        SoundMemory.setSmooth(latest.url, level)
                        choppy.clear(); shown = -1; lost = -1
                        stableSince = 0L; waited = 0; frozenFor = 0; frozenPictures = -1
                        silent = 0; silentPictures = -1; lastAudio = -1; lastPictures = -1; mute = 0
                        if (level < 3) {
                            show(if (level == 1) "Image plus fluide : réserve de 2,5 s" else "Image plus fluide : réserve de 5 s")
                            engine.smooth = level
                            engine.play(vlcUrl, live = true)
                        } else {
                            show("Image plus fluide : lecteur de la Fire TV")
                            val url = latest.url
                            engine.stop()
                            delay(1_500)      // laisse le serveur fermer la première connexion
                            playingUrl = url
                            player.setMediaItem(MediaItem.fromUri(url))
                            player.playWhenReady = true
                            player.prepare()
                            useVlc = false
                            return@LaunchedEffect
                        }
                        continue
                    }
                }
                // Image figée (ou message d'erreur fixe du fournisseur) : aucune nouvelle image depuis 8 s
                if (latest.live) {
                    val pics = engine.stats()?.second
                    if (pics != null && pics == frozenPictures) frozenFor++ else { frozenFor = 0; frozenPictures = pics ?: -1 }
                    // Chaîne qui tournait depuis plus d'une minute : on lui laisse le temps de repartir seule
                    // (petits blocages au passage des pubs), et on espace les relances
                    val settled = nowMs - stableSince > 60_000
                    reconnects.removeAll { nowMs - it > 10 * 60_000 }
                    val allowed = !settled || (frozenFor >= 25 && nowMs - lastReconnect > 45_000 && reconnects.size < 3)
                    if (frozenFor >= 8 && allowed) {
                        frozenFor = 0; frozenPictures = -1
                        if (settled) { lastReconnect = nowMs; reconnects.add(nowMs) }
                        retry("image figée")
                        continue
                    }
                }
                // Écran « chaîne momentanément indisponible » du fournisseur : une image fixe en boucle,
                // donc un débit minuscule (une vraie chaîne envoie bien plus de 40 Ko/s). Au bout de 5 s → autre qualité.
                if (latest.live) {
                    val bytes: Long? = null // mesure du débit retirée (inutile, et appel VLC de plus)
                    if (bytes != null && lastBytes >= 0 && bytes >= lastBytes) {
                        val rate = bytes - lastBytes
                        lowRate = if (rate < 40_000) lowRate + 1 else 0
                        val others = Session.liveChannels.firstOrNull { it.id == latest.streamId }?.let { me ->
                            val key = XmlTv.simplify(me.name)
                            Session.liveChannels.count { it.id != me.id && XmlTv.simplify(it.name) == key }
                        } ?: 0
                        diag = "VLC · ${rate / 1000} Ko/s · $others autre(s) qualité(s) · $imageDiag · v${BuildConfig.VERSION_CODE}"
                    }
                    lastBytes = bytes ?: -1
                    // Écran fixe à dominante bleue (celui du fournisseur) : image quasi immobile et surtout bleue
                    val bmp: android.graphics.Bitmap? = null // lecture de l'image désactivée : la TextureView faisait saccader la vidéo
                    if (bmp == null) {
                        imageDiag = "image ?"
                    } else {
                        val px = IntArray(bmp.width * bmp.height)
                        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                        bmp.recycle()
                        var sr = 0L; var sg = 0L; var sb = 0L
                        var diff = 0L
                        val prev = lastFrame
                        val same = prev != null && prev.size == px.size
                        for (i in px.indices) {
                            val c = px[i]
                            val r = (c shr 16) and 255
                            val g = (c shr 8) and 255
                            val b = c and 255
                            sr += r; sg += g; sb += b
                            if (same) {
                                val q = prev!![i]
                                diff += kotlin.math.abs(r - ((q shr 16) and 255)) + kotlin.math.abs(g - ((q shr 8) and 255)) + kotlin.math.abs(b - (q and 255))
                            }
                        }
                        val n = px.size
                        val ar = sr / n; val ag = sg / n; val ab = sb / n
                        val d = if (same) diff / (n * 3) else 99
                        lastFrame = px
                        // Écran du fournisseur : couleur moyenne nettement bleue et image (presque) immobile
                        // Mesuré sur l'écran Atlas Pro : R17 V14 B44, image totalement immobile (Δ0)
                        val blueScreen = ab >= 30 && ab >= ar * 2 && ab >= ag * 2
                        placeholder = if (blueScreen && d <= 2) placeholder + 1 else 0
                        imageDiag = "R$ar V$ag B$ab Δ$d ${if (placeholder > 0) "écran bleu $placeholder/4" else ""}"
                    }
                    if (placeholder >= 4) { lowRate = 5; placeholder = 0; lastFrame = null }
                    if (lowRate >= 5) {
                        lowRate = 0; lastBytes = -1
                        val now = latest
                        now.streamId?.let { qualityTried.add(it) }
                        val other = qualityAlternative(now, qualityTried)
                        if (other != null) {
                            other.streamId?.let { qualityTried.add(it) }
                            engine.stop()
                            show("${qualityLabel(now.title)} indisponible : passage en ${qualityLabel(other.title)}")
                            play(other)
                            return@LaunchedEffect
                        } else {
                            show("Chaîne indisponible chez le fournisseur, aucune autre qualité trouvée")
                        }
                    }
                }
                if (delayedFor != engine.opening && (engine.delayMs == 0 || engine.applyDelay())) delayedFor = engine.opening
                if (latest.live) {
                    if (soundPresses != pressesSeen) {
                        pressesSeen = soundPresses
                        Journal.log("Son : ${engine.audioInfo()}")
                        if (!nextSound(manual = true)) show("Cette chaîne n'envoie aucune piste son")
                        continue
                    }
                    // Piste qui marchait la dernière fois sur cette chaîne
                    if (trackPending > 0) {
                        engine.audioTrackIds().getOrNull(trackPending)?.let {
                            if (engine.currentAudioTrack() != it) engine.selectAudioTrack(it)
                            trackPending = 0
                        }
                    }
                    val s = engine.stats()
                    if (s != null && s.first > 0) {
                        silent = 0
                        if (searching) {
                            searching = false
                            val i = engine.audioTrackIds().indexOf(engine.currentAudioTrack()).coerceAtLeast(0)
                            if (vlcUrl == latest.url) SoundMemory.set(latest.url, i, engine.otherOutput)
                            Journal.log("Son trouvé : piste ${i + 1}")
                            show("🔊 Son trouvé")
                            // Son retrouvé en cours de route : il peut être décalé. On rouvre une fois, bien réglé dès le départ.
                            if (!cleanReopen) {
                                cleanReopen = true
                                engine.careful = true
                                engine.startTrack = i
                                stableSince = 0L; waited = 0; silentPictures = -1; lastAudio = -1; lastPictures = -1; mute = 0
                                engine.play(vlcUrl, live = true)
                                continue
                            }
                        }
                    } else if (s != null && !gaveUp) {
                        if (silentPictures >= 0 && s.second > silentPictures) silent++
                        if (silent >= 5) {
                            if (!searching) Journal.log("Chaîne muette : ${engine.audioInfo()}")
                            searching = true
                            if (!nextSound(manual = false)) {
                                gaveUp = true
                                Journal.log("Son introuvable")
                                show("🔇 Pas de son sur cette chaîne : essaie une autre qualité (▶ deux fois)")
                            }
                            silentPictures = -1
                            continue
                        }
                    }
                    silentPictures = s?.second ?: -1
                }
                // Son coupé (M6…) : la piste son disparaît ou plus aucun son n'est décodé alors que l'image avance
                if (audioChanged) {
                    audioChanged = false
                    if (engine.restoreAudioTrack()) { show("🔊 Son rétabli"); mute = 0; continue }
                }
                if (latest.live) {
                    if (engine.restoreAudioTrack()) { show("🔊 Son rétabli"); mute = 0; continue }
                    val s = engine.stats()
                    if (s != null) {
                        val (audio, pictures) = s
                        val imageMoves = lastPictures >= 0 && pictures != lastPictures
                        val soundStuck = lastAudio > 0 && audio == lastAudio
                        mute = if (imageMoves && soundStuck) mute + 1 else 0
                        if (mute == 0) softAudio = false
                        lastAudio = audio
                        lastPictures = pictures
                        val now = System.currentTimeMillis()
                        reconnects.removeAll { now - it > 10 * 60_000 }
                        // 3 s de silence : on rallume d'abord le son sans rouvrir la chaîne
                        if (mute == 3 && !softAudio) {
                            softAudio = true
                            Journal.log("Son bloqué : piste rallumée")
                            engine.resetAudio()
                            continue
                        }
                        // Toujours rien après 10 s : on rouvre. Au moins 45 s entre deux relances, 3 au plus en 10 min :
                        // des relances trop rapprochées ouvrent deux connexions et le fournisseur coupe
                        // (« limite de streams dépassée »)
                        if (mute >= 10 && now - lastReconnect > 45_000 && reconnects.size < 3) {
                            mute = 0; softAudio = false; stableSince = 0L; lastAudio = -1; lastPictures = -1
                            lastReconnect = now
                            reconnects.add(now)
                            show("🔊 Son perdu : reconnexion…")
                            engine.stop()
                            delay(1_500)          // laisse le serveur fermer l'ancienne connexion
                            Journal.log("VLC relance : son perdu")
                            engine.play(vlcUrl)
                        } else if (mute >= 10 && reconnects.size >= 3) {
                            mute = 0
                            show("🔊 Son coupé : appuie sur ▶ (droite) pour relancer")
                        }
                    }
                }
                continue
            }
            stableSince = 0L
            waited++
            if (waited >= 12) { waited = 0; retry("ne démarre pas") }
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                // Format que la Fire TV ne sait pas décoder : VLC tout de suite
                if (e.errorCode in listOf(
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                        PlaybackException.ERROR_CODE_DECODING_FAILED,
                        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                    )
                ) { switchToVlc(); return }
                // Direct : on retente tout seul, puis VLC prend le relais
                if (latest.live && retries >= 4) { switchToVlc(); return }
                if (latest.live && retries < 4) {
                    if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        player.seekToDefaultPosition()
                        player.prepare()
                    } else {
                        reconnect()
                    }
                    return
                }
                error = "Impossible de lire « ${latest.title} ».\n" +
                    when (e.errorCode) {
                        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "Le serveur refuse le flux (abonnement ou nombre d'écrans)."
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Problème de connexion."
                        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "Format non pris en charge par la Fire TV."
                        else -> "Le flux est peut-être hors ligne."
                    }
            }

            // Direct mis en pause par le système (son pris par une autre appli, Alexa…) : on relance
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && latest.live && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    player.playWhenReady = true
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && player.isPlaying) retries = 0
                // Un direct ne se termine pas : le flux a coupé, on se reconnecte
                if (state == Player.STATE_ENDED && latest.live) { reconnect(); return }
                if (state != Player.STATE_ENDED) return
                saveProgress()
                val now = latest
                val next = nextEpisode()
                if (next != null) {
                    creditsOn = false
                    upNext = next
                } else if (!now.live) {
                    onExit()
                }
            }
        }
        player.addListener(listener)
        onDispose {
            saveProgress()
            player.removeListener(listener)
            player.release()
            vlcHolder[0]?.release()
            Journal.Garde.close()
        }
    }

    // Direct figé (chargement sans fin ou pause non demandée) : on relance
    LaunchedEffect(player) {
        var stuck = 0
        var black = 0
        var everStarted = false
        var watched: PlayItem? = null
        var frozen = 0
        var lastPos = -1L
        var lastFrames = -1
        var lastAudio = -1
        var hadAudio = false
        var mute = 0
        while (true) {
            delay(2_000)
            if (watched !== latest) {
                watched = latest; everStarted = false; stuck = 0; frozen = 0; lastPos = -1L; lastFrames = -1
                lastAudio = -1; hadAudio = false; mute = 0
            }
            if (player.isPlaying) everStarted = true
            // Film ou épisode qui ne démarre pas au bout de 15 s : VLC prend le relais
            if (!latest.live && error == null && !useVlc) {
                if (player.isPlaying || !player.playWhenReady || everStarted) { stuck = 0; continue }
                stuck += 2
                if (stuck >= 12) { stuck = 0; switchToVlc() }
                continue
            }
            if (!latest.live || error != null || useVlc) { stuck = 0; black = 0; continue }
            if (player.isPlaying) {
                stuck = 0
                // Image figée : la lecture dit « en cours » mais plus aucune image n'avance (ou le temps est bloqué)
                val pos = player.currentPosition
                val frames = player.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount } ?: -1
                val posStill = pos == lastPos
                val framesStill = frames >= 0 && frames == lastFrames && player.videoSize.width > 0
                val still = posStill || framesStill
                lastPos = pos
                lastFrames = frames
                frozen = if (still) frozen + 2 else 0
                // Temps bloqué : 2 s suffisent. Images seules bloquées : 6 s (une image fixe est parfois normale)
                if (posStill && frozen >= 4 || frozen >= 8) {
                    frozen = 0
                    // On se reconnecte ; si ça fige encore, VLC prend le relais
                    if (retries >= 2) switchToVlc() else reconnect()
                    continue
                }
                if (!still) retries = 0
                // Son coupé : l'image avance mais plus aucun son n'est décodé (ou la piste son a disparu)
                val audio = player.audioDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount } ?: -1
                val audioAlive = player.audioFormat != null && audio >= 0 && audio != lastAudio
                if (audioAlive && lastAudio >= 0) hadAudio = true
                lastAudio = audio
                mute = if (hadAudio && !still && !audioAlive) mute + 2 else 0
                if (mute >= 2) {
                    mute = 0; hadAudio = false; lastAudio = -1
                    show("🔊 Son perdu : reconnexion…")
                    if (retries >= 2) switchToVlc() else reconnect()
                    continue
                }
                // Le son passe mais pas l'image (écran noir) : VLC prend le relais
                black = if (player.videoSize.width == 0) black + 2 else 0
                if (black >= 8) { black = 0; switchToVlc() }
                continue
            }
            if (!player.playWhenReady) continue // pause demandée avec la télécommande
            stuck += 2
            if (stuck >= 10) {
                stuck = 0
                if (retries >= 2) {
                    // Toujours rien après 2 essais : VLC prend le relais
                    switchToVlc()
                } else {
                    reconnect()
                }
            }
        }
    }

    // Mémorise la position toutes les 5 secondes pour la reprise
    LaunchedEffect(player) {
        while (true) {
            delay(5_000)
            saveProgress()
        }
    }

    // Compte à rebours avant l'épisode suivant
    LaunchedEffect(upNext) {
        val next = upNext ?: return@LaunchedEffect
        countdown = 10
        while (countdown > 0) {
            delay(1_000)
            countdown--
        }
        play(next)
    }

    // Repris depuis « Continuer à regarder » : on retrouve la liste des épisodes de la série
    LaunchedEffect(current.resumeKey) {
        val now = current
        val id = now.seriesId ?: return@LaunchedEffect
        if (now.autoNext || queue.any { it.resumeKey == now.resumeKey }) return@LaunchedEffect
        val api = Session.api ?: return@LaunchedEffect
        runCatching {
            val info = api.seriesInfo(id)
            val season = info.seasons.entries.firstOrNull { (_, l) -> l.any { "episode-${it.id}" == now.resumeKey } }?.key
            if (season != null) queue = episodeQueue(api, id, now.title.substringBefore(" · "), now.image, info, season)
        }
    }

    // Générique de fin : le serveur ne dit pas où il commence. Première fois : la carte s'affiche dans la dernière
    // minute, ou on appuie sur ▼ dès le générique. L'appli retient sa durée, et enchaîne seule aux épisodes suivants.
    LaunchedEffect(current) {
        creditsOn = false
        creditsLeft = -1
        creditsDismissed = false
        nearEnd = false
        if (current.live || current.replay || !Prefs.skipCredits) return@LaunchedEffect
        var hinted = false
        while (true) {
            delay(1_000)
            if (upNext != null || error != null || nextEpisode() == null) { creditsOn = false; nearEnd = false; continue }
            val (left, length) = timeLeft() ?: continue
            if (length < 5 * 60_000) continue
            val window = minOf(6 * 60_000L, length / 6)
            nearEnd = left in 1_000..window
            val known = Prefs.credits(seriesKey(current))?.takeIf { it <= window }
            val start = known ?: if (length >= 15 * 60_000) 60_000L else 30_000L
            if (nearEnd && known == null && !hinted) {
                hinted = true
                show("Au générique : appuie sur ▼ pour l'épisode suivant")
            }
            if (left > start) {
                // Pas encore au générique, ou retour en arrière
                creditsOn = false
                if (left > start + 5_000) creditsDismissed = false
                continue
            }
            if (left <= 0 || creditsDismissed) continue
            if (!creditsOn) {
                creditsOn = true
                creditsLeft = if (known != null) 10 else -1
                continue
            }
            val running = if (useVlc) vlcHolder[0]?.player?.isPlaying == true else player.isPlaying
            if (creditsLeft > 0 && running) {
                creditsLeft--
                if (creditsLeft == 0) { skipToNext(learn = false); return@LaunchedEffect }
            }
        }
    }

    /// Carte affichée : OK = épisode suivant ; Retour = voir le générique (ou quitter si l'épisode est fini)
    fun card(ok: Boolean) {
        val ended = upNext
        when {
            ended != null && ok -> play(ended)
            ended != null -> { upNext = null; onExit() }
            ok -> skipToNext(learn = Prefs.credits(seriesKey(current)) == null)
            else -> { creditsOn = false; creditsDismissed = true }
        }
    }

    // Minuteur de veille
    LaunchedEffect(sleepEnd) {
        val end = sleepEnd ?: return@LaunchedEffect
        delay((end - System.currentTimeMillis()).coerceAtLeast(0))
        player.pause()
        vlcHolder[0]?.let { if (it.ready) runCatching { it.player.pause() } }
        onExit()
    }

    LaunchedEffect(bannerTick) {
        if (banner != null) {
            delay(2_500)
            banner = null
        }
    }

    val canZap = !current.autoNext && current.siblings.size > 1

    /// Replay : saute 2 minutes (bas = en avant pour passer la pub, haut = retour en arrière)
    fun skipBy(delta: Long) {
        val engine = vlcHolder[0]
        if (useVlc && engine?.ready != true) return
        val info = current.replayInfo
        if (info != null) {
            // Le flux du replay n'est pas « sautable » : le lecteur devait tout relire jusqu'à la
            // nouvelle position (très long). On redemande plutôt le programme à partir de la bonne heure.
            val position = if (useVlc && engine != null) engine.player.time else player.currentPosition
            val total = info.totalMinutes * 60_000L
            val offset = (info.offsetMs + position.coerceAtLeast(0) + delta).coerceIn(0L, (total - 60_000L).coerceAtLeast(0L))
            val moved = info.copy(offsetMs = offset)
            current = current.copy(url = Session.api?.replayUrlFrom(moved) ?: current.url, replayInfo = moved)
            val minutes = offset / 60_000
            show((if (delta > 0) "⏭ +2 min" else "⏮ −2 min") + " · à ${minutes} min du début")
            return
        }
        if (useVlc && engine != null) {
            engine.player.time = (engine.player.time + delta).coerceAtLeast(0)
        } else {
            val max = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            player.seekTo((player.currentPosition + delta).coerceIn(0, max))
        }
        show(if (delta > 0) "⏭ +2 min (passer la pub)" else "⏮ −2 min")
    }

    /// Montre la barre d'infos quelques secondes (après un changement de chaîne, ou OK avec VLC)
    fun flashInfo() {
        infoFlash = true
        infoTick++
    }

    fun zapBy(delta: Int) {
        val count = current.siblings.size
        if (count < 2) return
        // Flèche gardée ou martelée : quatre chaînes par seconde au plus
        val t = android.os.SystemClock.elapsedRealtime()
        if (t - lastZap < 250) return
        zapBurst = t - lastZap < 1_200
        lastZap = t
        val next = sibling((current.siblingIndex + delta + count) % count)
        Journal.log("Zap vers ${next.title}")
        qualityTried.clear()
        play(next)
        flashInfo()
    }

    /// Direct : revoit le programme en cours depuis son début ; un deuxième appui revient au direct
    fun restartProgramme() {
        liveOrigin?.let { origin ->
            liveOrigin = null
            play(origin)
            show("🔴 Retour au direct")
            return
        }
        val api = Session.api
        val id = current.streamId
        val channel = Session.liveChannels.firstOrNull { it.id == id }
        val now = System.currentTimeMillis()
        val programme = programmes.firstOrNull { it.isOn(now) }
        if (api == null || channel == null || programme == null || !(channel.hasArchive || programme.hasArchive)) {
            show("Retour au début indisponible sur cette chaîne")
            return
        }
        liveOrigin = current
        play(
            current.copy(
                url = api.replayUrl(channel, programme), live = false, replay = true,
                replayInfo = api.replayInfo(channel, programme), siblings = emptyList(), siblingIndex = 0
            )
        )
        show("⏮ Début de « ${programme.title} » · gauche : retour au direct")
    }
    val canRestart = (current.live && current.streamId != null) || liveOrigin != null

    // Replay : rappel des touches pour passer les pubs
    LaunchedEffect(current.replayInfo?.channelId, current.title) {
        if (current.replay && (current.replayInfo?.offsetMs ?: 0L) == 0L) {
            delay(1_500)
            show("Bas : +2 min (passer la pub) · Haut : −2 min")
        }
    }

    // Programme en cours et suivant de la chaîne (mis à jour chaque minute)
    LaunchedEffect(current) {
        programmes = emptyList()
        val id = current.streamId ?: return@LaunchedEffect
        if (!current.live || Session.api == null) return@LaunchedEffect
        while (true) {
            programmes = Epg.short(id)
            delay(60_000)
        }
    }
    LaunchedEffect(infoTick) {
        delay(5_000)
        infoFlash = false
    }

    fun cycleSleep() {
        if (!Premium.require("Le minuteur de veille")) return
        // 30 min → 60 min → 90 min → désactivé
        val minutesLeft = sleepEnd?.let { ((it - System.currentTimeMillis()) / 60_000).toInt() + 1 }
        val next = when {
            minutesLeft == null -> 30
            minutesLeft <= 30 -> 60
            minutesLeft <= 60 -> 90
            else -> 0
        }
        if (next == 0) {
            sleepEnd = null
            show("Minuteur de veille désactivé")
        } else {
            sleepEnd = System.currentTimeMillis() + next * 60_000L
            show("Arrêt dans $next min")
        }
    }

    // Alexa (bouton micro de la télécommande) : pause, lecture, suivant, précédent, avancer, reculer
    fun voicePlaying(): Boolean =
        if (useVlc) vlcHolder[0]?.let { it.ready && it.player.isPlaying } == true else player.isPlaying
    fun voicePosition(): Long =
        (if (useVlc) vlcHolder[0]?.let { if (it.ready) it.player.time else 0L } ?: 0L else player.currentPosition).coerceAtLeast(0)
    fun voiceSeek(to: Long) {
        if (current.live) return
        if (current.replayInfo != null) { skipBy(to - voicePosition()); return }
        val target = to.coerceAtLeast(0)
        if (useVlc) vlcHolder[0]?.let { if (it.ready) it.player.time = target } else player.seekTo(target)
    }
    val onVoice by rememberUpdatedState<(String, Long) -> Unit> { order, value ->
        Journal.log("Ordre vocal : $order")
        when (order) {
            "pause" -> if (useVlc) vlcHolder[0]?.let { if (it.ready && it.player.isPlaying) { it.player.pause(); vlcPaused = true; show("⏸ Pause") } }
                else player.pause()
            "lecture" -> if (useVlc) vlcHolder[0]?.let { if (it.ready && !it.player.isPlaying) { it.player.play(); vlcPaused = false; show("▶ Lecture") } }
                else player.play()
            "suivant" -> if (canZap) zapBy(1) else nextEpisode()?.let { play(it) }
            "précédent" -> if (canZap) zapBy(-1)
                else if (current.autoNext && current.siblingIndex > 0) play(sibling(current.siblingIndex - 1))
                else voiceSeek(0)
            "aller à" -> voiceSeek(value)
            "avancer" -> voiceSeek(voicePosition() + 30_000)
            "reculer" -> voiceSeek(voicePosition() - 10_000)
        }
    }
    val onOpen by rememberUpdatedState<(PlayItem) -> Unit> { next ->
        liveOrigin = null
        qualityTried.clear()
        play(next)
        if (next.live) flashInfo() else show("▶ ${next.title}")
    }
    DisposableEffect(Unit) {
        val session = runCatching { android.media.session.MediaSession(context, "FalkenIPTV") }.getOrNull()
        session?.setCallback(object : android.media.session.MediaSession.Callback() {
            override fun onPlay() = onVoice("lecture", 0)
            override fun onPause() = onVoice("pause", 0)
            override fun onStop() = onVoice("pause", 0)
            override fun onSkipToNext() = onVoice("suivant", 0)
            override fun onSkipToPrevious() = onVoice("précédent", 0)
            override fun onSeekTo(pos: Long) = onVoice("aller à", pos)
            override fun onFastForward() = onVoice("avancer", 0)
            override fun onRewind() = onVoice("reculer", 0)
        }, android.os.Handler(android.os.Looper.getMainLooper()))
        voiceSession[0] = session
        // Téléphone (télécommande vocale)
        val order: (String) -> Unit = { onVoice(it, 0) }
        val open: (PlayItem) -> Unit = { onOpen(it) }
        Telecommande.lecteur = order
        Telecommande.ouvrir = open
        onDispose {
            voiceSession[0] = null; session?.release()
            if (Telecommande.lecteur === order) Telecommande.lecteur = null
            if (Telecommande.ouvrir === open) Telecommande.ouvrir = null
        }
    }
    // Alexa n'envoie ses ordres qu'à une appli qui annonce ce qu'elle lit
    LaunchedEffect(Unit) {
        while (true) {
            voiceSession[0]?.let { session ->
                runCatching {
                    val s = android.media.session.PlaybackState.Builder()
                        .setActions(
                            android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or
                                android.media.session.PlaybackState.ACTION_PLAY_PAUSE or android.media.session.PlaybackState.ACTION_STOP or
                                android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT or android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                                android.media.session.PlaybackState.ACTION_SEEK_TO or android.media.session.PlaybackState.ACTION_FAST_FORWARD or
                                android.media.session.PlaybackState.ACTION_REWIND
                        )
                        .setState(
                            if (voicePlaying()) android.media.session.PlaybackState.STATE_PLAYING
                            else android.media.session.PlaybackState.STATE_PAUSED,
                            voicePosition(), 1f
                        ).build()
                    session.setPlaybackState(s)
                    session.setMetadata(
                        android.media.MediaMetadata.Builder()
                            .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, latest.title).build()
                    )
                    if (!session.isActive) session.isActive = true
                }
            }
            delay(1_000)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (useVlc) {
            AndroidView(
                factory = { ctx ->
                    VlcView(ctx).also { view ->
                        vlc().player.attachViews(view.layout, null, false, false)
                        vlcViewHolder[0] = view
                        view.post { view.requestFocus() }
                    }
                },
                update = { view ->
                    view.onKey = { code ->
                        val engine = vlcHolder[0]
                        val cardShown = upNext != null || creditsOn
                        val okKey = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                        // VLC change de vidéo : l'interroger bloquait l'appli, qui finissait par se fermer
                        val needsVlc = okKey || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                            code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                            code == KeyEvent.KEYCODE_MEDIA_REWIND || (code == KeyEvent.KEYCODE_DPAD_LEFT && !canRestart)
                        val soundKey = current.live && soundPanel != 0L && (code == KeyEvent.KEYCODE_DPAD_LEFT ||
                            code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_DPAD_UP || okKey || code == KeyEvent.KEYCODE_BACK)
                        if (needsVlc && !cardShown && engine?.ready != true) true
                        else if (soundKey) {
                            // Réglage du son ouvert : ◀ ▶ avancent ou retardent le son, OK ou Retour ferme
                            if (okKey || code == KeyEvent.KEYCODE_BACK) soundPanel = 0L
                            else if (code == KeyEvent.KEYCODE_DPAD_UP) { soundPanel = 0L; smoothPresses++ }
                            else engine?.let {
                                soundPanel = System.currentTimeMillis()
                                soundDelay = (soundDelay + if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 100 else -100).coerceIn(-5_000, 5_000)
                                it.delayMs = soundDelay
                                it.applyDelay()
                                SoundMemory.setDelay(current.url, soundDelay)
                            }
                            true
                        }
                        else if (cardShown && (okKey || code == KeyEvent.KEYCODE_BACK)) { card(okKey); true }
                        else when (code) {
                            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                                if (canZap) zapBy(-1) else if (current.replay) skipBy(-SKIP_MS); true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                                if (canZap) zapBy(1) else if (current.replay) skipBy(SKIP_MS)
                                else if (nearEnd) skipToNext(learn = !creditsOn || creditsLeft < 0)
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                engine?.player?.let { p ->
                                    if (p.isPlaying) { p.pause(); vlcPaused = true; show("⏸ Pause") }
                                    else { p.play(); vlcPaused = false; show("▶ Lecture") }
                                    flashInfo()
                                }
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                                if (current.live && code == KeyEvent.KEYCODE_MEDIA_REWIND) {
                                    // 1er appui : ouvre le réglage ; ensuite : autre piste ou autre sortie son
                                    if (soundPanel != 0L) soundPresses++
                                    soundPanel = System.currentTimeMillis()
                                }
                                else if (canRestart && code == KeyEvent.KEYCODE_DPAD_LEFT) restartProgramme()
                                else if (!current.live) engine?.player?.let { it.time = (it.time - 10_000).coerceAtLeast(0); show("◀◀ 10 s") }
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                                if (!current.live) engine?.player?.let { it.time = it.time + 30_000; show("▶▶ 30 s") }
                                // Direct : droite relance la chaîne (son coupé, image figée)
                                else engine?.let {
                                    val t = System.currentTimeMillis()
                                    val second = t - lastRightPress < 5_000
                                    lastRightPress = t
                                    val other = if (second) qualityAlternative(current, qualityTried + listOfNotNull(current.streamId)) else null
                                    if (other != null) {
                                        current.streamId?.let { id -> qualityTried.add(id) }
                                        other.streamId?.let { id -> qualityTried.add(id) }
                                        it.stop()
                                        show("Passage en ${qualityLabel(other.title)}")
                                        play(other)
                                    } else if (second) {
                                        show("Aucune autre qualité trouvée pour cette chaîne")
                                    } else {
                                        show("🔄 Chaîne relancée · appuie encore sur ▶ pour une autre qualité")
                                        it.play(current.url)
                                    }
                                }
                                true
                            }
                            KeyEvent.KEYCODE_MENU -> { cycleSleep(); true }
                            KeyEvent.KEYCODE_BACK -> { upNext = null; onExit(); true }
                            else -> false
                        }
                    }
                },
                onRelease = { runCatching { vlcHolder[0]?.player?.detachViews() } },
                modifier = Modifier.fillMaxSize()
            )
        } else AndroidView(
            factory = { ctx ->
                ZapPlayerView(ctx).apply {
                    this.player = player
                    useController = true
                    controllerShowTimeoutMs = 4_000
                    setShowSubtitleButton(true)
                    setShowNextButton(false)
                    setShowPreviousButton(false)
                    keepScreenOn = true
                    isFocusable = true
                    isFocusableInTouchMode = true
                    descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
                    post { requestFocus() }
                }
            },
            update = { view ->
                view.onBack = {
                    upNext = null
                    onExit()
                }
                view.onControllerVisible = { controlsVisible = it }
                view.onBackToVlc = if (current.live && Prefs.liveWithVlc) { {
                    SoundMemory.setSmooth(current.url, 0)
                    player.stop()
                    error = null
                    useVlc = true
                    show("Retour au réglage normal de la chaîne")
                } } else null
                view.onCard = if (upNext != null || creditsOn) { ok -> card(ok) } else null
                view.onNext = if (nearEnd && upNext == null) { { skipToNext(learn = !creditsOn || creditsLeft < 0) } } else null
                view.onRestart = if (canRestart) { { restartProgramme() } } else null
                view.onSkip = if (current.replay) { delta -> skipBy(delta) } else null
                view.onZap = if (canZap) { delta ->
                    zapBy(delta)
                    view.keepFocus()
                } else null
                // ≡ : menu du lecteur (sur un film, directement le minuteur de veille)
                // ≡ : minuteur de veille (30 → 60 → 90 min → désactivé)
                view.onMenu = { cycleSleep() }
            },
            modifier = Modifier.fillMaxSize()
        )

        if (false && current.live && useVlc && diag.isNotEmpty()) {
            Text(
                diag, fontSize = 11.sp, color = Color.White.copy(alpha = 0.6f),
                modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)
                    .background(Color.Black.copy(alpha = 0.35f)).padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }

        banner?.let {
            Text(
                it,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .clip(RoundedCornerShape(50))
                    .background(KingRed)
                    .padding(horizontal = 18.dp, vertical = 8.dp)
            )
        }

        // Barre d'infos de la chaîne : logo, nom, programme en cours avec son résumé, programme suivant
        val infoVisible = current.live && (controlsVisible || infoFlash)
        androidx.compose.animation.AnimatedVisibility(
            visible = infoVisible,
            enter = androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            ChannelInfoBar(current, programmes, lifted = controlsVisible && !useVlc)
        }

        if (soundPanel != 0L && current.live) {
            LaunchedEffect(soundPanel) { delay(10_000); soundPanel = 0L }
            Column(
                Modifier.align(Alignment.BottomCenter).padding(32.dp).clip(RoundedCornerShape(14.dp))
                    .background(Color(0xE6000000)).border(2.dp, KingRed, RoundedCornerShape(14.dp)).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    when {
                        soundDelay == 0 -> "Réglage du son : aucun décalage"
                        soundDelay > 0 -> "Son retardé de ${soundDelay / 1000},${soundDelay % 1000 / 100} s"
                        else -> "Son avancé de ${-soundDelay / 1000},${-soundDelay % 1000 / 100} s"
                    },
                    fontSize = 18.sp, fontWeight = FontWeight.Bold
                )
                Text("◀ son plus tôt   ·   ▶ son plus tard   ·   ▲ image plus fluide   ·   ⏪ autre piste   ·   OK : fermer", color = Muted, fontSize = 14.sp)
            }
        }

        val cardNext = upNext ?: if (creditsOn) nextEpisode() else null
        cardNext?.let { next ->
            val seconds = if (upNext != null) countdown else creditsLeft
            Column(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(32.dp)
                    .width(360.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xE6000000))
                    .border(2.dp, KingRed, RoundedCornerShape(14.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(if (seconds >= 0) "Épisode suivant dans $seconds s" else "Épisode suivant", color = Muted, fontSize = 13.sp)
                Text(next.title, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                Text(
                    "OK : lire maintenant",
                    fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(KingRed).padding(horizontal = 14.dp, vertical = 8.dp)
                )
                Text(if (upNext != null) "Retour : quitter" else "Retour : voir le générique", color = Muted, fontSize = 13.sp)
            }
        }

        error?.let {
            Column(
                Modifier
                    .align(Alignment.Center)
                    .padding(48.dp)
                    .widthIn(max = 900.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xCC000000))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(it, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text(
                    if (canZap) "Haut / bas pour changer de chaîne · Retour pour revenir." else "Appuie sur Retour pour revenir.",
                    fontSize = 13.sp, color = Muted, modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

/// Barre d'infos en bas du lecteur : chaîne, programme en cours (horaires, progression, résumé) et suivant
@Composable
private fun ChannelInfoBar(item: PlayItem, programmes: List<Programme>, lifted: Boolean) {
    val (now, next) = Epg.nowAndNext(programmes)
    val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE)
    Row(
        Modifier
            .fillMaxWidth()
            // Au-dessus de la barre de progression du menu de la vidéo quand il est affiché
            .padding(start = 32.dp, end = 32.dp, bottom = if (lifted) 96.dp else 28.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xD9000000))
            .border(1.dp, KingRed.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
            .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (item.logo != null) {
            coil.compose.AsyncImage(
                model = item.logo,
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.width(96.dp).height(64.dp)
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(item.title, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            if (now != null) {
                Text(
                    "${time.format(java.util.Date(now.start))} – ${time.format(java.util.Date(now.stop))}   ${now.title}",
                    fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1
                )
                val total = (now.stop - now.start).coerceAtLeast(1)
                val done = ((System.currentTimeMillis() - now.start).toFloat() / total).coerceIn(0f, 1f)
                Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x40FFFFFF))) {
                    Box(Modifier.fillMaxWidth(done).height(4.dp).background(KingRed))
                }
                now.desc?.takeIf { it.isNotBlank() }?.let {
                    Text(it, fontSize = 13.sp, color = Muted, maxLines = 2)
                }
            } else {
                Text("Pas de programme disponible pour cette chaîne", fontSize = 13.sp, color = Muted)
            }
            next?.let {
                Text("Ensuite à ${time.format(java.util.Date(it.start))} : ${it.title}", fontSize = 13.sp, color = Muted, maxLines = 1)
            }
        }
    }
}
