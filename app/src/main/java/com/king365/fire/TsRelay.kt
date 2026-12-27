package com.king365.fire

import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/**
 * Relais local entre le serveur et VLC pour les chaînes en direct (.ts).
 *
 * Quand le serveur coupe, il renvoie les dernières secondes à la reconnexion : la même pub repassait plusieurs
 * fois. Le relais se reconnecte lui-même, reconnaît à l'horloge du flux (PCR) ce qui a déjà été envoyé,
 * et le saute. VLC, lui, voit un seul flux continu. Une seule connexion au serveur à la fois.
 */
class TsRelay(private val userAgent: () -> String, private val log: (String) -> Unit) {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val lock = Any()
    @Volatile private var session: Session? = null
    private var count = 0

    init {
        Thread({
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: continue
                Thread({ serve(client) }, "relais-client").apply { isDaemon = true }.start()
            }
        }, "relais").apply { isDaemon = true }.start()
    }

    /// Lien local à donner à VLC à la place du vrai
    fun open(url: String): String = synchronized(lock) {
        session?.close()
        val s = Session(++count, url)
        session = s
        "http://127.0.0.1:${server.localPort}/${s.id}.ts"
    }

    /// Ferme la connexion au serveur (abonnements limités à un écran)
    fun close() = synchronized(lock) {
        session?.close()
        session = null
    }

    fun release() {
        close()
        runCatching { server.close() }
    }

    private fun serve(client: Socket) {
        val s = session
        runCatching {
            client.soTimeout = 5_000
            val path = readRequest(client.getInputStream())
            if (s == null || path != "/${s.id}.ts") return@runCatching
            s.run(client)
        }
        runCatching { client.close() }
    }

    private fun readRequest(input: InputStream): String {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n") && sb.length < 8_192) {
            val c = input.read()
            if (c < 0) break
            sb.append(c.toChar())
        }
        return sb.split(' ').getOrElse(1) { "" }
    }

    private inner class Session(val id: Int, val url: String) {
        @Volatile private var closed = false
        @Volatile private var upstream: HttpURLConnection? = null
        @Volatile private var client: Socket? = null

        fun close() {
            closed = true
            runCatching { client?.close() }
            // Peut attendre le réseau : 0,3 s au plus, pour ne pas ralentir le zapping
            val u = upstream
            if (u != null) Thread { runCatching { u.disconnect() } }.apply { isDaemon = true; start(); join(300) }
        }

        private fun connect(): HttpURLConnection {
            var target = URL(url)
            repeat(6) {
                val c = target.openConnection() as HttpURLConnection
                c.connectTimeout = 8_000
                c.readTimeout = 10_000
                c.instanceFollowRedirects = false   // http → https n'est pas suivi tout seul
                c.setRequestProperty("User-Agent", userAgent())
                c.setRequestProperty("Accept-Encoding", "identity")
                upstream = c
                val code = c.responseCode
                val next = c.getHeaderField("Location")
                if (code !in 300..399 || next == null) return c
                c.disconnect()
                target = URL(target, next)
            }
            error("trop de redirections")
        }

        fun run(socket: Socket) {
            client = socket
            if (closed) return
            val out = socket.getOutputStream()
            val first = runCatching { connect() }.getOrNull()
            val code = first?.let { runCatching { it.responseCode }.getOrNull() } ?: 502
            val type = first?.contentType.orEmpty().lowercase()
            if (code != 200 || "mpegurl" in type) {
                // Refus du serveur, ou liste HLS : VLC s'adresse directement au serveur
                val answer = if (code == 200) "302 Found\r\nLocation: ${first!!.url}" else "$code Erreur"
                runCatching { first?.disconnect() }
                out.write("HTTP/1.1 $answer\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())

            val seam = TsSeam(log)
            val echo = TsEcho(log)
            val restart = TsRestart(log)
            val clock = TsClock()
            var c = first
            var fails = 0
            while (!closed) {
                val before = seam.sent
                if (c != null) {
                    runCatching { c!!.inputStream.use { pump(it, out, seam, echo, restart, clock) } }
                    runCatching { c!!.disconnect() }
                    if (clientGone) return
                }
                if (closed) return
                fails = if (seam.sent > before) 1 else fails + 1
                if (fails > 5) { log("Relais : abandon après 5 essais"); return }
                if (fails == 1) log("Relais : flux coupé, reconnexion")
                Thread.sleep(if (fails == 1) 300L else 1_000L * fails)
                if (closed) return
                c = runCatching { connect() }.getOrNull()?.takeIf { runCatching { it.responseCode }.getOrNull() == 200 }
                if (c == null) runCatching { upstream?.disconnect() }
                seam.reconnected()
            }
        }

        private var clientGone = false

        private fun pump(
            input: InputStream, out: OutputStream, seam: TsSeam, echo: TsEcho, restart: TsRestart, clock: TsClock
        ) {
            // La réception ne dépend pas du rythme de VLC : l'heure d'arrivée dit si le serveur renvoie du déjà vu
            val queue = java.util.concurrent.LinkedBlockingQueue<Chunk>()
            val room = java.util.concurrent.Semaphore(QUEUE)
            val reader = Thread {
                val buf = ByteArray(188 * 348)
                try {
                    while (!closed) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        room.acquire(n)
                        queue.put(Chunk(buf.copyOf(n), System.currentTimeMillis()))
                    }
                } catch (_: Exception) {
                } finally {
                    queue.offer(Chunk(ByteArray(0), 0L))
                }
            }
            reader.isDaemon = true
            reader.start()
            try {
                while (!closed) {
                    val c = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (c != null && c.data.isEmpty()) return
                    if (c == null) restart.tick(System.currentTimeMillis())
                    else {
                        room.release(c.data.size)
                        val ready = seam.feed(c.data, c.data.size)
                        if (seam.raw) { send(out, seam.output, ready); continue }
                        restart.feed(seam.output, ready, c.at)
                    }
                    if (restart.out.length == 0) continue
                    val n = echo.feed(restart.out.data, restart.out.length)
                    clock.fix(echo.output, n)
                    send(out, echo.output, n)
                }
            } finally {
                reader.interrupt()
            }
        }

        private fun send(out: OutputStream, data: ByteArray, n: Int) {
            if (n > 0) try {
                out.write(data, 0, n)
            } catch (e: Exception) {
                clientGone = true   // VLC a fermé
                throw e
            }
        }
    }

    private class Chunk(val data: ByteArray, val at: Long)

    private companion object {
        const val QUEUE = 12_000_000    // octets en attente au maximum
    }
}

