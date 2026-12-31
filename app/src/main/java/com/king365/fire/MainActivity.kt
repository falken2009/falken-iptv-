package com.king365.fire

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Fermeture brutale : on garde la cause pour l'afficher au prochain lancement
        val crashFile = java.io.File(filesDir, "dernier-plantage.txt")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { crashFile.writeText(android.util.Log.getStackTraceString(e).take(4000)) }
            previous?.uncaughtException(t, e)
        }
        val lastActions = Journal.init(this)
        Journal.Garde.init(this, crashed = lastActions != null)
        lastActions?.let { last ->
            android.widget.Toast.makeText(this, "Fermeture inattendue. Dernières actions : $last".take(300), android.widget.Toast.LENGTH_LONG).show()
        }
        Journal.noteLastExit(this)
        if (crashFile.exists()) {
            val first = runCatching { crashFile.readLines().take(2).joinToString(" ") }.getOrDefault("")
            Journal.log("Erreur : ${first.take(150)}")
            android.widget.Toast.makeText(this, "L'appli s'est fermée la dernière fois : $first".take(300), android.widget.Toast.LENGTH_LONG).show()
            crashFile.renameTo(java.io.File(filesDir, "plantage-precedent.txt"))
        }
        // Images : moins de mémoire, les petites clés Fire TV en manquaient quand on défile vite
        coil.Coil.setImageLoader(
            coil.ImageLoader.Builder(applicationContext)
                .memoryCache { coil.memory.MemoryCache.Builder(applicationContext).maxSizePercent(0.15).build() }
                .allowRgb565(true)
                .build()
        )
        Prefs.init(this)
        Lang.init(this)
        Sauvegarde.restoreIfEmpty()
        Sync.init(this)
        Sync.syncAsync()
        // Après une mise à jour, remet l'icône du thème en place : sans ça l'appli pouvait
        // disparaître de l'écran d'accueil du Fire Stick
        AppIcon.apply(this, Prefs.theme)
        CatalogCache.init(this)
        XmlTv.init(this)
        Tmdb.init(this)
        LiveFormat.init(this)
        VlcMemory.init(this)
        SoundMemory.init(this)
        Premium.init(this)
        handleReminder(intent)
        setContent {
            KingTheme {
                AppRoot()
            }
        }
    }

    private var lastArrow = 0L

    /// Flèches gardées enfoncées ou martelées : on limite la cadence, et une erreur de sélection dans une liste
    /// (l'élément visé vient de sortir de l'écran) est notée au journal au lieu de fermer l'appli
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val arrow = event.keyCode in android.view.KeyEvent.KEYCODE_DPAD_UP..android.view.KeyEvent.KEYCODE_DPAD_RIGHT
        if (arrow && event.action == android.view.KeyEvent.ACTION_DOWN) {
            val now = android.os.SystemClock.uptimeMillis()
            // Touches en retard (appli occupée) ou répétitions trop rapprochées : ignorées
            if (event.repeatCount > 0 && (now - lastArrow < 90 || now - event.eventTime > 400)) return true
            lastArrow = now
        }
        return try {
            super.dispatchKeyEvent(event)
        } catch (e: IllegalStateException) {
            keyError(e)
        } catch (e: IllegalArgumentException) {
            keyError(e)
        }
    }

    private fun keyError(e: Exception): Boolean {
        Journal.log("Touche : ${e.javaClass.simpleName} ${e.message?.take(80) ?: ""}")
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleReminder(intent)
    }

    override fun onStart() {
        super.onStart()
        Journal.running(true)
        Telecommande.start(this)
    }

    override fun onStop() {
        super.onStop()
        Journal.running(false)
        Journal.Garde.close()
        Telecommande.stop()
        // Le contrôle parental se reverrouille quand on quitte l'appli
        Prefs.unlocked = false
    }

    /// Un rappel de programme a été touché : on ouvre la chaîne
    private fun handleReminder(intent: Intent?) {
        if (intent == null) return
        val url = intent.getStringExtra("playUrl") ?: return
        val title = intent.getStringExtra("playTitle") ?: "Chaîne"
        Session.pendingPlay = PlayItem(title = title, url = url, live = true)
        intent.removeExtra("playUrl")
    }
}

