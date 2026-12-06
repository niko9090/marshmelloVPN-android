package io.github.niko9090.marshmellovpn.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp
import io.github.niko9090.marshmellovpn.core.MarshmallowMood
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/** Colori del marshmallow: sopra, sotto, contorno. */
private data class Palette(val top: Color, val bottom: Color, val outline: Color)

private val Brand = Palette(Color(255, 252, 253), Color(255, 214, 226), Color(196, 120, 146))
private val Happy = Palette(Color(222, 248, 226), Color(96, 200, 120), Color(38, 130, 66))
private val Waiting = Palette(Color(255, 249, 222), Color(250, 208, 92), Color(196, 142, 24))
private val Sad = Palette(Color(255, 232, 230), Color(236, 112, 106), Color(176, 48, 48))
private val Asleep = Palette(Color(246, 246, 246), Color(204, 204, 204), Color(136, 136, 136))
private val Ink = Color(70, 44, 54)
private val Blush = Color(255, 128, 160, 150)
private val Tear = Color(90, 160, 235)

/** Il colore del titolo accanto al marshmallow, come su Windows. */
fun moodTitleColor(mood: MarshmallowMood): Color = when (mood) {
    MarshmallowMood.Felice -> Color(34, 139, 58)
    MarshmallowMood.Triste -> Color(190, 50, 50)
    MarshmallowMood.Addormentato -> Color(110, 110, 110)
    MarshmallowMood.InAttesa -> Color(205, 120, 0)
}

private fun paletteFor(mood: MarshmallowMood, brand: Boolean) = if (brand) Brand else when (mood) {
    MarshmallowMood.Felice -> Happy
    MarshmallowMood.InAttesa -> Waiting
    MarshmallowMood.Triste -> Sad
    MarshmallowMood.Addormentato -> Asleep
}

/** Disegna il marshmallow nel quadrato di lato [s] pixel (lo stesso disegno del client Windows). */
fun DrawScope.drawMarshmallow(s: Float, mood: MarshmallowMood, brand: Boolean = false) {
    val p = paletteFor(mood, brand)
    val stroke = max(1f, s / 22f)
    val bodyTopLeft = Offset(s * 0.10f, s * 0.14f)
    val bodySize = Size(s * 0.80f, s * 0.76f)
    val radius = CornerRadius(s * 0.26f, s * 0.26f)
    drawRoundRect(
        brush = Brush.verticalGradient(listOf(p.top, p.bottom), startY = bodyTopLeft.y, endY = bodyTopLeft.y + bodySize.height),
        topLeft = bodyTopLeft, size = bodySize, cornerRadius = radius,
    )
    drawRoundRect(color = p.outline, topLeft = bodyTopLeft, size = bodySize, cornerRadius = radius, style = Stroke(stroke))
    if (s >= 24) {
        val lidTopLeft = Offset(bodyTopLeft.x + stroke, bodyTopLeft.y + stroke * 0.6f)
        val lidSize = Size(bodySize.width - stroke * 2, s * 0.20f)
        drawOval(Color(255, 255, 255, 130), lidTopLeft, lidSize)
        drawArc(p.outline.copy(alpha = 110f / 255f), 10f, 160f, false, lidTopLeft, lidSize, style = Stroke(max(1f, stroke * 0.7f)))
    }

    val small = s < 26
    val eyeY = s * (if (small) 0.50f else 0.56f)
    val eyeDx = s * (if (small) 0.17f else 0.15f)
    val cx = s * 0.5f
    val eyeR = if (small) max(1.2f, s * 0.075f) else s * 0.052f
    val inkStroke = Stroke(if (small) max(1.3f, s / 13f) else s / 20f, cap = StrokeCap.Round)

    for (x in floatArrayOf(cx - eyeDx, cx + eyeDx)) {
        if (mood == MarshmallowMood.Addormentato) {
            drawArc(Ink, 20f, 140f, false, Offset(x - eyeR * 1.4f, eyeY - eyeR * 1.2f), Size(eyeR * 2.8f, eyeR * 2.2f), style = inkStroke)
        } else {
            drawCircle(Ink, eyeR, Offset(x, eyeY))
            if (s >= 32) drawCircle(Color.White, eyeR * 0.38f, Offset(x - eyeR * 0.45f, eyeY - eyeR * 0.45f))
        }
    }

    if ((mood == MarshmallowMood.Felice || mood == MarshmallowMood.InAttesa) && s >= 20) {
        val bw = s * 0.11f
        val bh = s * 0.065f
        drawOval(Blush, Offset(cx - eyeDx - s * 0.11f - bw / 2, eyeY + s * 0.07f), Size(bw, bh))
        drawOval(Blush, Offset(cx + eyeDx + s * 0.11f - bw / 2, eyeY + s * 0.07f), Size(bw, bh))
    }

    val mouthW = s * (if (small) 0.40f else 0.17f)
    val mouthY = s * (if (small) 0.66f else 0.68f)
    val mouthH = s * (if (small) 0.24f else 0.11f)
    when (mood) {
        MarshmallowMood.Felice ->
            drawArc(Ink, 15f, 150f, false, Offset(cx - mouthW / 2, mouthY - mouthH * 0.55f), Size(mouthW, mouthH), style = inkStroke)
        MarshmallowMood.Triste -> {
            val top = mouthY + if (small) mouthH * 0.15f else s * 0.01f
            drawArc(Ink, 200f, 140f, false, Offset(cx - mouthW / 2, top), Size(mouthW, mouthH), style = inkStroke)
            if (s >= 24) {
                val tx = cx + eyeDx + eyeR * 0.2f
                val ty = eyeY + eyeR * 1.3f
                val tw = s * 0.06f
                val drop = Path().apply {
                    moveTo(tx, ty)
                    lineTo(tx - tw / 2, ty + tw * 1.1f)
                    arcTo(androidx.compose.ui.geometry.Rect(tx - tw / 2, ty + tw * 0.7f, tx + tw / 2, ty + tw * 1.7f), 180f, -180f, false)
                    close()
                }
                drawPath(drop, Tear)
            }
        }
        MarshmallowMood.Addormentato ->
            drawLine(Ink, Offset(cx - mouthW * 0.3f, mouthY + s * 0.02f), Offset(cx + mouthW * 0.3f, mouthY + s * 0.02f), inkStroke.width, StrokeCap.Round)
        MarshmallowMood.InAttesa -> {
            val o = max(2f, s * 0.07f)
            drawCircle(Ink, o / 2, Offset(cx, mouthY - o * 0.2f + o / 2), style = inkStroke)
        }
    }
}