/// Recolle les morceaux d'un flux MPEG-TS : tout ce qui a déjà été envoyé est retiré
class TsSeam(private val log: (String) -> Unit, private val now: () -> Long = System::currentTimeMillis) {
    /// Octets à envoyer après `feed`
    var output = ByteArray(188 * 400)
        private set
    private var outLen = 0
    var sent = 0L
        private set

    private var pending = ByteArray(0)
    private var pcrPid = -1
    private var last = -1L          // dernière horloge envoyée (90 kHz)
    private var since = 0           // paquets envoyés depuis cette horloge
    var raw = false                 // ce n'est pas du TS : on ne touche à rien
        private set

    private var skipping = false
    private var skipStart = 0L
    private var skipLimit = 0L
    private var skipFirst = -1L
    private var matched = false
    private var left = 0
    private var blind = 0

    /// Nouvelle connexion : le serveur va sans doute renvoyer du déjà vu
    fun reconnected() {
        pending = ByteArray(0)
        if (last >= 0) startSkip(12_000)
    }

    private fun startSkip(limit: Long) {
        skipping = true; matched = false; left = 0; blind = 0; skipFirst = -1L
        skipStart = now(); skipLimit = limit
    }

    fun feed(data: ByteArray, length: Int): Int {
        outLen = 0
        if (raw) { put(data, 0, length); return done() }
        val all = if (pending.isEmpty()) data.copyOf(length) else pending + data.copyOf(length)
        var i = 0
        while (i + 188 <= all.size) {
            if (all[i] != SYNC || (i + 188 < all.size && all[i + 188] != SYNC)) {
                // Calage sur le début d'un paquet
                var j = i + 1
                while (j + 188 < all.size && !(all[j] == SYNC && all[j + 188] == SYNC)) j++
                if (last < 0 && sent == 0L && j + 188 >= all.size && all.size >= 188 * 20) {
                    raw = true
                    put(all, 0, all.size)
                    pending = ByteArray(0)
                    return done()
                }
                if (j + 188 >= all.size) { i = maxOf(i, all.size - 188); break }
                i = j
                continue
            }
            if (keep(all, i)) put(all, i, 188)
            i += 188
        }
        pending = all.copyOfRange(i, all.size)
        return done()
    }

