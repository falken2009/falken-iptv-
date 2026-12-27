package com.king365.fire

/** Lecture des paquets MPEG-TS, commune aux étapes du relais */
internal object Ts {
    const val MASK = (1L shl 33) - 1

    fun pid(b: ByteArray, p: Int) = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
    fun begins(b: ByteArray, p: Int) = b[p + 1].toInt() and 0x40 != 0
    fun hasPayload(b: ByteArray, p: Int) = b[p + 3].toInt() and 0x10 != 0

    /// Début des données du paquet
    fun payload(b: ByteArray, p: Int): Int =
        if (b[p + 3].toInt() and 0x20 != 0) p + 5 + (b[p + 4].toInt() and 0xFF) else p + 4

    /// Horloge du paquet (90 kHz), ou -1
    fun pcr(b: ByteArray, p: Int): Long {
        if (b[p + 3].toInt() and 0x20 == 0) return -1
        if (b[p + 4].toInt() and 0xFF < 7 || b[p + 5].toInt() and 0x10 == 0) return -1
        fun u(k: Int) = b[p + k].toLong() and 0xFF
        return (u(6) shl 25) or (u(7) shl 17) or (u(8) shl 9) or (u(9) shl 1) or (u(10) shr 7)
    }

    fun setPcr(b: ByteArray, p: Int, v: Long) {
        b[p + 6] = (v shr 25).toByte(); b[p + 7] = (v shr 17).toByte()
        b[p + 8] = (v shr 9).toByte(); b[p + 9] = (v shr 1).toByte()
        b[p + 10] = (((v and 1) shl 7).toInt() or (b[p + 10].toInt() and 0x7F)).toByte()
    }

    /// Début d'une image ou d'un son : position de l'en-tête, ou -1
    fun pes(b: ByteArray, p: Int): Int {
        if (!begins(b, p) || !hasPayload(b, p)) return -1
        val q = payload(b, p)
        if (q + 14 > p + 188) return -1
        if (b[q].toInt() != 0 || b[q + 1].toInt() != 0 || b[q + 2].toInt() != 1) return -1
        val id = b[q + 3].toInt() and 0xFF
        return if (id == 0xBD || id in 0xC0..0xEF) q else -1
    }

    fun time(b: ByteArray, k: Int): Long {
        fun u(i: Int) = b[k + i].toLong() and 0xFF
        return (((u(0) shr 1) and 7) shl 30) or (u(1) shl 22) or ((u(2) shr 1) shl 15) or (u(3) shl 7) or (u(4) shr 1)
    }