/** Il marshmallow fermo. */
@Composable
fun Marshmallow(mood: MarshmallowMood, size: Dp, modifier: Modifier = Modifier, brand: Boolean = false) {
    Canvas(modifier.size(size)) { drawMarshmallow(this.size.minDimension, mood, brand) }
}

/**
 * Il marshmallow che salta: un salto ogni volta che cambia [bounceKey] (lo stato della VPN), oppure di continuo con
 * [continuous] (striscia degli aggiornamenti). Si schiaccia un po' quando tocca terra.
 */
@Composable
fun BouncingMarshmallow(
    mood: MarshmallowMood,
    size: Dp,
    modifier: Modifier = Modifier,
    bounceKey: Any? = null,
    continuous: Boolean = false,
    brand: Boolean = false,
) {
    val phase = remember { Animatable(1f) }
    LaunchedEffect(bounceKey) {
        if (bounceKey != null) {
            phase.snapTo(0f)
            phase.animateTo(1f, tween(durationMillis = 600, easing = LinearEasing))
        }
    }
    val loop = if (continuous) {
        val t = rememberInfiniteTransition(label = "salto")
        t.animateFloat(0f, 1f, infiniteRepeatable(tween(800, easing = LinearEasing), RepeatMode.Restart), label = "fase").value
    } else null
    Canvas(modifier.size(size)) {
        val s = this.size.minDimension
        val f = loop ?: phase.value
        // Salto: sale e scende con un seno; vicino a terra si schiaccia (più largo, più basso).
        val lift = if (f >= 1f) 0f else sin(f * PI).toFloat() * s * 0.16f
        val ground = if (f >= 1f) 0f else max(0f, 1f - abs(f - 1f) * 8f).coerceAtMost(1f) + max(0f, 1f - f * 8f)
        val squash = 1f - 0.10f * ground.coerceIn(0f, 1f)
        val drawSize = s * 0.84f
        withTransform({
            translate(left = (s - drawSize) / 2f, top = s - drawSize - lift)
            scale(scaleX = 2f - squash, scaleY = squash, pivot = Offset(drawSize / 2f, drawSize))
        }) {
            drawMarshmallow(drawSize, mood, brand)
        }
    }
}
