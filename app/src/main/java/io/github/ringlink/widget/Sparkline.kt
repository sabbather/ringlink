package io.github.ringlink.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path

/**
 * Rysuje sparkline do bitmapy, bo RemoteViews nie umie rysować — widżet może tylko
 * wstawić gotowy obrazek. Rysujemy po stronie apki i podajemy bitmapę.
 */
object Sparkline {

    private const val WIDTH = 420
    private const val HEIGHT = 130
    private const val PADDING = 6f

    fun render(
        values: List<Float>,
        color: Int,
        fillAlpha: Int = 40,
        baseline: Float? = null,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)
        if (values.size < 2) return bmp

        val min = values.min()
        val max = values.max()
        val span = (max - min).takeIf { it > 0.5f } ?: 1f
        val usableH = HEIGHT - 2 * PADDING

        fun x(i: Int) = PADDING + (WIDTH - 2 * PADDING) * i / (values.size - 1).toFloat()
        fun y(v: Float) = PADDING + usableH * (1f - (v - min) / span)

        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            strokeWidth = 4f
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val path = Path()
        values.forEachIndexed { i, v ->
            if (i == 0) path.moveTo(x(i), y(v)) else path.lineTo(x(i), y(v))
        }
        canvas.drawPath(path, line)

        // Delikatne wypełnienie pod linią — czytelniejsze na małej powierzchni.
        val fill = Path(path).apply {
            lineTo(x(values.size - 1), HEIGHT - PADDING)
            lineTo(x(0), HEIGHT - PADDING)
            close()
        }
        canvas.drawPath(fill, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            alpha = fillAlpha
            style = Paint.Style.FILL
        })

        baseline?.let { b ->
            canvas.drawLine(
                PADDING, y(b), WIDTH - PADDING, y(b),
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = color
                    alpha = 70
                    strokeWidth = 2f
                    style = Paint.Style.STROKE
                },
            )
        }
        return bmp
    }
}
