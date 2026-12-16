package com.king365.fire

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

// ---------- Neige de Noël sur l'accueil (décembre seulement, s'arrête seule le 31 au soir) ----------

enum class Fete { AUCUNE, NOEL, SAINT_VALENTIN, PAQUES, HALLOWEEN }

object Neige {
    /// Décor du mois : décembre = Noël, février = Saint-Valentin, octobre = Halloween,
    /// mois où tombe Pâques (mars ou avril, calculé chaque année) = Pâques
    val fete: Fete
        get() {
            val cal = Calendar.getInstance()
            return when (cal.get(Calendar.MONTH)) {
                Calendar.DECEMBER -> Fete.NOEL
                Calendar.FEBRUARY -> Fete.SAINT_VALENTIN
                Calendar.OCTOBER -> Fete.HALLOWEEN
                paquesMois(cal.get(Calendar.YEAR)) -> Fete.PAQUES
                else -> Fete.AUCUNE
            }
        }

    val active: Boolean get() = fete == Fete.NOEL

    /// Mois de Pâques (calendrier grégorien, algorithme de Meeus) au format Calendar.MONTH
    fun paquesMois(year: Int): Int {
        val a = year % 19
        val b = year / 100
        val c = year % 100
        val d = b / 4
        val e = b % 4
        val f = (b + 8) / 25
        val g = (b - f + 1) / 3
        val h = (19 * a + b - d - g + 15) % 30
        val i = c / 4
        val k = c % 4
        val l = (32 + 2 * e + 2 * i - h - k) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val month = (h + l - 7 * m + 114) / 31   // 3 = mars, 4 = avril
        return if (month == 3) Calendar.MARCH else Calendar.APRIL
    }
}

/// Décor posé sur une tuile de l'accueil selon la fête du mois (rien en dehors des fêtes)
@Composable
fun FeteDeco(seed: Int, small: Boolean, modifier: Modifier = Modifier) {
    when (Neige.fete) {
        Fete.NOEL -> SnowCap(seed, if (small) 0.22f else 0.30f, modifier)
        Fete.SAINT_VALENTIN -> Canvas(modifier) { valentinDeco(seed, small) }
        Fete.PAQUES -> Canvas(modifier) { paquesDeco(seed, small) }
        Fete.HALLOWEEN -> Canvas(modifier) { halloweenDeco(seed, small) }
        Fete.AUCUNE -> {}
    }
}

/// Animation de fond selon la fête : neige, cœurs, pétales ou chauves-souris
@Composable
fun FeteFall(modifier: Modifier = Modifier) {
    when (Neige.fete) {
        Fete.AUCUNE -> {}
        else -> SnowFall(modifier, fete = Neige.fete)
    }
}

// ---------- Formes ----------

private fun heartPath(c: Offset, s: Float) = Path().apply {
    fun p(x: Float, y: Float) = Offset(c.x + x * s, c.y + y * s)
    val a = p(0f, 6f); moveTo(a.x, a.y)
    p(-10f, -2f).let { b -> p(-10f, -12f).let { d -> p(-4f, -13f).let { e -> cubicTo(b.x, b.y, d.x, d.y, e.x, e.y) } } }
    p(-1f, -13.5f).let { b -> p(0f, -11f).let { d -> p(0f, -9f).let { e -> cubicTo(b.x, b.y, d.x, d.y, e.x, e.y) } } }
    p(0f, -11f).let { b -> p(1f, -13.5f).let { d -> p(4f, -13f).let { e -> cubicTo(b.x, b.y, d.x, d.y, e.x, e.y) } } }
    p(10f, -12f).let { b -> p(10f, -2f).let { d -> p(0f, 6f).let { e -> cubicTo(b.x, b.y, d.x, d.y, e.x, e.y) } } }
    close()
}

private fun batPath(c: Offset, s: Float, flap: Float) = Path().apply {
    // flap : 0..1, battement d'ailes (les pointes montent et descendent)
    val wy = -7f + flap * 8f
    val pts = listOf(
        0f to -3f, 3f to -1f, 8f to -5f, 14f to -4f, 18f to wy, 17f to 2f, 14f to 4f, 11f to 2f, 8f to 5f,
        5f to 2.5f, 0f to 6f, -5f to 2.5f, -8f to 5f, -11f to 2f, -14f to 4f, -17f to 2f, -18f to wy,
        -14f to -4f, -8f to -5f, -3f to -1f
    )
    pts.forEachIndexed { i, (x, y) ->
        val px = c.x + x * s
        val py = c.y + y * s
        if (i == 0) moveTo(px, py) else lineTo(px, py)
    }
    close()
}

private val valentinColors = listOf(Color(0xFFFF4D6D), Color(0xFFFF8FAB), Color.White, Color(0xFFFF2A55))

