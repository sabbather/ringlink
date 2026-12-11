package io.github.ringlink.ble

import android.content.res.Resources
import io.github.ringlink.R
import io.github.ringlink.data.WearState

/**
 * Tekst stałego powiadomienia usługi — czysta logika, do testów na JVM.
 *
 * Powiadomienie jest i tak wymagane dla usługi na pierwszym planie, więc pełni rolę
 * wyświetlacza stanu. System dostaje je ponownie tylko wtedy, gdy ten tekst się zmienia.
 */
object ServiceNoticeText {

    /** To, co powiadomienie mówi o jednym pierścieniu — bez wszystkiego, czego nie mówi. */
    data class Ring(
        val name: String,
        val connected: Boolean,
        val battery: Int?,
        val onCharger: Boolean,
        /** Gdzie pierścień jest według dowodów; [WearState.UNKNOWN] nie twierdzi nic. */
        val wear: WearState,
    )

    /** Napisy powiadomienia w języku telefonu — czytane z zasobów, żeby logikę dało się testować. */
    data class Words(
        val noRings: String,
        val allConnected: String,
        val ringUnreachable: String,
        val unreachable: String,
        val offline: String,
        val charging: String,
        val connected: String,
        val worn: String,
        val offFinger: String,
        val openApp: String,
    ) {
        companion object {
            fun from(res: Resources): Words = Words(
                noRings = res.getString(R.string.notice_no_rings),
                allConnected = res.getString(R.string.notice_all_connected),
                ringUnreachable = res.getString(R.string.notice_ring_unreachable),
                unreachable = res.getString(R.string.notice_unreachable),
                offline = res.getString(R.string.notice_offline),
                charging = res.getString(R.string.notice_charging),
                connected = res.getString(R.string.notice_connected),
                worn = res.getString(R.string.notice_worn),
                offFinger = res.getString(R.string.notice_off_finger),
                openApp = res.getString(R.string.notice_open_app),
            )
        }
    }

    /** Tytuł i treść powiadomienia dla danej listy pierścieni. */
    fun of(rings: List<Ring>, words: Words): Pair<String, String> {
        val unreachable = rings.filterNot { it.connected }
        val title = when {
            rings.isEmpty() -> words.noRings
            unreachable.isEmpty() -> words.allConnected
            unreachable.size == rings.size -> words.ringUnreachable
            else -> String.format(words.unreachable, unreachable.joinToString(", ") { it.shortName })
        }
        val detail = rings.joinToString(" · ") { ring ->
            val charge = ring.battery?.let { "$it%" }
            // Stan ładowania jest znany dopiero, gdy pierścień przyśle deskryptor, więc do
            // tego czasu lepiej nic nie twierdzić, niż pisać „na palcu" bez dowodu. Tak samo
            // brak dowodu w żadną stronę to nie „zdjęty": chłodna, nieruchoma dłoń czyta się
            // jak pierścień na biurku.
            val where = when {
                !ring.connected -> words.offline
                ring.onCharger -> words.charging
                ring.battery == null -> words.connected
                ring.wear == WearState.WORN -> words.worn
                ring.wear == WearState.OFF -> words.offFinger
                else -> words.connected
            }
            listOfNotNull(ring.shortName, charge, where).joinToString(" ")
        }
        return title to detail.ifEmpty { words.openApp }
    }

    private val Ring.shortName: String get() = name.substringAfterLast('-', name)
}
