package com.king365.fire

/**
 * Retire les séquences que le serveur envoie plusieurs fois dans un même flux.
 *
 * Au passage des pubs, le fournisseur redémarre sa diffusion et renvoie les dernières secondes avec une nouvelle
 * horloge, sans couper la connexion. On reconnaît donc les images elles-mêmes : chaque image a une empreinte, et une
 * suite d'images déjà envoyée est sautée. Si la répétition arrive au rythme du direct (rien de nouveau derrière),
 * on la laisse passer : la sauter figerait l'image.
 */
class TsEcho(private val log: (String) -> Unit, private val now: () -> Long = System::currentTimeMillis) {
    var output = ByteArray(256 * 1024)
        private set
    private var outLen = 0

    // Image en cours : tous les paquets depuis son début
    private var unit = ByteArray(256 * 1024)
    private var unitLen = 0
    private var hash = SEED
    private var size = 0
    private var pts = -1L

    private var videoPid = -1
    private var pmtPid = -1

    // Empreintes des images déjà envoyées
    private val seen = LongArray(HISTORY)
    private var total = 0L
    private fun at(i: Long) = seen[(i % HISTORY).toInt()]

    // Images en attente : peut-être le début d'une répétition
    private class Held(val data: ByteArray, val hash: Long, val pts: Long)
    private val held = ArrayList<Held>()
    private var cursor = -1L        // image déjà envoyée attendue ensuite
    private var state = PASS
    private var start = 0L
    private var firstPts = -1L
    private var skipped = 0

    fun feed(data: ByteArray, length: Int): Int {
        outLen = 0
        var i = 0
        while (i + 188 <= length) { packet(data, i); i += 188 }
        // Son seul, ou image démesurée : on ne retient rien
        if (videoPid < 0 || unitLen > MAX_UNIT) flushUnit()
        return outLen
    }

    private fun packet(b: ByteArray, p: Int) {
        val pid = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
        val begins = b[p + 1].toInt() and 0x40 != 0
        val control = b[p + 3].toInt() and 0x30
        var q = p + 4
        if (control and 0x20 != 0) q += 1 + (b[p + 4].toInt() and 0xFF)
        val payload = control and 0x10 != 0 && q < p + 188

        if (pid == 0 && begins && payload) readPat(b, q, p + 188)
        if (begins && payload && pid != 0 && pid != pmtPid && q + 9 < p + 188 &&
            b[q].toInt() == 0 && b[q + 1].toInt() == 0 && b[q + 2].toInt() == 1 && b[q + 3].toInt() and 0xF0 == 0xE0
        ) {
            if (videoPid != pid) videoPid = pid
            endUnit()
            pts = if (b[q + 7].toInt() and 0x80 != 0 && q + 14 <= p + 188) readPts(b, q + 9) else -1L
            q += 9 + (b[q + 8].toInt() and 0xFF)
        }
        if (pid == videoPid && payload) {
            for (k in q until p + 188) hash = (hash xor (b[k].toLong() and 0xFF)) * PRIME
            size += maxOf(0, p + 188 - q)
        }
        // Tables du flux : toujours transmises, même pendant un saut
        if (state == SKIP && (pid == 0 || pid == pmtPid)) { put(b, p, 188); return }
        if (unitLen + 188 > unit.size) unit = unit.copyOf(unit.size * 2)
        System.arraycopy(b, p, unit, unitLen, 188)
        unitLen += 188
    }

    private fun readPat(b: ByteArray, q: Int, end: Int) {
        var k = q + 1 + (b[q].toInt() and 0xFF) + 8
        while (k + 4 <= end - 4) {
            val program = ((b[k].toInt() and 0xFF) shl 8) or (b[k + 1].toInt() and 0xFF)
            if (program != 0) { pmtPid = ((b[k + 2].toInt() and 0x1F) shl 8) or (b[k + 3].toInt() and 0xFF); return }
            k += 4
        }
    }

    private fun readPts(b: ByteArray, k: Int): Long {
        fun u(i: Int) = b[k + i].toLong() and 0xFF
        return ((u(0) shr 1) and 7 shl 30) or (u(1) shl 22) or ((u(2) shr 1) shl 15) or (u(3) shl 7) or (u(4) shr 1)
    }

    /// Une image est complète : on décide quoi en faire
    private fun endUnit() {
        if (size == 0) { flushUnit(); return }
        val h = hash
        when (state) {
            PASS -> {
                val i = if (size >= BIG) find(h) else -1L
                if (i >= 0) { state = WAIT; cursor = i + 1; start = now(); firstPts = pts; hold(h) }
                else send(h)
            }
            WAIT -> {
                if (cursor < total && at(cursor) == h) {
                    cursor++
                    hold(h)
                    if (held.size >= CONFIRM && held.sumOf { it.data.size } >= PROOF) { state = SKIP; skipped = held.size; held.clear() }
                } else {
                    release()
                    state = PASS
                    endUnit()
                    return
                }
            }
            SKIP -> {
                if (cursor < total && at(cursor) == h) {
                    cursor++
                    skipped++
                    val wall = now() - start
                    if (wall > PATIENCE && content() * 2 < wall * 3) {
                        log("Répétition au rythme du direct : laissée")
                        state = FOLLOW
                    }
                } else {
                    log("Répétition du serveur : ${(content() + 500) / 1000} s sautées")
                    state = PASS
                    endUnit()
                    return
                }
            }
            FOLLOW -> {
                if (cursor < total && at(cursor) == h) { cursor++; send(h) }
                else { state = PASS; endUnit(); return }
            }
        }
        reset()
    }

    /// Durée des images sautées, en ms
    private fun content(): Long {
        val d = if (pts >= 0 && firstPts >= 0) (pts - firstPts) / 90 else -1L
        return if (d in 0..600_000) d else skipped * 40L
    }

    /// Même grosse image envoyée il y a au moins une seconde, la plus récente
    private fun find(h: Long): Long {
        var i = total - MIN_AGE
        val oldest = maxOf(0L, total - HISTORY)
        while (i >= oldest) { if (at(i) == h) return i; i-- }
        return -1L
    }

    private fun hold(h: Long) { held.add(Held(unit.copyOf(unitLen), h, pts)) }

    private fun release() {
        for (x in held) { put(x.data, 0, x.data.size); remember(x.hash) }
        held.clear()
    }

    private fun send(h: Long) { put(unit, 0, unitLen); remember(h) }

    private fun remember(h: Long) { seen[(total % HISTORY).toInt()] = h; total++ }

    private fun flushUnit() {
        if (unitLen > 0) { release(); if (state == WAIT) state = PASS; put(unit, 0, unitLen) }
        reset()
    }

    private fun reset() { unitLen = 0; hash = SEED; size = 0 }

    private fun put(src: ByteArray, from: Int, n: Int) {
        if (outLen + n > output.size) output = output.copyOf(maxOf(output.size * 2, outLen + n))
        System.arraycopy(src, from, output, outLen, n)
        outLen += n
    }

    private companion object {
        const val PASS = 0; const val WAIT = 1; const val SKIP = 2; const val FOLLOW = 3
        const val SEED = -3750763034362895579L
        const val PRIME = 1099511628211L
        const val HISTORY = 9_000          // 3 minutes à 50 images par seconde
        const val MIN_AGE = 25L
        const val CONFIRM = 25              // une seconde d'images identiques
        const val PROOF = 60_000            // et assez de contenu : pas une image fixe
        const val BIG = 3_000
        const val PATIENCE = 2_500L
        const val MAX_UNIT = 4_000_000
    }
}
