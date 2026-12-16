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
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

// ---------- Neige de Noël sur l'accueil (décembre seulement, s'arrête seule le 31 au soir) ----------

object Neige {
    val active: Boolean
        get() = Calendar.getInstance().get(Calendar.MONTH) == Calendar.DECEMBER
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

private class Flocon(var x: Float, var y: Float, val speed: Float, val size: Float, val sway: Float, val phase: Float, val alpha: Float)

/// Flocons qui tombent doucement sur tout l'écran (dessinés par-dessus, sans bloquer la télécommande)
@Composable
fun SnowFall(modifier: Modifier = Modifier, count: Int = 70) {
    val flakes = remember {
        val r = Random(7)
        List(count) {
            Flocon(
                x = r.nextFloat(), y = r.nextFloat(),
                speed = 0.025f + r.nextFloat() * 0.05f,          // part de l'écran par seconde
                size = 1.5f + r.nextFloat() * 3.5f,
                sway = 0.004f + r.nextFloat() * 0.01f,
                phase = r.nextFloat() * 6.28f,
                alpha = 0.45f + r.nextFloat() * 0.5f
            )
        }
    }
    var time by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameMillis { now ->
                if (last == 0L) last = now
                val dt = (now - last).coerceAtMost(100) / 1000f
                last = now
                for (f in flakes) {
                    f.y += f.speed * dt
                    if (f.y > 1.02f) { f.y = -0.02f; f.x = Random.nextFloat() }
                }
                time = now
            }
        }
    }
    Canvas(modifier) {
        val t = time / 1000f
        for (f in flakes) {
            val px = (f.x + sin(t * 0.8f + f.phase) * f.sway) * size.width
            drawCircle(Color.White.copy(alpha = f.alpha), f.size * density / 2f, Offset(px, f.y * size.height))
        }
    }
}
