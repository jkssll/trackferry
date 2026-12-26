package com.trackferry.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class StageWave(override val id: String, override val label: String) : StageChoice {
    Ridge("ridge", "山影"), Flow("flow", "流光"), Bars("bars", "柱状"), Blocks("blocks", "电平"),
    Mirror("mirror", "镜像"), Dots("dots", "点阵"), Off("off", "关闭");

    val usesBands get() = this != Ridge && this != Off
}

@Composable
internal fun PlayerWave(
    modifier: Modifier, style: StageWave, playing: Boolean, animate: Boolean, tone: Color,
    motion: StageMotion, originalTone: Color, points: Int = 28,
) {
    when (style) {
        StageWave.Off -> return
        StageWave.Ridge -> SpectrumWave(modifier, playing, originalTone, points, animate)
        else -> Box(modifier.graphicsLayer().drawWithCache {
            // 进度条上方原有的 72% 高度。其余的空间留给小鱼，短屏也不侵占歌词。
            val width = size.width.coerceAtLeast(1f)
            val height = (size.height * .72f).coerceAtLeast(1f)
            val draw = if (style == StageWave.Flow) ribbons(width, height, density, tone, motion)
                else columns(style, width, height, density, tone, motion)
            onDrawBehind {
                motion.observe()
                draw()
            }
        })
    }
}

private fun columns(style: StageWave, w: Float, h: Float, dp: Float, tone: Color, s: StageMotion): DrawScope.() -> Unit {
    val count = when (style) {
        StageWave.Bars -> (w / dp / 8).toInt().coerceIn(42, 192)
        StageWave.Blocks -> (w / dp / 14).toInt().coerceIn(32, 148)
        StageWave.Mirror -> (w / dp / 10).toInt().coerceIn(52, 180)
        else -> (w / dp / 7).toInt().coerceIn(64, 220)
    }
    val step = w / count
    val colors = Array(count) { spectral(tone, it / (count - 1f)) }
    val blocks = Array(9) { spectral(tone, .05f + it / 8f * .9f) }
    val bar = minOf(step * .21f, 2.4f * dp)
    val bw = minOf(11 * dp, step * .65f)
    val bh = h / 9f * .68f
    val corner = CornerRadius(minOf(2.2f * dp, bw / 2, bh / 2))
    val dot = minOf(step, h / 8) * .36f
    val radius = minOf(step * .18f, 1.75f * dp)
    val rows = (h / (radius * 5.2f)).toInt().coerceIn(1, 14)
    val pitch = minOf(radius * 2.6f, h / (2 * rows + 1))
    return {
        val sweep = s.time * .35f % 1f
        for (i in 0 until count) {
            val t = i / (count - 1f)
            val x = step * (i + .5f)
            val color = colors[i]
            when (style) {
                StageWave.Bars -> {
                    val level = sqrt(s.band(t))
                    val y = if (s.energy == 0f) minOf(2 * bar, h) else h * level
                    if (y >= 1f) drawRoundRect(color, Offset(x - bar, h - y), Size(2 * bar, y), CornerRadius(bar), alpha = .38f + .6f * level)
                }
                StageWave.Blocks -> {
                    val lit = s.band(t) * 9
                    val peak = minOf(8, (s.peak(t) * 9).toInt())
                    for (k in 0..8) {
                        val on = (lit - k).coerceIn(0f, 1f)
                        val fill = when {
                            on > .05f -> blocks[k].copy(.35f + .65f * on)
                            k == peak && k > 0 -> Color.White.copy(.75f)
                            k == 0 && s.energy == 0f -> blocks[0].copy(.24f)
                            else -> continue
                        }
                        drawRoundRect(fill, Offset(x - bw / 2, h - h / 9 * (k + .5f) - bh / 2), Size(bw, bh), corner)
                    }
                }
                StageWave.Mirror -> {
                    val lit = s.band(abs(2 * t - 1)) * rows
                    drawCircle(color, radius, Offset(x, h / 2), .9f)
                    for (k in 1..rows) {
                        val on = (lit - k + 1).coerceIn(0f, 1f)
                        if (on <= .02f) break
                        val fall = 1 - k * .7f / rows
                        val r = radius * (.55f + .45f * fall)
                        drawCircle(color, r, Offset(x, h / 2 - k * pitch), on * fall)
                        drawCircle(color, r, Offset(x, h / 2 + k * pitch), on * fall * .8f)
                    }
                }
                StageWave.Dots -> {
                    val lit = s.band(t) * 8
                    val shine = (1 - abs(t - sweep) * 9).coerceAtLeast(0f) * .25f * (s.energy * 10).coerceAtMost(1f)
                    for (k in 0..7) {
                        val on = (lit - k).coerceIn(0f, 1f)
                        val p = Offset(x, h - h / 8 * (k + .5f))
                        if (on > .04f) drawCircle(color, dot * (.55f + .45f * on), p, .4f + .6f * on)
                        else drawCircle(Ink, dot * .32f, p, .035f + shine)
                    }
                }
                else -> Unit
            }
        }
    }
}

