package io.github.ringlink.ble

/**
 * Kiedy pierścień nadaje się do pomiaru tętna w tle.
 *
 * Etykieta „worn" nie jest warunkiem. Jest zgadywana z temperatury i po kwadransie ciszy na
 * chłodnej dłoni gaśnie — właśnie wtedy pomiar jest potrzebny: udany odczyt potwierdza palec
 * i przywraca etykietę, a nieudany kończy się pauzą, więc pierścień na biurku nie zajmuje
 * łącza co dwie minuty.
 */
object AutoHrRules {

    fun eligible(connected: Boolean, onCharger: Boolean): Boolean = connected && !onCharger

    /** Pierścień, który wygląda na założony, ma pierwszeństwo; inaczej pierwszy kandydat. */
    fun <T> preferred(candidates: List<T>, worn: (T) -> Boolean): T? =
        candidates.firstOrNull(worn) ?: candidates.firstOrNull()
}
