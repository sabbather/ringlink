package io.github.ringlink.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Wykres zbiorczy: kilka pasków metryk na **jednej osi czasu**.
 *
 * Dlaczego tak: RemoteViews nie ma widoku wykresu, więc rysujemy bitmapę. Osobne osie X
 * dla każdej metryki marnowały ~40 dp na pasek i uniemożliwiały porównanie „co się działo
 * o 3:00". Tutaj jedna oś na dole obsługuje wszystkie paski.
 *
 * Elementy:
 *  - cieniowanie nocy (tło), żeby sen był widoczny bez legendy,
 *  - pasmo min–max + mediana (HR, SpO₂) — surowe epoki są zbyt zaszumione,
 *  - punkty (HRV, stres) — te metryki są z natury rzadkie, linia kłamałaby,
 *  - licznik pokrycia w tytule („181/279"), żeby brak danych nie wyglądał jak błąd.
 */
object ComboChart {

    const val W = 880

    private const val LEFT = 96f
    private const val RIGHT = 12f
    private const val TOP = 10f
    private const val BOTTOM = 58f
    private const val NIGHT_ALPHA = 26
    private const val BAND_ALPHA = 46

    enum class Mode { BAND, DOTS }

    data class Point(val t: Long, val v: Float, val lo: Float? = null, val hi: Float? = null)

    data class Strip(
        val title: String,
        val color: Int,
        val mode: Mode,
        val points: List<Point>,
    )

    data class Night(val from: Long, val to: Long)

    fun render(
        strips: List<Strip>,
        from: Long,
        to: Long,
        nights: List<Night>,
        textColor: Int,
        dimColor: Int,
        heightPx: Int,
    ): Bitmap {
        val h = heightPx.coerceIn(220, 2400)
        val bmp = Bitmap.createBitmap(W, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)
        if (strips.isEmpty() || to <= from) return bmp

        val plotTop = TOP
        val plotBottom = h - BOTTOM
        val stripH = (plotBottom - plotTop) / strips.size

        fun x(t: Long) = LEFT + (W - LEFT - RIGHT) *
            ((t - from).toFloat() / (to - from).toFloat()).coerceIn(0f, 1f)

        // Noc jako delikatne tło pod wszystkimi paskami.
        val nightPaint = Paint().apply {
            color = 0xFF3F51B5.toInt()
            alpha = NIGHT_ALPHA
            style = Paint.Style.FILL
        }
        nights.forEach { n ->
            val a = x(n.from)
            val b = x(n.to)
            if (b > a) canvas.drawRect(a, plotTop, b, plotBottom, nightPaint)
        }

        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF9E9E9E.toInt()
            alpha = 55
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            textSize = 27f
            isFakeBoldText = true
        }
        val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = dimColor
            textSize = 23f
            textAlign = Paint.Align.RIGHT
        }

        strips.forEachIndexed { i, s ->
            val top = plotTop + i * stripH
            val bottom = top + stripH
            val chartTop = top + 34f
            val chartBottom = bottom - 8f

            canvas.drawText(s.title, LEFT, top + 26f, titlePaint)

            val vals = s.points.map { it.v }
            if (vals.isEmpty()) return@forEachIndexed
            var min = s.points.map { it.lo ?: it.v }.min()
            var max = s.points.map { it.hi ?: it.v }.max()
            if (max - min < 1f) { max += 0.5f; min -= 0.5f }
            val pad = (max - min) * 0.1f
            min = if (min >= 0f) (min - pad).coerceAtLeast(0f) else min - pad
            max += pad
            val span = max - min

            fun y(v: Float) = chartTop + (chartBottom - chartTop) * (1f - (v - min) / span)

            // Skala Y: góra i dół paska.
            canvas.drawText(((max).toInt()).toString(), LEFT - 10f, chartTop + 8f, axisPaint)
            canvas.drawText(((min).toInt()).toString(), LEFT - 10f, chartBottom + 6f, axisPaint)
            canvas.drawLine(LEFT, chartBottom, W - RIGHT, chartBottom, grid)

            val color = s.color
            when (s.mode) {
                Mode.BAND -> {
                    // Pasmo min–max (delikatne) + mediana (linia).
                    val band = Path()
                    s.points.forEachIndexed { k, p ->
                        val px = x(p.t)
                        val py = y(p.hi ?: p.v)
                        if (k == 0) band.moveTo(px, py) else band.lineTo(px, py)
                    }
                    s.points.asReversed().forEach { p ->
                        band.lineTo(x(p.t), y(p.lo ?: p.v))
                    }
                    band.close()
                    canvas.drawPath(band, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        this.color = color
                        alpha = BAND_ALPHA
                        style = Paint.Style.FILL
                    })
                    val line = Path()
                    var started = false
                    s.points.forEachIndexed { k, p ->
                        val gap = if (k == 0) 0L else p.t - s.points[k - 1].t
                        if (k == 0 || gap > 30 * 60_000L) {
                            line.moveTo(x(p.t), y(p.v))
                            started = true
                        } else {
                            line.lineTo(x(p.t), y(p.v))
                        }
                    }
                    if (started) canvas.drawPath(line, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        this.color = color
                        strokeWidth = 4f
                        style = Paint.Style.STROKE
                        strokeCap = Paint.Cap.ROUND
                        strokeJoin = Paint.Join.ROUND
                    })
                }
                Mode.DOTS -> {
                    // Cienka linia łączy punkty (ciągłość trendu), a kropki przypominają,
                    // że to pojedyncze pomiary. Przerwa > 60 min zostaje przerwą.
                    val link = Path()
                    var linked = false
                    s.points.forEachIndexed { k, p ->
                        val gap = if (k == 0) 0L else p.t - s.points[k - 1].t
                        if (k == 0 || gap > 60 * 60_000L) {
                            link.moveTo(x(p.t), y(p.v))
                            linked = true
                        } else {
                            link.lineTo(x(p.t), y(p.v))
                        }
                    }
                    if (linked) canvas.drawPath(link, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        this.color = color
                        alpha = 120
                        strokeWidth = 2.5f
                        style = Paint.Style.STROKE
                        strokeJoin = Paint.Join.ROUND
                    })
                    val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        this.color = color
                        style = Paint.Style.FILL
                    }
                    s.points.forEach { p ->
                        canvas.drawCircle(x(p.t), y(p.v), 5f, dot)
                    }
                }
            }
        }

        // Wspólna oś czasu: 4 znaczniki.
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val xText = Paint(axisPaint).apply { textAlign = Paint.Align.CENTER }
        for (k in 0..3) {
            val t = from + (to - from) * k / 3
            val px = x(t).coerceIn(LEFT + 34f, W - RIGHT - 34f)
            canvas.drawLine(px, plotBottom, px, plotBottom + 6f, grid)
            canvas.drawText(fmt.format(Date(t)), px, h - 22f, xText)
        }
        return bmp
    }
}