// ---------- Navigation entre les écrans ----------

sealed interface Screen {
    data object Home : Screen
    data object Live : Screen
    data object Guide : Screen
    data object Favorites : Screen
    data object Replay : Screen
    data object Movies : Screen
    data object Series : Screen
    data object Search : Screen
    data object Account : Screen
    data object Settings : Screen
    data object Language : Screen
    data object Transfer : Screen
    data object Profiles : Screen
    data object Watchlist : Screen
    data object Multi : Screen
    data class MovieGrid(val category: Category) : Screen
    data class Saga(val name: String, val movies: List<Movie>) : Screen
    data class MovieDetail(val movie: Movie) : Screen
    data class SeriesGrid(val category: Category) : Screen
    data class SeriesDetail(val series: SeriesItem) : Screen
    data class Play(val item: PlayItem) : Screen
}

class Navigator {
    val stack = mutableStateListOf<Screen>(Screen.Home)
    /// Numéro unique de chaque écran ouvert : un écran rouvert repart tout en haut,
    /// mais on retrouve sa position quand on revient en arrière (depuis une fiche, par exemple)
    private val ids = mutableStateListOf(0)
    private var nextId = 1
    val current: Screen get() = stack.last()
    val currentId: Int get() = ids.last()
    val canGoBack: Boolean get() = stack.size > 1

    fun go(screen: Screen) {
        // Fonctions Premium (version boutique) : la fenêtre Premium s'ouvre à la place
        val premiumReason = when (screen) {
            Screen.Guide -> "Le guide en grille"
            Screen.Replay -> "Le replay"
            Screen.Multi -> "Le multi-écran"
            else -> null
        }
        if (premiumReason != null && !Premium.require(premiumReason)) return
        // OK appuyé deux fois de suite : on n'ouvre pas deux fois le même genre d'écran
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastGo < 600 && screen::class == current::class) return
        lastGo = now
        stack.add(screen)
        ids.add(nextId++)
    }

    private var lastGo = 0L

    /// Ferme cet écran-là, une seule fois (un double appui sur Retour en fermait deux)
    fun close(screen: Screen) { if (current === screen) back() }

    fun back() {
        if (stack.size > 1) {
            stack.removeAt(stack.lastIndex)
            ids.removeAt(ids.lastIndex)
        }
    }

    fun home() {
        while (stack.size > 1) back()
    }
}