private fun androidx.compose.ui.graphics.drawscope.DrawScope.valentinDeco(seed: Int, small: Boolean) {
    val w = size.width
    val h = size.height
    val r = Random(seed)
    val k = w / 230f
    // Fil de la guirlande
    val wire = Path().apply { moveTo(0f, h * 0.05f); quadraticBezierTo(w / 2, h * 0.16f, w, h * 0.05f) }
    drawPath(wire, Color(0xFFFFD1DC), style = androidx.compose.ui.graphics.drawscope.Stroke(1.5f * k))
    val n = if (small) 5 else 7
    for (i in 0 until n) {
        val x = (i + 0.5f) / n * w
        val y = h * 0.09f + sin(i * 1.3f) * h * 0.02f
        drawPath(heartPath(Offset(x, y), k * (0.9f + r.nextFloat() * 0.4f)), valentinColors[r.nextInt(valentinColors.size)])
    }
    repeat(3) {
        drawPath(heartPath(Offset(w * (0.1f + r.nextFloat() * 0.8f), h * (0.6f + r.nextFloat() * 0.35f)), k * 0.6f), Color(0xFFFFB3C6).copy(alpha = 0.35f))
    }
}

private val eggColors = listOf(
    Color(0xFFFFD166) to Color(0xFFEF476F), Color(0xFFA0E7E5) to Color(0xFF5E60CE),
    Color(0xFFFFADAD) to Color(0xFFFFD6A5), Color(0xFFCAFFBF) to Color(0xFF3A86FF)
)

