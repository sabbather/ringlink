package io.github.ringlink.widget

/**
 * Ile miejsca zostaje na wykres po odjęciu linii pierścieni i kafli.
 *
 * Reguła jest wspólna dla rysowania i testów: drugi rząd kafli wchodzi tylko wtedy, gdy po
 * jego odjęciu zostaje jeszcze dość wysokości na trzy paski. Na niskim widżecie obciążenie
 * wraca do pierwszego rzędu, zamiast ściskać wykres do zera.
 */
object WidgetSpace {
    /** Wysokość jednego rzędu kafli w dp — tyle ma `chart_sleep` i `chart_tiles2`. */
    const val TILE_ROW_DP = 88

    /** Poniżej tylu dp wykresu nie ma sensu pokazywać (3 paski po ~85 dp). */
    const val MIN_CHARTS_DP = 260

    fun availableDp(maxHeightDp: Int, rows: Int, tileRows: Int): Int =
        (if (maxHeightDp > 0) maxHeightDp else 720) -
            (36 + 40 * rows.coerceAtLeast(1)) - TILE_ROW_DP * tileRows - 12 - 24

    fun twoTileRows(maxHeightDp: Int, rows: Int, hasTiles: Boolean): Boolean =
        hasTiles && availableDp(maxHeightDp, rows, tileRows = 2) >= MIN_CHARTS_DP
}
