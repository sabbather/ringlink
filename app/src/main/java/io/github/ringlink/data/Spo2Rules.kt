package io.github.ringlink.data

/**
 * Które odczyty SpO₂ są warte pokazania.
 *
 * Pierścień raportuje SpO₂ także wtedy, gdy dłoń się rusza albo czujnik ma słaby kontakt —
 * w danych z 12.12 dawało to 87% przy confidence 2 i ruchu 175 oraz 86% przy confidence 1
 * i ruchu 264, obok stabilnych 95–97% w bezruchu. Taki dołek nie jest saturacją, więc
 * wymagamy dobrej pewności i epoki przy dnie ruchu.
 */
object Spo2Rules {
    /** Poniżej tego firmware sam wątpi w pomiar (skala w danych: 0–10). */
    const val MIN_CONFIDENCE = 3

    fun usable(confidence: Int, motion: Int, stillMax: Int): Boolean =
        confidence >= MIN_CONFIDENCE && motion <= stillMax
}
