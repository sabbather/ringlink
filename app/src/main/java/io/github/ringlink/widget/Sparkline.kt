package io.github.ringlink.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Wykres rysowany do bitmapy — RemoteViews nie ma widoku wykresu, launcher potrafi
 * tylko wyświetlić gotowy obrazek. Rysujemy więc osie, siatkę, etykiety i linię
 * sami, w wysokiej rozdzielczości, żeby po przeskalowaniu było ostro.
 *
 * Osie:
 *  - Y: min / środek / max z jednostką,
 *  - X: trzy znaczniki czasu (HH:mm) — początek, środek, koniec zakresu.
 */
object Sparkline {

    /** Rozdzielczość robocza; ImageView skaluje do rozmiaru widżetu. */
    private const val W = 880
    private const val H = 400

    private const val LEFT = 118f     // miejsce na etykiety osi Y
    private const val RIGHT = 18f
    private const val TOP = 26f
    private const val BOTTOM = 78f    // miejsce na etykiety osi X

    private data class Pt(val t: Long, val v: Float)

    fun render(
        points: List<Pair<Long, Float>>,
        color: Int,
        unit: String,
        decimals: Int = 0,
        title: String? = null,
        titleColor: Int = 0xFF1C1B1F.toInt(),
        maxGapMs: Long = 0L,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)
        if (points.size < 2) return bmp

        val values = points.map { Pt(it.first, it.second) }.sortedBy { it.t }
        val t0 = values.first().t
        val t1 = values.last().t.coerceAtLeast(t0 + 1)
        var min = values.minOf { it.v }
        var max = values.maxOf { it.v }
        if (max - min < 1f) { max += 0.5f; min -= 0.5f }
        // Nie schodzimy poniżej zera, gdy dane są nieujemne (stres 0–100, SpO₂).
        val pad = (max - min) * 0.08f
        min = if (min >= 0f) (min - pad).coerceAtLeast(0f) else min - pad
        max += pad
        val span = max - min