@Composable
fun AppRoot() {
    var showSplash by remember { mutableStateOf(true) }
    var loggedIn by remember { mutableStateOf(Session.restore()) }
    var profileChosen by remember { mutableStateOf(Prefs.profiles.size <= 1) }
    val nav = remember { Navigator() }
    val saveable = rememberSaveableStateHolder()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (!Lang.chosen) {
            // Première ouverture : choix de la langue avant tout le reste
            LanguageScreen(onDone = { })
        } else if (!loggedIn) {
            LoginScreen(onLoggedIn = {
                nav.home()
                loggedIn = true
            })
        } else if (!profileChosen) {
            ProfilesScreen(onDone = { profileChosen = true })
        } else {
            androidx.compose.runtime.DisposableEffect(nav) {
                Telecommande.nav = nav
                onDispose { Telecommande.nav = null }
            }
            LaunchedEffect(Session.pendingPlay) {
                Session.pendingPlay?.let {
                    Session.pendingPlay = null
                    nav.go(Screen.Play(it))
                }
            }
            // Démarrage direct sur la dernière chaîne regardée (réglable dans Réglages)
            var lastChannelOpened by rememberSaveable { mutableStateOf(false) }
            LaunchedEffect(showSplash) {
                if (showSplash || lastChannelOpened) return@LaunchedEffect
                lastChannelOpened = true
                if (!Prefs.startOnLastChannel) return@LaunchedEffect
                Prefs.savedChannel()?.let { nav.go(Screen.Play(it)) }
            }
            BackHandler(enabled = nav.canGoBack) { nav.back() }
            // Sur l'accueil : Retour deux fois de suite pour quitter l'appli
            val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
            var lastBack by remember { mutableStateOf(0L) }
            var homeSince by remember { mutableStateOf(0L) }
            LaunchedEffect(nav.canGoBack) { homeSince = System.currentTimeMillis(); lastBack = 0L }
            BackHandler(enabled = !nav.canGoBack) {
                val now = System.currentTimeMillis()
                // Retour appuyé en rafale pour revenir à l'accueil : ne doit pas fermer l'appli.
                // Il faut deux appuis bien séparés, une fois l'accueil affiché.
                val pause = now - lastBack
                if (now - homeSince < 1_000 || pause < 500) {
                    if (lastBack != 0L) lastBack = now
                } else if (pause < 3_000) activity?.finishAffinity()
                else {
                    lastBack = now
                    activity?.let { android.widget.Toast.makeText(it, "Appuie encore sur Retour pour quitter", android.widget.Toast.LENGTH_SHORT).show() }
                }
            }
            val screen = nav.current
            // Garde la position dans les listes quand on revient en arrière
            saveable.SaveableStateProvider("${nav.currentId}-${screen::class.simpleName}") {
                when (screen) {
                    Screen.Home -> HomeScreen(nav)
                    Screen.Live -> LiveScreen(nav, guideMode = false)
                    Screen.Guide -> GuideGridScreen(nav)
                    Screen.Favorites -> FavoritesScreen(nav)
                    Screen.Replay -> ReplayScreen(nav)
                    // Rangées façon Netflix en Premium, liste de catégories sinon
                    Screen.Movies -> if (Premium.active) MovieRowsScreen(nav) else MovieCategoriesScreen(nav)
                    Screen.Series -> if (Premium.active) SeriesRowsScreen(nav) else SeriesCategoriesScreen(nav)
                    Screen.Search -> SearchScreen(nav)
                    Screen.Account -> AccountScreen(onBack = { nav.back() })
                    Screen.Language -> LanguageScreen(onDone = { nav.back() })
                    Screen.Transfer -> TransferScreen(onBack = { nav.back() })
                    Screen.Profiles -> ProfilesScreen(onDone = { nav.home() })
                    Screen.Watchlist -> WatchlistScreen(nav)
                    Screen.Multi -> MultiScreen(nav)
                    Screen.Settings -> SettingsScreen(
                        onLogout = {
                            Session.logout()
                            loggedIn = false
                        },
                        onSwitch = { sub ->
                            Prefs.applySubscription(sub)
                            Session.clearCaches()
                            if (Session.restore()) nav.home() else loggedIn = false
                        },
                        onSwitchProfile = { nav.go(Screen.Profiles) },
                        onLanguage = { nav.go(Screen.Language) },
                        onTransfer = { nav.go(Screen.Transfer) }
                    )
                    is Screen.MovieGrid -> MovieGridScreen(nav, screen.category)
                    is Screen.Saga -> SagaScreen(nav, screen.name, screen.movies)
                    is Screen.MovieDetail -> MovieDetailScreen(nav, screen.movie)
                    is Screen.SeriesGrid -> SeriesGridScreen(nav, screen.category)
                    is Screen.SeriesDetail -> SeriesDetailScreen(nav, screen.series)
                    is Screen.Play -> PlayerScreen(screen.item, onExit = { nav.close(screen) })
                }
            }
        }

        if (Premium.showPaywall) PremiumScreen(onClose = { Premium.showPaywall = false })

        // Nouvelle version publiée sur GitHub ? On propose de l'installer (après l'intro)
        // (la version boutique est mise à jour par l'Amazon Appstore)
        if (!showSplash && loggedIn && !Premium.enabled) {
            UpdatePrompt(trigger = Updater.requests, onNothingNew = {
                if (Updater.requests > 0) Updater.lastResult = Updater.diagnostic
            })
        }

        if (showSplash) {
            SplashScreen(onFinished = { showSplash = false })
        }
    }
}