    private fun done(): Int { sent += outLen; return outLen }

    private fun put(src: ByteArray, from: Int, n: Int) {
        if (outLen + n > output.size) output = output.copyOf(maxOf(output.size * 2, outLen + n))
        System.arraycopy(src, from, output, outLen, n)
        outLen += n
    }

    /// Le paquet doit-il être envoyé ?
    private fun keep(b: ByteArray, p: Int): Boolean {
        val pcr = clock(b, p)
        if (skipping) return keepWhileSkipping(pcr)
        if (pcr < 0) { since++; return true }
        // Une horloge qui saute sans coupure est traitée par TsRestart
        last = pcr; since = 0
        return true
    }

    private fun keepWhileSkipping(pcr: Long): Boolean {
        if (now() - skipStart > skipLimit) {
            log("Relais : raccord introuvable, le flux continue")
            return resume(pcr)
        }
        if (pcr >= 0) {
            blind = 0
            if (skipFirst < 0) skipFirst = pcr
            val d = diff(pcr, last)
            when {
                d == 0L && !matched -> { matched = true; left = since; return false }
                d > 0L || d <= -MAX_BACK -> {
                    val seconds = diff(last, skipFirst) / 90_000
                    if (d in 1 until MAX_FORWARD && seconds > 0) log("Relais : $seconds s déjà vues sautées")
                    return resume(pcr)
                }
                !matched -> return false
            }
        } else if (++blind > 6_000 && !matched) {
            pcrPid = -1; last = -1L   // l'horloge a changé de piste : nouveau flux
            return resume(-1L)
        }
        if (!matched) return false
        // Raccord exact : on saute aussi les paquets déjà envoyés après cette horloge
        if (left > 0) { left--; return false }
        val seconds = diff(last, skipFirst) / 90_000
        if (seconds > 0) log("Relais : $seconds s déjà vues sautées")
        skipping = false
        if (pcr >= 0) { last = pcr; since = 0 } else since++
        return true
    }

    private fun resume(pcr: Long): Boolean {
        skipping = false
        if (pcr >= 0) last = pcr
        else if (last >= 0) last = -1L
        since = 0
        return true
    }

    /// Horloge du paquet (PCR, base 90 kHz), ou -1
    private fun clock(b: ByteArray, p: Int): Long {
        if (b[p + 3].toInt() and 0x20 == 0) return -1
        if (b[p + 4].toInt() and 0xFF < 7 || b[p + 5].toInt() and 0x10 == 0) return -1
        val pid = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
        if (pcrPid < 0) pcrPid = pid
        if (pid != pcrPid) return -1
        fun u(k: Int) = (b[p + k].toLong() and 0xFF)
        return (u(6) shl 25) or (u(7) shl 17) or (u(8) shl 9) or (u(9) shl 1) or (u(10) shr 7)
    }

    /// Écart signé entre deux horloges (elles reviennent à zéro toutes les 26 h)
    private fun diff(a: Long, b: Long): Long {
        val d = (a - b) and MASK
        return if (d > MASK / 2) d - MASK - 1 else d
    }

    private companion object {
        const val SYNC: Byte = 0x47
        const val MASK = (1L shl 33) - 1
        const val HALF_SECOND = 45_000L
        const val MAX_BACK = 120 * 90_000L
        const val MAX_FORWARD = 600 * 90_000L
    }
}
