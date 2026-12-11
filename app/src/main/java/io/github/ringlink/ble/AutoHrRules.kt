package io.github.ringlink.ble

/**
 * Kiedy pierścień nadaje się do pomiaru tętna w tle.
 *
 * Założenie ocenia [io.github.ringlink.data.WearRules] (temperatura, ruch i otoczenie), a nie
 * sam próg 30 °C. Ten próg dotyczy zapisu temperatury skóry, nie palca: chłodna dłoń nadal
 * mierzy — pierścień na palcu raportował 25,4 °C i dawał 70 bpm. Wcześniej auto-pomiar nigdy
 * nie startował właśnie z tego powodu.
 */
object AutoHrRules {

    fun eligible(connected: Boolean, onCharger: Boolean, worn: Boolean): Boolean =
        connected && !onCharger && worn
}
