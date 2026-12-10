package io.github.ringlink.data

/**
 * Godziny ciszy — czysta logika bez Androida, wspólna dla wszystkiego, co ma nie dotykać
 * pierścienia w nocy.
 *
 * Okno liczy się w godzinach doby i może przechodzić przez północ (22–7): od `from` włącznie
 * do `to` wyłącznie.
 */
object QuietHours {

    fun isQuiet(hour: Int, from: Int, to: Int): Boolean {
        val h = ((hour % 24) + 24) % 24
        return if (from <= to) h in from until to else h >= from || h < to
    }
}