        // Tytuł w bitmapie zamiast osobnego TextView — oszczędza ~20 dp na każdym wykresie.
        val top = if (title == null) TOP else TOP + 46f
        if (title != null) {
            canvas.drawText(title, LEFT, 44f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = titleColor
                textSize = 34f
                isFakeBoldText = true
            })
        }

        fun x(t: Long) = LEFT + (W - LEFT - RIGHT) * ((t - t0).toFloat() / (t1 - t0).toFloat())
        fun y(v: Float) = top + (H - top - BOTTOM) * (1f - (v - min) / span)

        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = 0xFF9E9E9E.toInt()
            alpha = 60
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        val axisText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = 0xFF5F5C66.toInt()
            textSize = 28f
            textAlign = Paint.Align.RIGHT
        }
        val xText = Paint(axisText).apply { textAlign = Paint.Align.CENTER }

        // Siatka + etykiety Y (3 poziomy).
        listOf(max, (max + min) / 2f, min).forEach { v ->
            val yy = y(v)
            canvas.drawLine(LEFT, yy, W - RIGHT, yy, grid)
            canvas.drawText(format(v, decimals) + unit, LEFT - 12f, yy + 10f, axisText)
        }

        // Etykiety X (3 znaczniki czasu).
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        listOf(t0, (t0 + t1) / 2, t1).forEach { t ->
            val tx = x(t).coerceIn(LEFT + 46f, W - RIGHT - 46f)
            canvas.drawText(fmt.format(Date(t)), tx, H - 26f, xText)
        }
        canvas.drawLine(LEFT, H - BOTTOM + 6f, W - RIGHT, H - BOTTOM + 6f, grid)

        // Linia danych.
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            strokeWidth = 4.5f
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        // Przerwa w danych to przerwa na wykresie, nie prosta linia przez godziny.
        val path = Path()
        var started = false
        values.forEachIndexed { i, p ->
            val gap = if (i == 0) 0L else p.t - values[i - 1].t
            if (i == 0 || (maxGapMs > 0 && gap > maxGapMs)) {
                path.moveTo(x(p.t), y(p.v))
                started = true
            } else {
                path.lineTo(x(p.t), y(p.v))
            }
        }
        if (started) canvas.drawPath(path, line)

        // Wypełnienie pod linią — czytelność na małej powierzchni.
        val fill = Path(path).apply {
            lineTo(x(values.last().t), H - BOTTOM)
            lineTo(x(values.first().t), H - BOTTOM)
            close()
        }
        canvas.drawPath(fill, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            alpha = 36
            style = Paint.Style.FILL
        })

        return bmp
    }

    private fun format(v: Float, decimals: Int): String =
        if (decimals <= 0) v.toInt().toString() else String.format(Locale.US, "%.${decimals}f", v)

    /**
     * Wykres słupkowy z etykietami pod słupkami i skalą Y — dla czasu snu z 7 dni.
     * RemoteViews nie zna słupków, więc rysujemy je tutaj.
     */
    fun renderBars(
        labels: List<String>,
        values: List<Float>,
        color: Int,
        unit: String,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)
        if (values.isEmpty()) return bmp

        val maxV = (values.max() * 1.15f).coerceAtLeast(1f)

        fun y(v: Float) = TOP + (H - TOP - BOTTOM) * (1f - v / maxV)

        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = 0xFF9E9E9E.toInt()
            alpha = 60
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        val axisText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = 0xFF5F5C66.toInt()
            textSize = 28f
            textAlign = Paint.Align.RIGHT
        }
        val xText = Paint(axisText).apply { textAlign = Paint.Align.CENTER }

        // Skala Y: 0, połowa, maksimum.
        listOf(maxV, maxV / 2f, 0f).forEach { v ->
            val yy = y(v)
            canvas.drawLine(LEFT, yy, W - RIGHT, yy, grid)
            canvas.drawText(format(v, 0) + unit, LEFT - 12f, yy + 10f, axisText)
        }

        val area = W - LEFT - RIGHT
        val slot = area / values.size
        // Przy jednym–dwóch słupkach nie rozlewamy ich na całą szerokość.
        val barW = minOf(slot * 0.58f, area * 0.18f)
        val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        values.forEachIndexed { i, v ->
            val cx = LEFT + slot * (i + 0.5f)
            val top = y(v)
            canvas.drawRoundRect(
                cx - barW / 2, top, cx + barW / 2, H - BOTTOM,
                10f, 10f, bar,
            )
            // Wartość nad słupkiem, data pod osią.
            canvas.drawText(format(v, 0), cx, top - 10f, xText)
            labels.getOrNull(i)?.let {
                canvas.drawText(it, cx.coerceIn(LEFT + 40f, W - RIGHT - 40f), H - 26f, xText)
            }
        }
        canvas.drawLine(LEFT, H - BOTTOM + 6f, W - RIGHT, H - BOTTOM + 6f, grid)
        return bmp
    }

    /**
     * Kafelki snu: jeden na noc (data + godziny), kolor wg celu. Zajmuje mniej miejsca niż
     * wykres, a niesie to, co ważne: ile spałem, ile średnio i ile brakuje do celu.
     */
    fun renderSleepTiles(
        labels: List<String>,
        hours: List<Float>,
        targetHours: Float,
        title: String? = null,
        goodColor: Int,
        warnColor: Int,
        badColor: Int,
        textColor: Int,
        dimColor: Int,
        /** Kroki od północy; null = brak odczytu, kafel pokazuje „—”. */
        stepsToday: Int? = null,
        stepGoal: Int = 0,
        stepsTitle: String = "",
        stepColor: Int = 0xFF1E88E5.toInt(),
        stepMetColor: Int = 0xFF43A047.toInt(),
        /** Kafel obciążenia 7 dni: wartość, strzałka trendu i tytuł; null = brak kafla. */
        loadText: String? = null,
        loadArrow: String? = null,
        loadArrowColor: Int = 0,
        loadTitle: String = "",
        loadColor: Int = 0xFFAD1457.toInt(),
    ): Bitmap {
        val bmp = Bitmap.createBitmap(W, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)
        // Bez nocy, kroków i obciążenia nie ma czego rysować; sam kafel kroków ma sens.
        if (hours.isEmpty() && stepsToday == null && loadText == null) return bmp

        // Kafel kroków jest zawsze, obciążenie dochodzi jako ostatnie, gdy jest co pokazać.
        val n = hours.size + 1 + if (loadText != null) 1 else 0
        val gap = 10f
        if (title != null) {
            canvas.drawText(title, 18f, 40f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = textColor
                textSize = 34f
                isFakeBoldText = true
            })
        }
        val pad = 18f
        val usable = W - 2 * pad
        val tileW = minOf((usable - gap * (n - 1)) / n, usable / 4f)
        val tileH = 150f
        val top = if (title == null) 20f else 58f

        val dayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 26f
            textAlign = Paint.Align.CENTER
            color = dimColor
        }
        val hourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 52f
            textAlign = Paint.Align.CENTER
            this.color = textColor
            isFakeBoldText = true
        }
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        hours.forEachIndexed { i, h ->
            val x = pad + i * (tileW + gap)
            bg.color = when {
                h >= targetHours - 0.5f -> goodColor
                h >= targetHours - 1.5f -> warnColor
                else -> badColor
            }
            bg.alpha = 45
            canvas.drawRoundRect(x, top, x + tileW, top + tileH, 18f, 18f, bg)

            canvas.drawText(labels.getOrNull(i) ?: "", x + tileW / 2, top + 38f, dayPaint)
            canvas.drawText(
                // Separator dziesiętny jak w języku telefonu (2,5 albo 2.5).
                String.format(Locale.getDefault(), "%.1f", h),
                x + tileW / 2, top + 112f, hourPaint,
            )
        }

        // Kroki: liczba, a pod nią cienki pasek celu. Kolor paska zmienia się po jego
        // osiągnięciu; tło pozostaje spokojne, żeby kafel nie krzyczał rano.
        val x = pad + hours.size * (tileW + gap)
        bg.color = if (stepsToday == null) dimColor else stepColor
        bg.alpha = if (stepsToday == null) 30 else 45
        canvas.drawRoundRect(x, top, x + tileW, top + tileH, 18f, 18f, bg)

        // Etykieta kroków jest dłuższa niż data nocy, więc dostaje trochę mniejszy stopień.
        canvas.drawText(
            stepsTitle, x + tileW / 2, top + 38f,
            Paint(dayPaint).apply { textSize = 22f },
        )

        val stepsText = stepsToday?.let { String.format(Locale.getDefault(), "%,d", it) } ?: "—"
        val stepsPaint = Paint(hourPaint).apply { textSize = 46f }
        // Liczba nie może wyjść z kafla; przy rzadkich, bardzo wysokich licznikach zmniejszamy.
        while (stepsPaint.measureText(stepsText) > tileW - 16f && stepsPaint.textSize > 26f) {
            stepsPaint.textSize -= 2f
        }
        canvas.drawText(stepsText, x + tileW / 2, top + 106f, stepsPaint)

        if (stepsToday != null && stepGoal > 0) {
            val left = x + 12f
            val right = x + tileW - 12f
            val barTop = top + tileH - 18f
            val barH = 7f
            val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = dimColor
                alpha = 40
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(left, barTop, right, barTop + barH, barH / 2, barH / 2, track)
            val fraction = (stepsToday.toFloat() / stepGoal).coerceIn(0f, 1f)
            if (fraction > 0f) {
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (stepsToday >= stepGoal) stepMetColor else stepColor
                    style = Paint.Style.FILL
                }
                canvas.drawRoundRect(
                    left, barTop, left + (right - left) * fraction, barTop + barH,
                    barH / 2, barH / 2, fill,
                )
            }
        }
        // Obciążenie 7 dni: mediana względem własnej normy (1,00×). Strzałka pokazuje zmianę
        // wobec poprzedniego tygodnia; bez drugiego tygodnia jej nie ma.
        if (loadText != null) {
            val loadX = pad + (hours.size + 1) * (tileW + gap)
            bg.color = loadColor
            bg.alpha = 45
            canvas.drawRoundRect(loadX, top, loadX + tileW, top + tileH, 18f, 18f, bg)
            canvas.drawText(
                loadTitle, loadX + tileW / 2, top + 38f,
                Paint(dayPaint).apply { textSize = 22f },
            )

            val value = Paint(hourPaint).apply { textSize = 42f }
            while (value.measureText(loadText) > tileW - 34f && value.textSize > 24f) {
                value.textSize -= 2f
            }
            val arrow = loadArrow ?: ""
            val arrowPaint = Paint(value).apply {
                color = loadArrowColor
                textSize = value.textSize * 0.9f
            }
            val arrowW = if (arrow.isEmpty()) 0f else arrowPaint.measureText(arrow) + 6f
            val start = loadX + tileW / 2 - (value.measureText(loadText) + arrowW) / 2
            canvas.drawText(loadText, start, top + 106f, value)
            if (arrow.isNotEmpty()) {
                canvas.drawText(arrow, start + value.measureText(loadText) + 6f, top + 106f, arrowPaint)
            }
        }
        return bmp
    }

    /**
     * Kafel obciążenia na całą szerokość: mediana 7 dni, strzałka trendu i siedem mini-słupków
     * dni. Dzień bez odczytów zostaje pusty — nie jest zerem, tak samo jak na wykresie.
     */
    fun renderLoadTile(
        title: String,
        value: String,
        arrow: String?,
        arrowColor: Int,
        days: List<Float?>,
        color: Int,
        textColor: Int,
        dimColor: Int,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(W, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)

        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            alpha = 45
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(18f, 20f, W - 18f, 220f, 18f, 18f, bg)

        canvas.drawText(
            title, 40f, 56f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = dimColor
                textSize = 24f
                isFakeBoldText = true
            },
        )

        val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = textColor
            textSize = 58f
            isFakeBoldText = true
        }
        canvas.drawText(value, 40f, 150f, valuePaint)
        if (!arrow.isNullOrEmpty()) {
            canvas.drawText(
                arrow,
                40f + valuePaint.measureText(value) + 10f, 150f,
                Paint(valuePaint).apply {
                    this.color = arrowColor
                    textSize = 42f
                },
            )
        }

        if (days.isNotEmpty()) {
            val left = 380f
            val right = W - 50f
            val top = 72f
            val bottom = 186f
            val slot = (right - left) / days.size
            val barW = slot * 0.55f
            val hi = maxOf(1.5f, (days.filterNotNull().maxOrNull() ?: 1f) * 1.1f)
            fun y(v: Float) = bottom - (bottom - top) * ((v / hi).coerceIn(0f, 1f))

            // Norma 1,00× jako cienka linia przerywana — tło dla słupków.
            val norm = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = dimColor
                strokeWidth = 2f
                style = Paint.Style.STROKE
                pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
            }
            canvas.drawLine(left, y(1f), right, y(1f), norm)

            val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.FILL
            }
            val missing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = dimColor
                alpha = 90
                style = Paint.Style.FILL
            }
            days.forEachIndexed { i, day ->
                val cx = left + slot * i + slot / 2
                if (day == null) {
                    canvas.drawRect(cx - 1.5f, bottom - 6f, cx + 1.5f, bottom, missing)
                } else {
                    canvas.drawRoundRect(cx - barW / 2, y(day), cx + barW / 2, bottom, 5f, 5f, bar)
                }
            }
        }
        return bmp
    }
}
