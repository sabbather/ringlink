package io.github.ringlink.ble

import io.github.ringlink.L

/**
 * Nasłuch **wszystkich** ramek z pierścienia (tylko odbiór), włączany na chwilę.
 *
 * Służy do jednego pytania: czy pierścień wysyła cokolwiek, gdy się w niego stuka?
 * Jeśli tak, dostaniemy powtarzalny opcode i będzie można pomyśleć o gestach.
 * Nic nie wysyła — nie dotyka zakazanej ścieżki „ślepych opcodów" (R02).
 */
object FrameSniffer {

    @Volatile private var untilMs = 0L
    @Volatile private var hrQuietUntilMs = 0L

    /** Wstrzymanie auto-pomiaru (czysty test nasłuchu: bez ramek 0x15). */
    val hrSuppressed: Boolean
        get() = System.currentTimeMillis() < hrQuietUntilMs

    fun suppressHeartRate(minutes: Int) {
        hrQuietUntilMs = System.currentTimeMillis() + minutes * 60_000L
        L.i("sniff: auto-pomiar wstrzymany na $minutes min")
    }

    val active: Boolean
        get() = System.currentTimeMillis() < untilMs

    fun start(minutes: Int = 10) {
        untilMs = System.currentTimeMillis() + minutes * 60_000L
        L.i("sniff: nasłuch ramek włączony na $minutes min")
    }

    fun stop() {
        untilMs = 0L
        L.i("sniff: nasłuch wyłączony")
    }

    fun log(frame: ByteArray) {
        if (!active || frame.isEmpty()) return
        L.i("sniff: ${frame.size}B " + frame.joinToString(" ") { "%02x".format(it) })
    }
}
