package com.trackferry.tv

import androidx.core.graphics.createBitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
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
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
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
    fun colors() = IntArray(count) { spectral(tone, it / (count - 1f)).toArgb() }
    return when (style) {
        StageWave.Mirror -> mirror(count, step, h, dp, colors(), s)
        StageWave.Dots -> dots(count, step, h, colors(), s)
        StageWave.Blocks -> blocks(count, step, h, dp, tone, s)
        else -> {
            val colors = Array(count) { spectral(tone, it / (count - 1f)) }
            val bar = minOf(step * .21f, 2.4f * dp)
            val round = CornerRadius(bar)
            val draw: DrawScope.() -> Unit = {
                for (i in 0 until count) {
                    val level = sqrt(s.band(i / (count - 1f)))
                    val y = if (s.energy == 0f) minOf(2 * bar, h) else h * level
                    if (y >= 1f) drawRoundRect(colors[i], Offset(step * (i + .5f) - bar, h - y),
                        Size(2 * bar, y), round, alpha = .38f + .6f * level)
                }
            }
            draw
        }
    }
}

/** 每格一个颜色值，最近邻采样。轮廓仍用原尺寸的矢量，整排共用一次绘制。 */
private class Grid(val width: Int, height: Int, dx: Float, dy: Float, top: Float = 0f) {
    private val pixels = IntArray(width * height)
    private val bitmap = createBitmap(width, height)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        isFilterBitmap = false
        shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply { setScale(dx, dy); postTranslate(0f, top) })
        }
    }

    fun set(x: Int, y: Int, color: Int, alpha: Float) {
        pixels[y * width + x] = (color and 0xffffff) or ((alpha * 255f + .5f).toInt() shl 24)
    }

    fun upload() = bitmap.setPixels(pixels, 0, width, 0, 0, width, bitmap.height)
}

private fun mirror(count: Int, step: Float, h: Float, dp: Float, colors: IntArray, s: StageMotion): DrawScope.() -> Unit {
    val radius = minOf(step * .18f, 1.75f * dp)
    val rows = (h / (radius * 5.2f)).toInt().coerceIn(1, 14)
    val pitch = minOf(radius * 2.6f, h / (2 * rows + 1))
    val grid = Grid(count, rows * 2 + 1, step, pitch, h / 2 - (rows + .5f) * pitch)
    val pts = Array(rows + 1) { FloatArray(count * 4) }
    val sizes = IntArray(rows + 1)
    for (i in 0 until count) {
        grid.set(i, rows, colors[i], .9f)
        pts[0][i * 2] = step * (i + .5f)
        pts[0][i * 2 + 1] = h / 2
    }
    return {
        sizes.fill(0)
        sizes[0] = count * 2
        for (i in 0 until count) {
            val x = step * (i + .5f)
            val lit = s.band(abs(2 * (i / (count - 1f)) - 1)) * rows
            for (k in 1..rows) {
                val on = (lit - k + 1).coerceIn(0f, 1f)
                if (on <= .02f) break
                val fall = 1 - k * .7f / rows
                grid.set(i, rows - k, colors[i], on * fall)
                grid.set(i, rows + k, colors[i], on * fall * .8f)
                val a = pts[k]
                val p = sizes[k]
                a[p] = x; a[p + 1] = h / 2 - k * pitch
                a[p + 2] = x; a[p + 3] = h / 2 + k * pitch
                sizes[k] += 4
            }
        }
        grid.upload()
        for (k in 0..rows) {
            if (sizes[k] == 0) break
            grid.paint.strokeWidth = radius * 2 * (.55f + .45f * (1 - k * .7f / rows))
            drawContext.canvas.nativeCanvas.drawPoints(pts[k], 0, sizes[k], grid.paint)
        }
    }
}

private fun dots(count: Int, step: Float, h: Float, colors: IntArray, s: StageMotion): DrawScope.() -> Unit {
    val dot = minOf(step, h / 8) * .36f
    val grid = Grid(count, 8, step, h / 8)
    val lit = FloatArray(count * 16)
    val dim = FloatArray(lit.size)
    val partial = android.graphics.Path()
    return {
        var n = 0
        var m = 0
        partial.rewind()
        val sweep = s.time * .35f % 1f
        for (i in 0 until count) {
            val x = step * (i + .5f)
            val t = i / (count - 1f)
            val level = s.band(t) * 8
            val shine = (1 - abs(t - sweep) * 9).coerceAtLeast(0f) * .25f * (s.energy * 10).coerceAtMost(1f)
            for (k in 0..7) {
                val on = (level - k).coerceIn(0f, 1f)
                val y = h - h / 8 * (k + .5f)
                if (on <= .04f) {
                    grid.set(i, 7 - k, Ink.toArgb(), .035f + shine)
                    dim[m++] = x; dim[m++] = y
                } else {
                    grid.set(i, 7 - k, colors[i], .4f + .6f * on)
                    if (on == 1f) { lit[n++] = x; lit[n++] = y }
                    else partial.addCircle(x, y, dot * (.55f + .45f * on), android.graphics.Path.Direction.CW)
                }
            }
        }
        grid.upload()
        val canvas = drawContext.canvas.nativeCanvas
        grid.paint.strokeWidth = dot * 2
        if (n > 0) canvas.drawPoints(lit, 0, n, grid.paint)
        grid.paint.strokeWidth = dot * .64f
        if (m > 0) canvas.drawPoints(dim, 0, m, grid.paint)
        if (!partial.isEmpty) canvas.drawPath(partial, grid.paint)
    }
}

private fun blocks(count: Int, step: Float, h: Float, dp: Float, tone: Color, s: StageMotion): DrawScope.() -> Unit {
    val colors = IntArray(9) { spectral(tone, .05f + it / 8f * .9f).toArgb() }
    val bw = minOf(11 * dp, step * .65f)
    val bh = h / 9f * .68f
    val corner = minOf(2.2f * dp, bw / 2, bh / 2)
    val grid = Grid(count, 9, step, h / 9)
    val cells = android.graphics.Path()
    for (i in 0 until count) for (k in 0..8) {
        val x = step * (i + .5f) - bw / 2
        val y = h - h / 9 * (k + .5f) - bh / 2
        cells.addRoundRect(x, y, x + bw, y + bh, corner, corner, android.graphics.Path.Direction.CW)
    }
    return {
        for (i in 0 until count) {
            val t = i / (count - 1f)
            val lit = s.band(t) * 9
            val peak = minOf(8, (s.peak(t) * 9).toInt())
            for (k in 0..8) {
                val on = (lit - k).coerceIn(0f, 1f)
                when {
                    on > .05f -> grid.set(i, 8 - k, colors[k], .35f + .65f * on)
                    k == peak && k > 0 -> grid.set(i, 8 - k, -1, .75f)
                    k == 0 && s.energy == 0f -> grid.set(i, 8, colors[0], .24f)
                    else -> grid.set(i, 8 - k, 0, 0f)
                }
            }
        }
        grid.upload()
        drawContext.canvas.nativeCanvas.drawPath(cells, grid.paint)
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
            path.cubicTo(dx * (i + step / 3f), y[i] + (y[j] - y[(i - step).coerceIn(0, y.lastIndex)]) / 6,
                dx * (j - step / 3f), y[j] - (y[(j + step).coerceIn(0, y.lastIndex)] - y[i]) / 6, dx * j, y[j])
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
