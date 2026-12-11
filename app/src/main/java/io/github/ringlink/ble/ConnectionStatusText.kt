package io.github.ringlink.ble

import android.content.res.Resources
import io.github.ringlink.R

/**
 * Linia stanu pod listą pierścieni.
 *
 * Usługa ustawia ją nie tylko przy starcie, ale po każdej zmianie łącza. Wcześniej napis
 * „Łączę z pierścieniem…" powstawał raz w [RingService.onCreate] i zostawał na ekranie mimo
 * udanego połączenia, więc wyglądało to jak pierścień, który nigdy się nie łączy.
 */
object ConnectionStatusText {

    data class Words(val connected: String, val noRing: String) {
        companion object {
            fun from(res: Resources): Words = Words(
                connected = res.getString(R.string.service_connected),
                noRing = res.getString(R.string.service_no_ring),
            )
        }
    }

    fun of(connected: Boolean, hasRings: Boolean, words: Words): String = when {
        !hasRings -> words.noRing
        connected -> words.connected
        else -> words.noRing
    }
}
