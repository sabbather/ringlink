package io.github.ringlink.widget

import android.content.res.Resources
import io.github.ringlink.R

/** What the widget knows about one ring, gathered from the service and the database. */
data class RingTile(
    val name: String,
    val battery: Int?,
    /** Whether the link is up. Without the service running there is no link at all. */
    val connected: Boolean,
    val charging: Boolean,
    /**
     * Whether wear is actually known. A cool, still finger reads like a ring on the desk, so an
     * unsure reading — and the time before the first one — says nothing about the finger.
     */
    val wearKnown: Boolean,
    val worn: Boolean,
    /** When the ring's latest reading was taken. */
    val lastSeenAt: Long?,
    /** Whether the ring sits in its case now, by its latest reading. */
    val docked: Boolean,
    /** The case's charge: live while the ring sits in it, else as last seen. */
    val casePercent: Int?,
    val casePlugged: Boolean,
    /** When the case was last seen, through a ring docked in it. */
    val caseSeenAt: Long?,
    /** Latest heart rate and when it was taken — live measure if fresh, else latest epoch. */
    val hr: Int? = null,
    val hrAt: Long? = null,
)

/**
 * The widget's words, in the language of the phone.
 *
 * Kept apart from [RingTileText] so the text logic can be tested without Android: a test passes
 * its own words, the widget passes these read from resources.
 */
data class RingTileWords(
    val noContact: String,
    val noReading: String,
    val charged: String,
    val charging: String,
    val connected: String,
    val worn: String,
    val offFinger: String,
    val chargingCase: String,
    val casePlugged: String,
    val caseWas: String,
    val hrWithAge: String,
    val agoNow: String,
    val agoMinutes: String,
    val agoHours: String,
    val agoDays: String,
) {
    companion object {
        fun from(res: Resources): RingTileWords = RingTileWords(
            noContact = res.getString(R.string.tile_no_contact),
            noReading = res.getString(R.string.tile_no_reading),
            charged = res.getString(R.string.tile_charged),
            charging = res.getString(R.string.tile_charging),
            connected = res.getString(R.string.tile_connected),
            worn = res.getString(R.string.tile_worn),
            offFinger = res.getString(R.string.tile_off_finger),
            chargingCase = res.getString(R.string.tile_case),
            casePlugged = res.getString(R.string.tile_case_plugged),
            caseWas = res.getString(R.string.tile_case_was),
            hrWithAge = res.getString(R.string.tile_hr_age),
            agoNow = res.getString(R.string.ago_now),
            agoMinutes = res.getString(R.string.ago_minutes),
            agoHours = res.getString(R.string.ago_hours),
            agoDays = res.getString(R.string.ago_days),
        )
    }
}

enum class BatteryTone { NORMAL, LOW, CHARGING, UNKNOWN }

/**
 * The widget's words for a ring, kept apart from the drawing so they can be tested.
 *
 * Everything the widget shows can be old: the ring talks only while connected, and the case only
 * through a ring docked in it. So nothing stale is shown as current — a ring not heard for a while
 * says so, with when it was, and its last charge stands as the last known one.
 */
object RingTileText {

    /** A ring this long without a reading is not described as it was. */
    const val STALE_MS = 10 * 60_000L

    /** The soonest a silent ring's "… ago" is redrawn: the launcher is not woken every minute. */
    const val AGO_STEP_MS = 5 * 60_000L

    fun heard(t: RingTile, now: Long): Boolean =
        t.connected && t.lastSeenAt != null && now - t.lastSeenAt <= STALE_MS

    fun battery(t: RingTile): String = t.battery?.let { "$it%" } ?: "—"

    fun status(t: RingTile, now: Long, words: RingTileWords): String = when {
        !heard(t, now) -> t.lastSeenAt?.let { String.format(words.noContact, ago(it, now, words)) } ?: words.noReading
        t.charging && (t.battery ?: 0) >= 100 -> words.charged
        t.charging -> words.charging
        // Połączony, ale jeszcze nic nie wiadomo o noszeniu — nie zgadujemy „zdjęty".
        !t.wearKnown -> words.connected
        t.worn -> words.worn
        else -> words.offFinger
    }

