package com.king365.fire

import java.text.Normalizer
import java.util.Locale

/** Ce que veut dire une phrase dictée au téléphone (« mets TF1 », « pause », « le film Avatar »…) */
sealed interface Ordre {
    /// Lecteur : pause, lecture, suivant, précédent, avancer, reculer
    data class Lecteur(val action: String) : Ordre
    data object Accueil : Ordre
    data object Retour : Ordre
    /// genre : null (chaîne d'abord, puis film ou série), « chaine », « film » ou « serie »
    data class Titre(val texte: String, val genre: String?) : Ordre
}

object Ordres {
    fun plat(s: String): String =
        Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .replace('’', '\'').replace("+", " plus ").replace(Regex("[^a-z0-9' ]"), " ").replace(Regex("\\s+"), " ").trim()

    private val simples = mapOf(
        "pause" to "pause", "stop" to "pause", "arrete" to "pause", "mets pause" to "pause", "mets en pause" to "pause", "met en pause" to "pause",
        "lecture" to "lecture", "play" to "lecture", "reprends" to "lecture", "reprend" to "lecture", "continue" to "lecture",
        "suivant" to "suivant", "suivante" to "suivant", "chaine suivante" to "suivant", "la chaine suivante" to "suivant",
        "episode suivant" to "suivant", "l'episode suivant" to "suivant",
        "precedent" to "précédent", "precedente" to "précédent", "chaine precedente" to "précédent",
        "la chaine precedente" to "précédent", "episode precedent" to "précédent",
        "avance" to "avancer", "avancer" to "avancer", "recule" to "reculer", "reculer" to "reculer"
    )
    private val debuts = listOf(
        "est ce que tu peux mettre", "tu peux mettre", "je voudrais regarder", "je voudrais voir", "je veux regarder", "je veux voir",
        "mets moi", "met moi", "mets", "met", "mettre", "mais", "lance moi", "lance", "ouvre", "va sur", "passe sur", "zappe sur",
        "regarder", "regarde", "cherche", "trouve", "joue", "sur"
    )
    private val fins = listOf("s'il te plait", "s il te plait", "stp", "sur la tele", "a la tele", "sur la tv")
    private val numeros = mapOf(
        "un" to "1", "une" to "1", "deux" to "2", "trois" to "3", "quatre" to "4", "cinq" to "5",
        "six" to "6", "sept" to "7", "huit" to "8", "neuf" to "9", "dix" to "10"
    )
    /// « la une », « la 2 »…
    private val touches = mapOf("1" to "tf1", "2" to "france 2", "3" to "france 3", "4" to "france 4", "5" to "france 5", "6" to "m6")

    fun comprendre(phrase: String): Ordre? {
        var s = plat(phrase)
        for (f in fins) s = s.removeSuffix(" $f")
        if (s.isBlank()) return null
        simples[s]?.let { return Ordre.Lecteur(it) }
        if (s in listOf("accueil", "menu", "l'accueil", "retour a l'accueil", "va a l'accueil")) return Ordre.Accueil
        if (s in listOf("retour", "reviens", "retour en arriere")) return Ordre.Retour
        var encore = true
        while (encore) {
            encore = false
            for (d in debuts) if (s.startsWith("$d ")) { s = s.removePrefix("$d ").trim(); encore = true }
        }
        var genre: String? = null
        for ((mots, g) in listOf(
            listOf("la chaine", "chaine") to "chaine", listOf("le film", "un film", "film") to "film",
            listOf("la serie", "une serie", "serie") to "serie"
        )) for (m in mots) if (genre == null && s.startsWith("$m ")) { genre = g; s = s.removePrefix("$m ").trim() }
        if (genre == null || genre == "chaine") {
            Regex("^la (\\w+)$").find(s)?.groupValues?.get(1)?.let { n -> touches[numeros[n] ?: n]?.let { return Ordre.Titre(it, "chaine") } }
        }
        return if (s.isBlank()) null else Ordre.Titre(s, genre)
    }

    fun chiffres(s: String) = s.split(' ').joinToString(" ") { numeros[it] ?: it }

    /// Rang de la meilleure chaîne pour ce nom, ou -1. `simplifie` retire pays et qualité (« FR: TF1 HD » → « tf1 »)
    fun chaine(texte: String, noms: List<String>, simplifie: (String) -> String, favori: (Int) -> Boolean = { false }): Int {
        val mots = plat(texte).split(' ')
        val voulue = listOf("4k", "uhd", "fhd", "hd", "sd", "hevc", "h265").firstOrNull { it in mots }
        val cles = listOf(simplifie(plat(texte)), simplifie(chiffres(plat(texte)))).filter { it.isNotEmpty() }.distinct()
        if (cles.isEmpty()) return -1
        var meilleur = -1
        var note = 0
        noms.forEachIndexed { i, nom ->
            val n = simplifie(nom)
            if (n.isEmpty()) return@forEachIndexed
            var p = 0
            for (c in cles) p = maxOf(p, when {
                n == c -> 10_000
                c.length >= 3 && n.startsWith(c) -> 5_000 - (n.length - c.length) * 20
                c.length >= 5 && c in n -> 3_000 - (n.length - c.length) * 20
                else -> 0
            })
            if (p <= 0) return@forEachIndexed
            val m = plat(nom).split(' ')
            if (voulue != null) { if (voulue in m) p += 500 }
            else p += when { "fhd" in m -> 40; "hd" in m -> 50; "sd" in m -> 20; "4k" in m || "uhd" in m -> 10; else -> 30 }
            if (m.firstOrNull() == "fr") p += 100
            if (favori(i)) p += 200
            if (p > note) { note = p; meilleur = i }
        }
        return meilleur
    }

    /// Rang du meilleur film ou de la meilleure série, et si le titre est exactement celui demandé
    fun titre(texte: String, noms: List<String>): Pair<Int, Boolean>? {
        val essais = listOf(plat(texte), chiffres(plat(texte))).distinct()
        var meilleur = -1; var note = Int.MIN_VALUE; var exact = false
        for (q in essais) {
            val mots = q.split(' ', '\'').filter { it.length > 1 || it.toIntOrNull() != null }
            if (mots.isEmpty()) continue
            noms.forEachIndexed { i, nom ->
                // « FR - Avatar (2009) [FHD] » → « avatar »
                val t = plat(nom.replace(Regex("[(\\[].*?[)\\]]"), " ").replace(Regex("^\\s*\\|?[A-Za-z]{2,3}\\|?\\s*[:|\\-]\\s*"), ""))
                val liste = t.split(' ', '\'')
                if (!mots.all { it in liste }) return@forEachIndexed
                val egal = t == q
                val p = (if (egal) 1_000 else 0) + (if (t.startsWith(q)) 300 else 0) - t.length
                if (p > note) { note = p; meilleur = i; exact = egal }
            }
        }
        return if (meilleur < 0) null else meilleur to exact
    }
}
