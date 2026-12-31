package com.king365.fire

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Petit journal des dernières actions, pour comprendre une fermeture brutale
 * (un plantage de VLC ferme l'appli sans laisser de message Java).
 */
object Journal {
    private const val KEEP = 40
    private var file: File? = null
    private var flag: File? = null
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.FRANCE)

    /// Renvoie un résumé si l'appli s'est fermée sans passer par l'arrière-plan la fois précédente
    fun init(context: Context): String? {
        file = File(context.filesDir, "journal.txt")
        flag = File(context.filesDir, "en-cours.flag")
        val crashed = flag?.exists() == true
        val previous = runCatching { file?.readLines().orEmpty() }.getOrDefault(emptyList())
        lines.clear()
        lines.addAll(previous.takeLast(KEEP))
        return if (crashed && previous.isNotEmpty()) previous.takeLast(3).joinToString(" | ") else null
    }

    /// Raison donnée par Android à la dernière fermeture (Fire OS 8 et plus)
    fun noteLastExit(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val e = am.getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() ?: return
            val prefs = context.getSharedPreferences("fermetures", Context.MODE_PRIVATE)
            if (prefs.getLong("vue", 0L) == e.timestamp) return
            prefs.edit().putLong("vue", e.timestamp).apply()
            val why = when (e.reason) {
                android.app.ApplicationExitInfo.REASON_ANR -> "appli bloquée"
                android.app.ApplicationExitInfo.REASON_CRASH -> "erreur de l'appli"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "plantage de VLC"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "mémoire pleine"
                else -> return
            }
            log("Fermeture à ${fmt.format(Date(e.timestamp))} : $why ${e.description?.take(80) ?: ""}")
        }
    }

    /// Chaîne en cours, gardée jusqu'à sa fermeture normale : si l'appli s'est fermée pendant, on la reconnaît au
    /// lancement suivant et on ouvre cette chaîne autrement
    object Garde {
        private var prefs: android.content.SharedPreferences? = null
        private fun key(url: String) = "n-" + url.substringBefore('?').substringAfterLast('/')

        fun init(context: Context, crashed: Boolean) {
            val p = context.getSharedPreferences("garde", Context.MODE_PRIVATE)
            prefs = p
            val url = p.getString("chaine", null) ?: return
            p.edit().remove("chaine").apply()
            if (!crashed) return
            val n = p.getInt(key(url), 0) + 1
            p.edit().putInt(key(url), n).apply()
            log("Fermée pendant la chaîne ${key(url).drop(2)} ($n fois)")
        }
        fun open(url: String) { prefs?.edit()?.putString("chaine", url)?.apply() }
        fun close() { prefs?.edit()?.remove("chaine")?.apply() }
        /// Lue plusieurs minutes sans souci : on oublie les fermetures
        fun fine(url: String) { if (crashes(url) > 0) prefs?.edit()?.remove(key(url))?.apply() }
        fun crashes(url: String): Int = prefs?.getInt(key(url), 0) ?: 0
    }

    private var memoryAt = 0L
    /// Note quand la mémoire de l'appli est presque pleine (une ligne toutes les 5 min au plus)
    fun checkMemory() {
        val r = Runtime.getRuntime()
        val used = r.totalMemory() - r.freeMemory()
        val now = System.currentTimeMillis()
        if (used > r.maxMemory() * 0.85 && now - memoryAt > 300_000) {
            memoryAt = now
            log("Mémoire presque pleine : ${used / 1_048_576} sur ${r.maxMemory() / 1_048_576} Mo")
        }
    }

    fun running(on: Boolean) {
        runCatching { if (on) flag?.writeText("1") else flag?.delete() }
    }

    /// Dernières actions, à montrer dans les Réglages
    @Synchronized
    fun recent(): String = lines.joinToString("\n")

    @Synchronized
    fun log(text: String) {
        lines.addLast("${fmt.format(Date())} $text")
        while (lines.size > KEEP) lines.removeFirst()
        runCatching { file?.writeText(lines.joinToString("\n")) }
    }
}
