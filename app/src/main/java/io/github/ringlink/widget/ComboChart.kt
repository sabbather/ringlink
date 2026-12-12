package io.github.ringlink.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.DashPathEffect
import android.graphics.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.round

/**
 * Wykres zbiorczy: kilka pasków metryk na **jednej osi czasu**.
 *
 * Dlaczego tak: RemoteViews nie ma widoku wykresu, więc rysujemy bitmapę. Osobne osie X
 * dla każdej metryki marnowały ~40 dp na pasek i uniemożliwiały porównanie „co się działo
 * o 3:00". Tutaj jedna oś na dole obsługuje wszystkie paski.
 *
 * Elementy:
 *  - pionowa linia na każdej pełnej godzinie, przez wszystkie paski, z podpisem godziny,
 *  - cieniowanie nocy (tło), żeby sen był widoczny bez legendy,
 *  - pasmo min–max + cienka mediana (HR, SpO₂) — surowe pomiary są zbyt zaszumione,
 *  - punkty (HRV, stres) — te metryki są z natury rzadkie, linia kłamałaby,
 *  - rzadkie dane łączy cienka linia **przerywana** (do 3 h), więc trend widać, ale nie
 *    udajemy pomiarów, których nie było,
 *  - „ładne" znaczniki osi Y (40 · 60 · 80 · 100, nie skrajne 39 i 97).
 *
 * Obliczenia osi są w [ChartAxis], żeby dało się je sprawdzić na JVM.
 */
object ComboChart {

    const val W = 880

    private const val LEFT = 68f
    private const val RIGHT = 10f
    private const val TOP = 4f
    /** Rząd podpisów godzin pod wykresem. */
    private const val BOTTOM = 40f
    /** Wysokość wiersza z tytułem paska; oś Y zaczyna się pod nim, żeby się nie stykały. */
    private const val TITLE_H = 44f
    private const val NIGHT_ALPHA = 30
    private const val BAND_ALPHA = 52
    private const val HOUR_ALPHA = 38
    private const val SIX_HOUR_ALPHA = 74

    enum class Mode { BAND, DOTS, BARS }

    data class Point(val t: Long, val v: Float, val lo: Float? = null, val hi: Float? = null)

    /** A horizontal reference line, e.g. today's average or the wearer's 1.00× norm. */
    data class Ref(val value: Float, val color: Int, val dashed: Boolean)

    data class Strip(
        val title: String,
        val color: Int,
        val mode: Mode,
        val points: List<Point>,
        val refs: List<Ref> = emptyList(),
    )

    data class Night(val from: Long, val to: Long)

    /** Przerwa w danych dłuższa niż tyle to już luka: dane rzadkie, nie ciągłe. */
    private const val DENSE_GAP_MS = 30 * 60_000L
    /** Lukę do 3 h łączy cienka linia przerywana; dłuższej nie rysujemy wcale. */
    private const val BRIDGE_GAP_MS = 3 * 60 * 60_000L

    fun render(
        strips: List<Strip>,
        from: Long,
        to: Long,
        nights: List<Night>,
        textColor: Int,
        dimColor: Int,
        widthPx: Int = W,
        heightPx: Int,
        offsetMs: Int = TimeZone.getDefault().getOffset(to),
    ): Bitmap {
        // Rysunek ma rozmiar miejsca na ekranie: bez rozciągania w ImageView (fitXY) tekst
        // zachowuje proporcje, a na osi Y mieści się więcej znaczników.
        val w = widthPx.coerceIn(320, W)
        val h = heightPx.coerceIn(220, 2400)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)
        if (strips.isEmpty() || to <= from) return bmp

        val plotTop = TOP
        val plotBottom = h - BOTTOM
        val plotRight = w - RIGHT
        val plotWidth = plotRight - LEFT
        val stripH = (plotBottom - plotTop) / strips.size