    /** The case is live only while its ring is heard sitting in it; otherwise it is a memory. */
    fun case(t: RingTile, now: Long, words: RingTileWords): String? {
        val percent = t.casePercent ?: return null
        val seen = t.caseSeenAt ?: return null
        return if (heard(t, now) && t.docked) {
            val text = String.format(words.chargingCase, percent)
            if (t.casePlugged) text + words.casePlugged else text
        } else {
            String.format(words.caseWas, percent, ago(seen, now, words))
        }
    }

    /**
     * The newest of the readings the widget has: live, stored live, and the ring's epochs.
     * A stale live value must not hide a newer epoch after a sync.
     */
    fun newestHr(candidates: List<Pair<Int, Long>?>): Pair<Int, Long>? =
        candidates.filterNotNull().maxByOrNull { it.second }

    /**
     * Everything one tile shows, in one string. Used as the widget's redraw key: if this does not
     * change, drawing the same picture again would only wake the launcher. The heart rate is part
     * of it — without it, "7 min temu" froze while the number kept ageing.
     */
    fun signature(t: RingTile, lowPercent: Int, now: Long, words: RingTileWords): String =
        listOf(
            t.name,
            battery(t),
            status(t, now, words),
            hr(t, now, words) ?: "",
            case(t, now, words) ?: "",
            tone(t, lowPercent, now).name,
        ).joinToString("|")

    /** Latest heart rate, with how fresh it is; null when there is none. */
    fun hr(t: RingTile, now: Long, words: RingTileWords): String? {
        val value = t.hr ?: return null
        val at = t.hrAt ?: return "$value bpm"
        return String.format(words.hrWithAge, value, ago(at, now, words))
    }

    fun tone(t: RingTile, lowPercent: Int, now: Long): BatteryTone {
        val battery = t.battery ?: return BatteryTone.UNKNOWN
        return when {
            !heard(t, now) -> if (battery <= lowPercent) BatteryTone.LOW else BatteryTone.UNKNOWN
            t.charging -> BatteryTone.CHARGING
            battery <= lowPercent -> BatteryTone.LOW
            else -> BatteryTone.NORMAL
        }
    }

    /**
     * When the words drawn now next change with nothing else happening: a heard ring going quiet,
     * a silent one's "… ago" moving on, or the heart rate's age ticking over.
     */
    fun nextChange(tiles: List<RingTile>, now: Long): Long? = tiles.flatMap { t ->
        buildList {
            val seen = t.lastSeenAt
            if (seen != null) {
                if (heard(t, now)) add(seen + STALE_MS + 1_000) else add(maxOf(agoChanges(seen, now), now + AGO_STEP_MS))
            }
            // Wiek tętna („N min temu") rusza się co 5 min jak pozostałe podpisy czasu:
            // przerysowywanie co minutę kosztowałoby binder i launcher, a nie zmienia obrazu.
            val hr = t.hrAt
            if (hr != null) add(maxOf(agoChanges(hr, now), now + AGO_STEP_MS))
            val caseSeen = t.caseSeenAt
            if (caseSeen != null && t.casePercent != null && !(heard(t, now) && t.docked)) {
                add(maxOf(agoChanges(caseSeen, now), now + AGO_STEP_MS))
            }
        }
    }.minOrNull()

    fun ago(at: Long, now: Long, words: RingTileWords): String {
        val minutes = (now - at) / 60_000
        return when {
            minutes < 1 -> words.agoNow
            minutes < 60 -> String.format(words.agoMinutes, minutes)
            minutes < 48 * 60 -> String.format(words.agoHours, minutes / 60)
            else -> String.format(words.agoDays, minutes / (24 * 60))
        }
    }

    /** When [ago] for [at] next reads differently. */
    private fun agoChanges(at: Long, now: Long): Long {
        val minutes = (now - at) / 60_000
        val unit = when {
            minutes < 60 -> 60_000L
            minutes < 48 * 60 -> 3_600_000L
            else -> 86_400_000L
        }
        return at + ((now - at) / unit + 1) * unit
    }
}
