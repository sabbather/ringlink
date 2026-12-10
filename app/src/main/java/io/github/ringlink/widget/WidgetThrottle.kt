package io.github.ringlink.widget

/**
 * Jak często widżet może się przerysować — czysta logika, do testów na JVM.
 *
 * Zmiany przychodzą seriami: w trybie live próbka tętna co ~2 s, poza tym deskryptor
 * co 30–60 s. Każde rysowanie to kilka odczytów z bazy, bitmapy i wymiana z launcherem.
 */
object WidgetThrottle {

    /** Najkrótsza przerwa między rysowaniami. Najświeższy stan trafia na ekran przy następnym. */
    const val MIN_GAP_MS = 5_000L

    /** Zgaszony ekran: widżetu nikt nie widzi, więc wraca po dłuższej chwili. */
    const val SCREEN_OFF_RETRY_MS = 5 * 60_000L

    /** Ile jeszcze czekać przed rysowaniem; 0, gdy można rysować od razu. */
    fun waitBeforeRedraw(lastDrawnAt: Long?, now: Long): Long =
        if (lastDrawnAt == null) 0L else (lastDrawnAt + MIN_GAP_MS - now).coerceAtLeast(0L)
}