        fun x(t: Long) = LEFT + plotWidth * ((t - from).toFloat() / (to - from).toFloat()).coerceIn(0f, 1f)

        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = dimColor
            style = Paint.Style.STROKE
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            textSize = 26f
            isFakeBoldText = true
        }
        val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = dimColor
            textSize = 22f
            textAlign = Paint.Align.RIGHT
        }

        // 1. Noc jako delikatne tło pod wszystkim.
        val nightPaint = Paint().apply {
            color = 0xFF3F51B5.toInt()
            alpha = NIGHT_ALPHA
            style = Paint.Style.FILL
        }
        // Delikatne tło tam, gdzie pomiarów naprawdę nie ma. Pustka bez wyjaśnienia wygląda
        // jak błąd rysowania; pas mówi „tu nie było danych”, nie udając linii.
        val noDataPaint = Paint().apply {
            color = 0xFF808080.toInt()
            alpha = 30
            style = Paint.Style.FILL
        }
        ChartAxis.clipNights(nights, from, to).forEach { span ->
            canvas.drawRect(x(span[0]), plotTop, x(span[1]), plotBottom, nightPaint)
        }

        // 2. Pionowa linia na każdej pełnej godzinie, przez wszystkie paski.
        val hours = ChartAxis.hourStarts(from, to, offsetMs)
        val every = ChartAxis.labelEvery(hours.size, plotWidth / ((to - from) / 3_600_000f).coerceAtLeast(1f))
        val hourFmt = SimpleDateFormat("HH", Locale.getDefault())
        val hourPaint = Paint(axisPaint).apply { textAlign = Paint.Align.CENTER }
        hours.forEachIndexed { i, t ->
            val px = x(t)
            val six = isSixHourBoundary(t, offsetMs)
            line.alpha = if (six) SIX_HOUR_ALPHA else HOUR_ALPHA
            line.strokeWidth = if (six) 1.6f else 1f
            canvas.drawLine(px, plotTop, px, plotBottom, line)
            if (i % every == 0) canvas.drawText(hourFmt.format(Date(t)), px, h - 12f, hourPaint)
        }

        // 3. Paski: tytuł, „ładne" znaczniki osi Y, dane.
        strips.forEachIndexed { i, s ->
            val top = plotTop + i * stripH
            val bottom = top + stripH
            val chartTop = top + TITLE_H
            val chartBottom = bottom - 10f

            canvas.drawText(s.title, LEFT, top + 29f, titlePaint)

            // Linia oddzielająca paski, żeby było widać, gdzie kończy się skala jednej metryki.
            if (i > 0) {
                line.alpha = 46
                line.strokeWidth = 1f
                canvas.drawLine(LEFT, top, plotRight, top, line)
            }

            val vals = s.points.map { it.v }
            if (vals.isEmpty()) return@forEachIndexed
            // Bars read from zero — a bar starting at 0.9 would exaggerate every wobble around
            // the norm. Reference lines are part of the range, so 1.00× is always on screen.
            val low = if (s.mode == Mode.BARS) 0f else s.points.minOf { it.lo ?: it.v }
            val high = maxOf(
                s.points.maxOf { it.hi ?: it.v },
                s.refs.maxOfOrNull { it.value } ?: Float.NEGATIVE_INFINITY,
            ).coerceAtLeast(low + 0.2f)
            // Im niższy pasek, tym mniej znaczników mieści się na osi bez stykania się.
            val maxTicks = ((chartBottom - chartTop) / 48f).toInt().coerceIn(2, 5)
            val ticks = ChartAxis.niceTicks(low, high, maxTicks)
            val min = ticks.first()
            val max = ticks.last()
            val span = (max - min).coerceAtLeast(0.001f)

            fun y(v: Float) = chartTop + (chartBottom - chartTop) * (1f - (v - min) / span)

            ticks.forEach { v ->
                val py = y(v)
                line.alpha = 30
                line.strokeWidth = 1f
                canvas.drawLine(LEFT, py, plotRight, py, line)
                canvas.drawText(label(v), LEFT - 9f, py + 8f, axisPaint)
            }

            // Puste pasy per metryka: HR/SpO₂ od pół godziny, rzadkie punkty dopiero od 3 h.
            // Słupki same pokazują brak danych — puste miejsce między nimi nie jest „dziurą”.
            if (s.mode != Mode.BARS) {
                val gapMs = if (s.mode == Mode.BAND) DENSE_GAP_MS else BRIDGE_GAP_MS
                ChartAxis.missingSpans(from, to, s.points.map { it.t }, gapMs).forEach { span ->
                    canvas.drawRect(x(span[0]), chartTop, x(span[1]), chartBottom, noDataPaint)
                }
            }

            when (s.mode) {
                Mode.BAND -> drawBand(canvas, s, ::x, ::y, s.color)
                Mode.DOTS -> drawDots(canvas, s, ::x, ::y, s.color)
                Mode.BARS -> drawBars(canvas, s, ::x, ::y, from, to, plotWidth)
            }

            s.refs.forEach { ref ->
                val paint = paint(ref.color, 220, 2.5f).apply {
                    if (ref.dashed) pathEffect = DashPathEffect(floatArrayOf(12f, 9f), 0f)
                }
                val py = y(ref.value)
                canvas.drawLine(LEFT, py, plotRight, py, paint)
            }
        }
        return bmp
    }

    /**
     * Slupki: szerokość jednego koszyka minus margines, podstawa na zerze. Koszyk bez odczytu
     * po prostu nie ma słupka.
     */
    private fun drawBars(
        canvas: Canvas,
        s: Strip,
        x: (Long) -> Float,
        y: (Float) -> Float,
        from: Long,
        to: Long,
        plotWidth: Float,
    ) {
        if (s.points.isEmpty() || to <= from) return
        val step = s.points.zipWithNext()
            .map { (a, b) -> b.t - a.t }
            .filter { it > 0 }
            .minOrNull()
        val slotPx = if (step != null) plotWidth * step.toFloat() / (to - from) else plotWidth / s.points.size
        val half = (slotPx * 0.38f).coerceAtLeast(1.5f)
        val paint = paint(s.color, 220, 0f, fill = true)
        val base = y(0f)
        s.points.forEach { p ->
            val cx = x(p.t)
            val top = y(p.v).coerceAtMost(base - 1f)
            canvas.drawRoundRect(cx - half, top, cx + half, base, 4f, 4f, paint)
        }
    }

    /** Czy pełna godzina [t] to 00, 06, 12 albo 18 — te linie są wyraźniejsze. */
    private fun isSixHourBoundary(t: Long, offsetMs: Int): Boolean =
        (((t + offsetMs) / 3_600_000L) % 6) == 0L

    /** Godziny bez miejsc po przecinku, poza tym jedno miejsce (np. 36,5). */
    internal fun label(v: Float): String {
        val nearest = round(v)
        return if (abs(v - nearest) < 0.05f) nearest.toInt().toString()
        else String.format(Locale.getDefault(), "%.1f", v)
    }

    private fun segments(points: List<Point>): List<List<Point>> =
        ChartAxis.denseRuns(points.map { it.t }, DENSE_GAP_MS)
            .map { points.subList(it.first, it.last + 1) }

    private fun paint(color: Int, alpha: Int, width: Float, fill: Boolean = false) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.alpha = alpha
            strokeWidth = width
            style = if (fill) Paint.Style.FILL else Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    /** Delikatna linia przerywana przez lukę w danych; nic nie rysuje, jeśli luka jest za długa. */
    private fun drawBridges(
        canvas: Canvas,
        runs: List<List<Point>>,
        x: (Long) -> Float,
        y: (Float) -> Float,
        color: Int,
    ) {
        if (runs.size < 2) return
        val bridge = paint(color, 120, 2f).apply {
            pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
        }
        for (i in 1 until runs.size) {
            val a = runs[i - 1].last()
            val b = runs[i].first()
            if (!ChartAxis.bridgeWanted(b.t - a.t, DENSE_GAP_MS, BRIDGE_GAP_MS)) continue
            canvas.drawLine(x(a.t), y(a.v), x(b.t), y(b.v), bridge)
        }
    }

    /**
     * Pasmo min–max (delikatne) + cienka mediana. Gęste odcinki są ciągłe; przy rzadkich danych
     * linię zastępuje przerywana, a kropki pokazują, gdzie naprawdę stał pomiar.
     */
    private fun drawBand(canvas: Canvas, s: Strip, x: (Long) -> Float, y: (Float) -> Float, color: Int) {
        val bandPaint = paint(color, BAND_ALPHA, 0f, fill = true)
        val linePaint = paint(color, 255, 2.5f)
        val runs = segments(s.points)
        runs.forEach { run ->
            if (run.size < 2) return@forEach
            val band = Path()
            run.forEachIndexed { k, p -> if (k == 0) band.moveTo(x(p.t), y(p.hi ?: p.v)) else band.lineTo(x(p.t), y(p.hi ?: p.v)) }
            run.asReversed().forEach { p -> band.lineTo(x(p.t), y(p.lo ?: p.v)) }
            band.close()
            canvas.drawPath(band, bandPaint)

            val median = Path()
            run.forEachIndexed { k, p -> if (k == 0) median.moveTo(x(p.t), y(p.v)) else median.lineTo(x(p.t), y(p.v)) }
            canvas.drawPath(median, linePaint)
        }
        drawBridges(canvas, runs, x, y, color)

        // Kropki przy pojedynczych pomiarach i na krańcach każdej luki — tam dane są rzadkie.
        val dot = paint(color, 255, 0f, fill = true)
        runs.forEachIndexed { i, run ->
            if (run.size == 1) {
                canvas.drawCircle(x(run[0].t), y(run[0].v), 5f, dot)
            } else {
                if (i > 0) canvas.drawCircle(x(run.first().t), y(run.first().v), 5f, dot)
                if (i < runs.lastIndex) canvas.drawCircle(x(run.last().t), y(run.last().v), 5f, dot)
            }
        }
    }

    /**
     * Cienka linia łączy punkty (ciągłość trendu), kropki przypominają, że to pojedyncze pomiary.
     * Gdy punkty są rzadkie, linię zastępuje przerywana — tak samo jak w paśmie.
     */
    private fun drawDots(canvas: Canvas, s: Strip, x: (Long) -> Float, y: (Float) -> Float, color: Int) {
        val linkPaint = paint(color, 120, 2.5f)
        val dotPaint = paint(color, 255, 0f, fill = true)
        val runs = segments(s.points)
        runs.forEach { run ->
            if (run.size < 2) return@forEach
            val link = Path()
            run.forEachIndexed { k, p -> if (k == 0) link.moveTo(x(p.t), y(p.v)) else link.lineTo(x(p.t), y(p.v)) }
            canvas.drawPath(link, linkPaint)
        }
        drawBridges(canvas, runs, x, y, color)
        runs.forEach { run -> run.forEach { p -> canvas.drawCircle(x(p.t), y(p.v), 5f, dotPaint) } }
    }
}
