package io.github.ringlink.ble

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
        val worn: Boolean,
    )

    /** Tytuł i treść powiadomienia dla danej listy pierścieni. */
    fun of(rings: List<Ring>): Pair<String, String> {
        val unreachable = rings.filterNot { it.connected }
        val title = when {
            rings.isEmpty() -> "No ring configured"
            unreachable.isEmpty() -> "Rings connected"
            unreachable.size == rings.size -> "Ring unreachable"
            else -> "${unreachable.joinToString(", ") { it.shortName }} unreachable"
        }
        val detail = rings.joinToString(" · ") { ring ->
            val charge = ring.battery?.let { "$it%" }
            // Stan ładowania jest znany dopiero, gdy pierścień przyśle deskryptor, więc do
            // tego czasu lepiej nic nie twierdzić, niż pisać „na palcu" bez dowodu.
            val where = when {
                !ring.connected -> "offline"
                ring.onCharger -> "charging"
                ring.battery == null -> "connected"
                ring.worn -> "worn"
                else -> "off finger"
            }
            listOfNotNull(ring.shortName, charge, where).joinToString(" ")
        }
        return title to detail.ifEmpty { "Open RingLink to add a ring" }
    }

    private val Ring.shortName: String get() = name.substringAfterLast('-', name)
}