private fun androidx.compose.ui.graphics.drawscope.DrawScope.paquesDeco(seed: Int, small: Boolean) {
    val w = size.width
    val h = size.height
    val r = Random(seed)
    val k = w / 230f
    val gh = h * (if (small) 0.09f else 0.16f)
    // Herbe
    drawRect(Color(0xFF4CAF50), Offset(0f, h - gh * 0.7f), Size(w, gh))
    val greens = listOf(Color(0xFF5CB85C), Color(0xFF7ED957), Color(0xFF4CAF50))
    for (i in 0..40) {
        val x = i * w / 40
        val blade = Path().apply {
            moveTo(x, h)
            quadraticBezierTo(x + (r.nextFloat() - 0.5f) * 8f, h - gh * (0.6f + r.nextFloat() * 0.8f), x + (r.nextFloat() - 0.5f) * 12f, h - gh * (0.9f + r.nextFloat() * 0.7f))
        }
        drawPath(blade, greens[r.nextInt(3)], style = androidx.compose.ui.graphics.drawscope.Stroke(3f * k, cap = androidx.compose.ui.graphics.StrokeCap.Round))
    }
    // Œufs
    val n = if (small) 2 else 3
    val es = k * (if (small) 0.8f else 1.4f)
    for (i in 0 until n) {
        val (c1, c2) = eggColors[(seed + i).mod(4)]
        val cx = (i + 0.7f) / (n + 0.4f) * w
        val cy = h - gh * 0.75f
        rotate((r.nextFloat() - 0.5f) * 40f, Offset(cx, cy)) {
            drawOval(c1, Offset(cx - 9 * es, cy - 12 * es), Size(18 * es, 24 * es))
            val band = Path().apply {
                moveTo(cx - 9 * es, cy - es)
                quadraticBezierTo(cx - 4.5f * es, cy - 5 * es, cx, cy - es)
                quadraticBezierTo(cx + 4.5f * es, cy + 3 * es, cx + 9 * es, cy - es)
                lineTo(cx + 9 * es, cy + 3 * es)
                quadraticBezierTo(cx + 4.5f * es, cy - es, cx, cy + 3 * es)
                quadraticBezierTo(cx - 4.5f * es, cy + 7 * es, cx - 9 * es, cy + 3 * es)
                close()
            }
            drawPath(band, c2)
            drawCircle(Color.White.copy(alpha = 0.8f), 1.6f * es, Offset(cx - 4 * es, cy - 6 * es))
        }
    }
    // Petites fleurs en haut à gauche
    for (i in 0 until 3) {
        val fx = w * (0.08f + i * 0.07f)
        val fy = h * (0.08f + (i % 2) * 0.05f)
        for (p in 0 until 5) {
            val a = p * 2 * PI.toFloat() / 5
            drawCircle(Color.White, 3.5f * k, Offset(fx + cos(a) * 5 * k, fy + sin(a) * 5 * k))
        }
        drawCircle(Color(0xFFFFD166), 2.8f * k, Offset(fx, fy))
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.halloweenDeco(seed: Int, small: Boolean) {
    val w = size.width
    val h = size.height
    val r = Random(seed)
    val k = w / 230f
    val left = seed % 2 != 0
    // Toile d'araignée dans un coin
    val cx = if (left) 0f else w
    val radius = w * 0.42f
    val web = Color.White.copy(alpha = 0.72f)
    val angles = List(6) { i -> (i / 5f) * (PI.toFloat() / 2f) }.map { if (left) it else PI.toFloat() - it }
    for (a in angles) drawLine(web, Offset(cx, 0f), Offset(cx + cos(a) * radius, sin(a) * radius), 1.2f)
    for (ring in 1..4) {
        val rr = radius * ring / 4.5f
        val path = Path()
        angles.forEachIndexed { i, a ->
            val x = cx + cos(a) * rr
            val y = sin(a) * rr
            if (i == 0) path.moveTo(x, y) else {
                val pa = angles[i - 1]
                val mx = (cx + cos(pa) * rr + x) / 2 * 0.97f + cx * 0.03f
                val my = (sin(pa) * rr + y) / 2 * 0.97f
                path.quadraticBezierTo(mx, my, x, y)
            }
        }
        drawPath(path, web, style = androidx.compose.ui.graphics.drawscope.Stroke(1f))
    }
    // Araignée qui pend
    val sx = w * (if (left) 0.78f else 0.22f)
    val sy = h * (0.25f + r.nextFloat() * 0.15f)
    drawLine(web, Offset(sx, 0f), Offset(sx, sy), 1f)
    val black = Color(0xFF111111)
    for (dx in listOf(-1f, 1f)) for (dy in listOf(-1f, -0.3f, 0.4f, 1f)) {
        drawLine(black, Offset(sx, sy), Offset(sx + dx * 9 * k, sy + dy * 6 * k), 1.4f * k)
    }
    drawCircle(black, 5 * k, Offset(sx, sy))
    // Citrouille dans le coin du bas
    val ps = k * (if (small) 0.8f else 1f)
    val px = w * (if (left) 0.15f else 0.85f)
    val py = h * 0.86f
    drawOval(Color(0xFFE8701A), Offset(px - 16 * ps, py - 11 * ps), Size(18 * ps, 22 * ps))
    drawOval(Color(0xFFE8701A), Offset(px - 2 * ps, py - 11 * ps), Size(18 * ps, 22 * ps))
    drawOval(Color(0xFFFF8C1A), Offset(px - 9 * ps, py - 12 * ps), Size(18 * ps, 24 * ps))
    drawRect(Color(0xFF4A7A2A), Offset(px - 1.5f * ps, py - 16 * ps), Size(3 * ps, 6 * ps))
    val face = Color(0xFF3A1300)
    val eyes = Path().apply {
        moveTo(px - 6 * ps, py - 3 * ps); lineTo(px - 3 * ps, py - 6 * ps); lineTo(px, py - 3 * ps); close()
        moveTo(px, py - 3 * ps); lineTo(px + 3 * ps, py - 6 * ps); lineTo(px + 6 * ps, py - 3 * ps); close()
        moveTo(px - 6 * ps, py + 4 * ps); lineTo(px - 3 * ps, py + 7 * ps); lineTo(px, py + 5 * ps)
        lineTo(px + 3 * ps, py + 7 * ps); lineTo(px + 6 * ps, py + 4 * ps); close()
    }
    drawPath(eyes, face)
}

/**
 * Neige posée en haut d'une tuile, qui « coule » en coulures arrondies de longueurs variées.
 * [seed] donne à chaque tuile ses propres coulures ; [base] = part de la hauteur couverte.
 */
@Composable
fun SnowCap(seed: Int, base: Float = 0.30f, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val r = Random(seed)
        val edge = h * base
        // Petits flocons discrets sur la tuile
        repeat(4) {
            flake(Offset(w * (0.08f + r.nextFloat() * 0.84f), h * (0.55f + r.nextFloat() * 0.40f)), h * (0.03f + r.nextFloat() * 0.02f), 0.25f)
        }
        val white = Color.White
        drawRect(white, size = Size(w, edge))
        // Bord ondulé
        var x = 0f
        while (x < w) {
            val rad = w * (0.04f + r.nextFloat() * 0.04f)
            drawCircle(white, rad, Offset(x, edge))
            x += rad * 1.3f
        }
        // Coulures arrondies
        x = w * r.nextFloat() * 0.06f
        while (x < w) {
            val dw = w * (0.07f + r.nextFloat() * 0.07f)
            val depth = h * (base + 0.05f + r.nextFloat() * 0.28f)
            val x1 = x
            val x2 = x + dw
            val xc = (x1 + x2) / 2
            val mid = edge + (depth - edge) * 0.45f
            val drip = Path().apply {
                moveTo(x1, edge - 2f)
                cubicTo(x1, mid, xc - dw * 0.28f, depth, xc, depth)
                cubicTo(xc + dw * 0.28f, depth, x2, mid, x2, edge - 2f)
                close()
            }
            drawPath(drip, white)
            x = x2 + w * r.nextFloat() * 0.07f
        }
    }
}

/// Flocon à six branches
private fun androidx.compose.ui.graphics.drawscope.DrawScope.flake(c: Offset, radius: Float, alpha: Float) {
    val col = Color.White.copy(alpha = alpha)
    val stroke = (radius * 0.18f).coerceAtLeast(1f)
    for (i in 0 until 6) {
        val a = i * PI.toFloat() / 3f
        drawLine(col, c, Offset(c.x + cos(a) * radius, c.y + sin(a) * radius), stroke)
    }
}

private class Flocon(var x: Float, var y: Float, val speed: Float, val size: Float, val sway: Float, val phase: Float, val alpha: Float, val color: Int)

private val petalColors = listOf(Color(0xFFFFD6E0), Color(0xFFFFF3B0), Color.White, Color(0xFFCAFFBF))
private val fallHearts = listOf(Color(0xFFFF4D6D), Color(0xFFFF8FAB), Color(0xFFFFC2D1))

/// Animation de fond (dessinée par-dessus, sans bloquer la télécommande) :
/// flocons (Noël), cœurs (Saint-Valentin), pétales (Pâques), chauves-souris + lune (Halloween)
@Composable
fun SnowFall(modifier: Modifier = Modifier, count: Int = 70, fete: Fete = Fete.NOEL) {
    val n = when (fete) { Fete.HALLOWEEN -> 12; Fete.SAINT_VALENTIN, Fete.PAQUES -> 40; else -> count }
    val flakes = remember(fete) {
        val r = Random(7)
        List(n) {
            Flocon(
                x = r.nextFloat(), y = r.nextFloat(),
                speed = if (fete == Fete.HALLOWEEN) 0.04f + r.nextFloat() * 0.05f else 0.025f + r.nextFloat() * 0.05f,
                size = 1.5f + r.nextFloat() * 3.5f,
                sway = 0.004f + r.nextFloat() * 0.01f,
                phase = r.nextFloat() * 6.28f,
                alpha = 0.45f + r.nextFloat() * 0.5f,
                color = r.nextInt(4)
            )
        }
    }
    var time by remember { mutableLongStateOf(0L) }
    LaunchedEffect(fete) {
        var last = 0L
        while (true) {
            withFrameMillis { now ->
                if (last == 0L) last = now
                val dt = (now - last).coerceAtMost(100) / 1000f
                last = now
                for (f in flakes) {
                    if (fete == Fete.HALLOWEEN) {
                        // Les chauves-souris traversent l'écran de gauche à droite
                        f.x += f.speed * dt
                        if (f.x > 1.05f) { f.x = -0.05f; f.y = Random.nextFloat() * 0.8f }
                    } else {
                        f.y += f.speed * dt
                        if (f.y > 1.02f) { f.y = -0.02f; f.x = Random.nextFloat() }
                    }
                }
                time = now
            }
        }
    }
    Canvas(modifier) {
        val t = time / 1000f
        if (fete == Fete.HALLOWEEN) {
            drawCircle(Color(0xFFFFF4C2).copy(alpha = 0.9f), size.height * 0.075f, Offset(size.width * 0.9f, size.height * 0.15f))
        }
        for (f in flakes) {
            val px = (f.x + sin(t * 0.8f + f.phase) * f.sway) * size.width
            val py = f.y * size.height
            when (fete) {
                Fete.SAINT_VALENTIN ->
                    drawPath(heartPath(Offset(px, py), density * (0.3f + f.size * 0.12f)), fallHearts[f.color % 3].copy(alpha = f.alpha))
                Fete.PAQUES -> rotate((t * 40f + f.phase * 57f) % 360f, Offset(px, py)) {
                    drawOval(petalColors[f.color].copy(alpha = f.alpha), Offset(px - f.size * density, py - f.size * density * 0.6f),
                        Size(f.size * density * 2f, f.size * density * 1.2f))
                }
                Fete.HALLOWEEN -> {
                    val bx = f.x * size.width
                    val by = (f.y + sin(t * 2f + f.phase) * 0.02f) * size.height
                    val flap = (sin(t * 12f + f.phase) + 1f) / 2f
                    drawPath(batPath(Offset(bx, by), density * (0.5f + f.size * 0.15f), flap), Color(0xFF0A0A0A))
                }
                else -> drawCircle(Color.White.copy(alpha = f.alpha), f.size * density / 2f, Offset(px, py))
            }
        }
    }
}
