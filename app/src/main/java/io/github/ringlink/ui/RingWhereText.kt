package io.github.ringlink.ui

import io.github.ringlink.data.WearState

/**
 * Słowo o tym, gdzie jest pierścień — w wierszu listy, w powiadomieniu, na widżecie.
 *
 * Brak dowodu w żadną stronę to nie „zdjęty": pierścień na chłodnym, nieruchomym palcu czyta
 * się dokładnie jak pierścień leżący na biurku. Wtedy uczciwa odpowiedź brzmi tylko „połączony",
 * a nie twierdzenie, że pierścień zdjęto — tak właśnie wyglądało to na telefonie.
 */
object RingWhereText {

    /** Napisy w języku telefonu, żeby logikę dało się sprawdzić bez Androida. */
    data class Words(
        val noConnection: String,
        val charging: String,
        val connected: String,
        val worn: String,
        val offFinger: String,
    )

    fun of(connected: Boolean, onCharger: Boolean, wear: WearState, words: Words): String = when {
        !connected -> words.noConnection
        onCharger -> words.charging
        wear == WearState.WORN -> words.worn
        wear == WearState.OFF -> words.offFinger
        else -> words.connected
    }
}