    fun setTime(b: ByteArray, k: Int, v: Long) {
        b[k] = ((b[k].toInt() and 0xF1) or (((v shr 30) and 7).toInt() shl 1)).toByte()
        b[k + 1] = (v shr 22).toByte()
        b[k + 2] = ((((v shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
        b[k + 3] = (v shr 7).toByte()
        b[k + 4] = (((v and 0x7F).toInt() shl 1) or 1).toByte()
    }

    fun diff(a: Long, b: Long): Long {
        val d = (a - b) and MASK
        return if (d > MASK / 2) d - MASK - 1 else d
    }

    fun isVideo(b: ByteArray, pes: Int) = b[pes + 3].toInt() and 0xF0 == 0xE0

    /// L'image qui commence ici peut-elle être affichée sans les précédentes ?
    fun isKey(b: ByteArray, p: Int, pes: Int): Boolean {
        if (b[p + 3].toInt() and 0x20 != 0 && b[p + 4].toInt() and 0xFF > 0 && b[p + 5].toInt() and 0x40 != 0) return true
        var k = pes + 9 + (b[pes + 8].toInt() and 0xFF)
        while (k + 3 < p + 188) {
            if (b[k].toInt() == 0 && b[k + 1].toInt() == 0 && b[k + 2].toInt() == 1) {
                val n = b[k + 3].toInt() and 0xFF
                if (n and 0x9F == 7 || n and 0x9F == 5) return true          // H.264
                if (n == 0x40 || n == 0x42 || n == 0x26 || n == 0x28) return true  // HEVC
                k += 3
            }
            k++
        }
        return false
    }
}

/// Octets prêts à partir
internal class Bytes(size: Int) {
    var data = ByteArray(size)
    var length = 0
    fun put(src: ByteArray, from: Int, n: Int) {
        if (length + n > data.size) data = data.copyOf(maxOf(data.size * 2, length + n))
        System.arraycopy(src, from, data, length, n)
        length += n
    }
}

/**
 * Le serveur redémarre la chaîne (souvent au passage des pubs) et renvoie d'un coup les dernières secondes.
 *
 * Un direct ne peut pas prendre d'avance : si, après un redémarrage, on a reçu plus de secondes d'images qu'il ne
 * s'est écoulé de temps, le surplus a forcément déjà été vu. On le retire, jusqu'à l'image complète la plus proche.
 * Cela marche même si le serveur a réencodé les images.
 */
internal class TsRestart(private val log: (String) -> Unit) {
    val out = Bytes(256 * 1024)

    private var pcrPid = -1
    private var foreign = 0
    private var last = -1L
    private var content = 0L        // ms d'images reçues depuis le début, sans les doublons
    private var started = -1L

    // Avance maximale du flux sur la pendule, sur les 30 à 60 dernières secondes
    private var best = Long.MIN_VALUE
    private var older = Long.MIN_VALUE
    private var window = 0L

    // Après un redémarrage : on retient le temps de voir ce que le serveur renvoie
    private var holding = false
    private val held = Bytes(1024 * 1024)
    private class Key(val at: Int, val content: Long)
    private val keys = ArrayList<Key>()
    private var before = 0L
    private var since = 0L
    private var gap = 0L
    private var lastArrival = 0L
    private var peak = 0L
    private var rose = 0L

    fun feed(b: ByteArray, length: Int, at: Long) {
        out.length = 0
        if (started < 0) { started = at; window = at }
        var p = 0
        while (p + 188 <= length) {
            packet(b, p, at)
            if (holding) held.put(b, p, 188) else out.put(b, p, 188)
            p += 188
        }
        lastArrival = at
        check(at)
    }

    /// Rien de nouveau n'est arrivé : la retenue doit quand même se terminer
    fun tick(at: Long) { out.length = 0; check(at) }

    private fun packet(b: ByteArray, p: Int, at: Long) {
        val pid = Ts.pid(b, p)
        val pcr = Ts.pcr(b, p)
        if (pcr >= 0) {
            if (pcrPid < 0) pcrPid = pid
            if (pid == pcrPid) { foreign = 0; clock(pcr, at) }
            else if (++foreign > 40) { pcrPid = pid; foreign = 0; clock(pcr, at) }
        }
        if (holding) {
            val pes = Ts.pes(b, p)
            if (pes >= 0 && Ts.isVideo(b, pes) && Ts.isKey(b, p, pes)) keys.add(Key(held.length, content - before))
        }
    }

    private fun clock(pcr: Long, at: Long) {
        if (last >= 0) {
            val d = Ts.diff(pcr, last)
            if (d < -45_000 || d > 5 * 90_000L) restart(at) else content += d / 90
            // Le reste de la division est gardé pour ne pas dériver
            last = if (d in -45_000..5 * 90_000L) (last + d / 90 * 90) and Ts.MASK else pcr
        } else last = pcr
        val lead = content - (at - started)
        if (holding) {
            if (lead > peak + 100) { peak = lead; rose = at }
        } else {
            if (at - window > 30_000) { older = best; best = Long.MIN_VALUE; window = at }
            if (lead > best) best = lead
        }
    }

    private fun restart(at: Long) {
        // Encore un redémarrage pendant la retenue : ce qui était retenu sera renvoyé
        if (holding) content = before
        else { before = content; gap = at - lastArrival; since = at }
        holding = true
        held.length = 0
        keys.clear()
        peak = content - (at - started)
        rose = at
    }

    private fun check(at: Long) {
        if (!holding) return
        if (at - rose < 1_000 && at - since < 6_000 && held.length < 24_000_000) return
        val base = maxOf(best, older)
        val extra = peak - base
        val got = content - before
        val key = if (extra > 700) keys.lastOrNull { it.content <= extra } else null
        val dropped = key?.content ?: 0L
        log("Redémarrage serveur : coupé ${sec(gap)} s, reçu ${sec(got)} s, sauté ${sec(dropped)} s")
        if (key != null && dropped > 0) {
            // Les sons commencés avant l'image retenue sont incomplets : on attend le suivant
            val ready = HashSet<Int>()
            var p = 0
            while (p < held.length) {
                val pid = Ts.pid(held.data, p)
                val pes = Ts.pes(held.data, p) >= 0
                if (p >= key.at) {
                    if (pes || table(held.data, p)) ready.add(pid)
                    if (pid in ready) out.put(held.data, p, 188)
                } else if (table(held.data, p)) out.put(held.data, p, 188)
                p += 188
            }
            content -= dropped
            best = peak - dropped; older = Long.MIN_VALUE; window = at
        } else out.put(held.data, 0, held.length)
        holding = false
        held.length = 0
        if (held.data.size > 8_000_000) held.data = ByteArray(1024 * 1024)
        keys.clear()
    }

    /// Tables du flux (et non image ou son)
    private fun table(b: ByteArray, p: Int): Boolean {
        if (Ts.pid(b, p) < 0x20) return true
        if (!Ts.begins(b, p) || !Ts.hasPayload(b, p)) return false
        val q = Ts.payload(b, p)
        return q + 1 < p + 188 && q + 1 + (b[q].toInt() and 0xFF) < p + 188 && b[q].toInt() == 0 && b[q + 1].toInt() == 2
    }

    private fun sec(ms: Long) = "${ms / 1000},${(ms % 1000) / 100}"
}

/**
 * Horloge continue : après un redémarrage du serveur, VLC se figeait le temps de se recaler sur la nouvelle horloge.
 * On décale donc les horaires de la suite pour qu'elle s'enchaîne avec ce qui a déjà été envoyé.
 */
internal class TsClock {
    private var pcrPid = -1
    private var foreign = 0
    private var last = -1L          // dernière horloge reçue
    private var offset = 0L
    private var sentPcr = 0L
    private var sentDts = -1L       // dernière image envoyée
    private var step = 3_600L
    private val counters = IntArray(8192) { -1 }
    private val shift = IntArray(8192)
    private val seen = IntArray(8192)
    private var epoch = 0

    fun fix(b: ByteArray, length: Int) {
        var p = 0
        while (p + 188 <= length) { packet(b, p); p += 188 }
    }

    private fun packet(b: ByteArray, p: Int) {
        val pid = Ts.pid(b, p)
        val pes = Ts.pes(b, p)
        val flags = if (pes >= 0) (b[pes + 7].toInt() and 0xC0) else 0
        val pts = if (flags != 0) Ts.time(b, pes + 9) else -1L
        val hasDts = flags == 0xC0 && pes + 19 <= p + 188
        val dts = if (hasDts) Ts.time(b, pes + 14) else pts
        val video = pes >= 0 && Ts.isVideo(b, pes)

        var pcr = Ts.pcr(b, p)
        if (pcr >= 0) {
            if (pcrPid < 0) pcrPid = pid
            if (pid == pcrPid) foreign = 0
            else if (++foreign > 40) { pcrPid = pid; foreign = 0 }
        }
        if (pcr >= 0 && pid == pcrPid) {
            if (last >= 0) {
                val d = Ts.diff(pcr, last)
                if (d < -45_000 || d > 90_000) join(pcr, if (video) dts else -1L)
            }
            last = pcr
            sentPcr = (pcr + offset) and Ts.MASK
        } else if (dts >= 0 && last >= 0) {
            // Image ou son du nouveau flux arrivé avant sa première horloge
            val d = Ts.diff(dts, last)
            if (d < -10 * 90_000L || d > 15 * 90_000L) {
                last = (dts - 63_000) and Ts.MASK
                join(last, if (video) dts else -1L)
            }
        }

        if (pcr >= 0) {
            pcr = (pcr + offset) and Ts.MASK
            Ts.setPcr(b, p, pcr)
            if (epoch > 0) b[p + 5] = (b[p + 5].toInt() and 0x7F).toByte()
        }
        if (pts >= 0 && offset != 0L) {
            Ts.setTime(b, pes + 9, (pts + offset) and Ts.MASK)
            if (hasDts) Ts.setTime(b, pes + 14, (dts + offset) and Ts.MASK)
        }
        if (video && dts >= 0) {
            val v = (dts + offset) and Ts.MASK
            if (sentDts >= 0) Ts.diff(v, sentDts).let { if (it in 1_000..9_000) step = it }
            sentDts = v
        }

        // Numéros de paquets : ils se suivent aussi après le raccord
        val c = b[p + 3].toInt() and 0x0F
        if (seen[pid] != epoch) {
            seen[pid] = epoch
            if (counters[pid] >= 0) shift[pid] = (counters[pid] + (if (Ts.hasPayload(b, p)) 1 else 0) - c) and 0x0F
        }
        val n = (c + shift[pid]) and 0x0F
        counters[pid] = n
        b[p + 3] = ((b[p + 3].toInt() and 0xF0) or n).toByte()
    }

    private fun join(pcr: Long, dts: Long) {
        epoch++
        offset = Ts.diff(sentPcr + step, pcr)
        if (dts >= 0 && sentDts >= 0) {
            val late = Ts.diff(sentDts + step, dts + offset)
            if (late in 1..5 * 90_000L) offset += late
        }
    }
}