private class Ribbon(val speed: Float, val freq: Float, val phase: Float, val scale: Float, val fill: Float, val line: Float, width: Float) {
    val top = Stroke(width)
    val bottom = Stroke(width * .55f)
}

private const val POINTS = 48

/** 与桌面一致的三层谐波。只更新上下两条边的纵坐标，Catmull-Rom 切线连接相邻采样点。 */
private fun ribbons(w: Float, h: Float, dp: Float, tone: Color, s: StageMotion): DrawScope.() -> Unit {
    val layers = arrayOf(
        Ribbon(1.15f, 2.2f, 2.1f, .72f, .14f, .34f, 1.1f * dp),
        Ribbon(-1.55f, 3.1f, 4.4f, .86f, .20f, .56f, 1.5f * dp),
        Ribbon(2.05f, 2.6f, 0f, 1f, .30f, .94f, 2.2f * dp),
    )
    val mid = h * .56f
    val core = Offset(w / 2, mid)
    val glow = Brush.radialGradient(listOf(Color.White, Color.Transparent), core, w * .36f)
    val brush = Brush.horizontalGradient(List(7) { i ->
        spectral(tone, i / 6f).copy(sin(PI * i / 6).toFloat().coerceAtLeast(0f).pow(.85f))
    })
    val envelope = FloatArray(POINTS) { sin(PI * it / (POINTS - 1)).toFloat().coerceAtLeast(0f).pow(1.65f) }
    val spec = FloatArray(POINTS)
    val upper = FloatArray(POINTS)
    val lower = FloatArray(POINTS)
    val edge = Path()
    val fill = Path()
    val dx = w / (POINTS - 1)
    fun curve(path: Path, y: FloatArray, reverse: Boolean) {
        val step = if (reverse) -1 else 1
        var i = if (reverse) POINTS - 1 else 0
        if (reverse) path.lineTo(w, y[i]) else path.moveTo(0f, y[i])
        repeat(POINTS - 1) {
            val j = i + step
            path.cubicTo(dx * (i + step / 3f), y[i] + (y[j] - y[(i - step).coerceIn(y.indices)]) / 6,
                dx * (j - step / 3f), y[j] - (y[(j + step).coerceIn(y.indices)] - y[i]) / 6, dx * j, y[j])
            i = j
        }
    }
    return draw@{
        drawLine(brush, Offset(0f, mid), Offset(w, mid), dp, alpha = .32f + s.beat * .28f)
        if (s.energy == 0f) return@draw
        val bass = sqrt(s.bass)
        val low = sqrt(s.mean(6, 18))
        val high = sqrt(s.mean(18, 36))
        val treble = sqrt(s.mean(36, 56))
        val energy = sqrt(s.energy)
        // Windows 静音时仍有基础波形。电视没有频谱时连基础振幅也一起落平。
        val half = h * .48f * (1 + s.beat * .24f) * minOf(1f, energy * 5)
        for (i in spec.indices) {
            val t = i / (POINTS - 1f)
            spec[i] = sqrt(s.band(t) * .34f + (s.band(t - .035f) + s.band(t + .035f)) * .23f +
                (s.band(t - .075f) + s.band(t + .075f)) * .10f)
        }
        for (layer in layers) {
            val phase = s.time * layer.speed
            for (i in spec.indices) {
                val f = PI.toFloat() * i / (POINTS - 1) * layer.freq
                val a = sin(f + phase + layer.phase) * (.42f + bass * .58f)
                val b = sin(f * 1.85f - phase * 1.32f + layer.phase * 1.4f) * (.28f + low * .48f)
                val c = cos(f * 2.9f + phase * 1.8f) * (.14f + high * .32f + treble * .18f)
                val amp = envelope[i] * half * layer.scale
                val crest = (a * .52f + b * .32f + c * .16f) * amp * (.38f + energy * .72f)
                val thick = (.12f + spec[i] * .44f + energy * .24f) * amp
                val asym = (b - c) * .26f * thick
                upper[i] = (mid + crest - thick + asym).coerceIn(0f, h)
                lower[i] = (mid + crest * .55f + thick * .82f + asym * .4f).coerceIn(0f, h)
            }
            edge.reset()
            curve(edge, upper, false)
            fill.reset()
            fill.addPath(edge)
            curve(fill, lower, true)
            fill.close()
            drawPath(fill, brush, layer.fill)
            drawPath(edge, brush, layer.line, layer.top)
            edge.reset()
            curve(edge, lower, false)
            drawPath(edge, brush, layer.line * .48f, layer.bottom)
        }
        if (s.beat > .08f) scale(1f, h * .31f / (w * .36f), core) {
            drawCircle(glow, w * .36f, core, .28f * s.beat)
        }
    }
}
