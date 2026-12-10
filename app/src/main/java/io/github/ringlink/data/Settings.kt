package io.github.ringlink.data

import android.content.Context
import androidx.core.content.edit

/** Plain app settings. Nothing here is secret; the ring address is a local BLE MAC. */
class Settings(context: Context) {

    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * Every ring the user owns.
     *
     * More than one is a deliberate use case: keep a spare on the charger, swap when the worn one
     * runs low, and never lose coverage. All of them are connected simultaneously — Android is happy
     * to hold several GATT links — so notifications reach whichever ring is actually on a finger.
     */
    var rings: List<Ring>
        get() {
            val stored = Ring.listFromJson(prefs.getString(KEY_RINGS, null))
            if (stored.isNotEmpty()) return stored
            // Migrate the single-ring setting written by earlier versions.
            val legacy = prefs.getString(KEY_ADDRESS, null) ?: return emptyList()
            return listOf(Ring(legacy, prefs.getString(KEY_NAME, null) ?: legacy))
        }
        set(v) = prefs.edit { putString(KEY_RINGS, Ring.listToJson(v)) }

    fun addRing(ring: Ring) {
        if (rings.none { it.address.equals(ring.address, ignoreCase = true) }) rings = rings + ring
    }

    fun removeRing(address: String) {
        rings = rings.filterNot { it.address.equals(address, ignoreCase = true) }
    }

    /** The first configured ring, used for one-off actions and for migrating old rows. */
    val primaryAddress: String? get() = rings.firstOrNull()?.address

    var epochAnchor: Long
        get() = prefs.getLong(KEY_EPOCH, io.github.ringlink.protocol.RingClock.DEFAULT_EPOCH)
        set(v) = prefs.edit { putLong(KEY_EPOCH, v) }

    var epochCalibrated: Boolean
        get() = prefs.getBoolean(KEY_EPOCH_DONE, false)
        set(v) = prefs.edit { putBoolean(KEY_EPOCH_DONE, v) }

    var lastSyncAt: Long
        get() = prefs.getLong(KEY_LAST_SYNC, 0)
        set(v) = prefs.edit { putLong(KEY_LAST_SYNC, v) }

    var buzzOnNotifications: Boolean
        get() = prefs.getBoolean(KEY_BUZZ_NOTIF, true)
        set(v) = prefs.edit { putBoolean(KEY_BUZZ_NOTIF, v) }

    var buzzOnCalls: Boolean
        get() = prefs.getBoolean(KEY_BUZZ_CALLS, true)
        set(v) = prefs.edit { putBoolean(KEY_BUZZ_CALLS, v) }

    /**
     * Whether to estimate sleep from movement and heart rate.
     *
     * The ring does not report sleep, so this is inference rather than measurement — worth having,
     * worth being able to turn off, and worth labelling as an estimate wherever it appears.
     */
    var estimateSleep: Boolean
        get() = prefs.getBoolean(KEY_SLEEP, true)
        set(v) = prefs.edit { putBoolean(KEY_SLEEP, v) }

    /** Daily step goal, the one number a ring app is expected to show progress against. */
    var stepGoal: Int
        get() = prefs.getInt(KEY_STEP_GOAL, 10_000)
        set(v) = prefs.edit { putInt(KEY_STEP_GOAL, v.coerceIn(1_000, 100_000)) }

    /** Warn once per discharge when a ring gets low, so it is charged before it stops recording. */
    var lowBatteryPercent: Int
        get() = prefs.getInt(KEY_LOW_BATTERY, 15)
        set(v) = prefs.edit { putInt(KEY_LOW_BATTERY, v.coerceIn(0, 50)) }

    fun lowBatteryWarned(ringId: String): Boolean = prefs.getBoolean(KEY_WARNED + ringId, false)
    fun setLowBatteryWarned(ringId: String, warned: Boolean) =
        prefs.edit { putBoolean(KEY_WARNED + ringId, warned) }

    /** Set once the old batch-id skin-temperature records have been replaced by hourly ones. */
    var temperatureHourlyMigrated: Boolean
        get() = prefs.getBoolean(KEY_TEMP_HOURLY, false)
        set(v) = prefs.edit { putBoolean(KEY_TEMP_HOURLY, v) }

    /**
     * Set by the database upgrade that moved steps onto phone-clock quarters, and cleared once
     * Health Connect's steps have been rewritten that way. Only an upgrade sets it: on a fresh
     * install there is nothing of ours in Health Connect to rewrite, and much that could be lost.
     */
    var stepsPhoneClockPending: Boolean
        get() = prefs.getBoolean(KEY_STEPS_PENDING, false)
        set(v) = prefs.edit { putBoolean(KEY_STEPS_PENDING, v) }

    /**
     * Stored quarters are current when the generation they were built for is the latest one.
     * Generations rather than a flag, so readings restored while a rebuild is running — after it
     * has passed their weeks — ask for another rebuild instead of being marked done by it.
     */
    val stepQuartersGeneration: Long get() = prefs.getLong(KEY_STEP_QUARTERS_GEN, 1)
    var stepQuartersBuiltGeneration: Long
        get() = prefs.getLong(KEY_STEP_QUARTERS_BUILT, 0)
        set(v) = prefs.edit { putLong(KEY_STEP_QUARTERS_BUILT, v) }

    fun invalidateStepQuarters() = prefs.edit { putLong(KEY_STEP_QUARTERS_GEN, stepQuartersGeneration + 1) }

    /**
     * Hours a ring must be heard on a day for that day to count in averages.
     *
     * Steps only arrive while the phone is near a worn ring, so a day heard for three hours is not
     * a quiet day; averaged in, it drags every average down. 13 h is where activity research finds
     * a day's count within 8% of the real one.
     */
    var fullDayHours: Int
        get() = prefs.getInt(KEY_FULL_DAY_HOURS, 13)
        set(v) = prefs.edit { putInt(KEY_FULL_DAY_HOURS, v.coerceIn(1, 24)) }

    /**
     * The oldest epoch counter a sync stored for a ring whose quarters have not yet been judged by
     * its pulse. Kept here rather than in memory, so a sync cut short still has them re-derived by
     * the next one; a counter rather than a time, so a corrected clock anchor applies to it.
     */
    fun pendingRederive(ringId: String): Long? =
        prefs.getLong(KEY_REDERIVE + ringId, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }

    fun notePulseEpochs(ringId: String, oldestCounter: Long) {
        val current = pendingRederive(ringId)
        if (current == null || oldestCounter < current) prefs.edit { putLong(KEY_REDERIVE + ringId, oldestCounter) }
    }

    fun clearRederive(ringId: String, upTo: Long) {
        // Only if nothing older arrived meanwhile.
        if (pendingRederive(ringId)?.let { it >= upTo } == true) prefs.edit { remove(KEY_REDERIVE + ringId) }
    }

    /** The WearRules.VERSION that stored step quarters have been asked to be judged by. */
    var wearRulesVersion: Int
        get() = prefs.getInt(KEY_WEAR_RULES, 0)
        set(v) = prefs.edit { putInt(KEY_WEAR_RULES, v) }

    /** Take the outdoor temperature from a weather app's broadcast; RingLink itself stays offline. */
    var weatherEnabled: Boolean
        get() = prefs.getBoolean(KEY_WEATHER, false)
        set(v) = prefs.edit { putBoolean(KEY_WEATHER, v) }

    /** Where the last report was for, as the weather app named it. */
    var weatherLocation: String?
        get() = prefs.getString(KEY_WEATHER_LOCATION, null)
        set(v) = prefs.edit { putString(KEY_WEATHER_LOCATION, v) }

    var weatherReceivedAt: Long
        get() = prefs.getLong(KEY_WEATHER_AT, 0)
        set(v) = prefs.edit { putLong(KEY_WEATHER_AT, v) }

    var exportToHealthConnect: Boolean
        get() = prefs.getBoolean(KEY_EXPORT_HC, true)
        set(v) = prefs.edit { putBoolean(KEY_EXPORT_HC, v) }

    /** Package names that should never buzz the ring. */
    var mutedPackages: Set<String>
        get() = prefs.getStringSet(KEY_MUTED, emptySet()) ?: emptySet()
        set(v) = prefs.edit { putStringSet(KEY_MUTED, v) }

    /**
     * Auto-sync is suppressed inside this window. Acknowledging pages destroys them on the ring, and
     * draining mid-night shreds the backlog the ring is still building; one drain afterwards is both
     * safer and more complete.
     */
    var quietFromHour: Int
        get() = prefs.getInt(KEY_QUIET_FROM, 22)
        set(v) = prefs.edit { putInt(KEY_QUIET_FROM, v) }

    var quietToHour: Int
        get() = prefs.getInt(KEY_QUIET_TO, 7)
        set(v) = prefs.edit { putInt(KEY_QUIET_TO, v) }

    /**
     * Stara wersja miała ciszę 23–9, co blokowało poranny sync do 9:00. Migrujemy raz,
     * ale tylko gdy wartości są dokładnie stare domyślne (użytkownik mógł je zmienić sam).
     */
    fun migrateQuietHoursOnce() {
        if (prefs.getBoolean(KEY_QUIET_MIGRATED, false)) return
        if (quietFromHour == 23 && quietToHour == 9) {
            prefs.edit { putInt(KEY_QUIET_FROM, 22); putInt(KEY_QUIET_TO, 7) }
        }
        prefs.edit { putBoolean(KEY_QUIET_MIGRATED, true) }
    }

    fun isQuietHour(hour: Int): Boolean = QuietHours.isQuiet(hour, quietFromHour, quietToHour)

    // --- upload do własnego serwera (Frodo) ------------------------------------------------

    /**
     * Adres endpointu `POST /ingest` na własnym serwerze LAN (np. `http://192.168.1.10:8100`).
     * Pusty = upload wyłączony.
     */
    var uploadEndpoint: String
        get() = prefs.getString(KEY_UPLOAD_ENDPOINT, "") ?: ""
        set(v) = prefs.edit { putString(KEY_UPLOAD_ENDPOINT, v) }

    /**
     * Token Bearer do endpointu. To token LAN o niskiej wrażliwości (zamknięta sieć), więc leży
     * w zwykłych prefs razem z resztą ustawień — w przeciwieństwie do klucza podpisu APK.
     */
    var uploadToken: String
        get() = prefs.getString(KEY_UPLOAD_TOKEN, "") ?: ""
        set(v) = prefs.edit { putString(KEY_UPLOAD_TOKEN, v) }

    /** Ostatni potwierdzony przez serwer counter epok dla danego pierścienia (P4). */
    fun lastUploadedCounter(ringId: String): Long = prefs.getLong(KEY_LAST_UPLOADED + ringId, 0)
    fun setLastUploadedCounter(ringId: String, counter: Long) =
        prefs.edit { putLong(KEY_LAST_UPLOADED + ringId, counter) }

    /** Ostatni potwierdzony przez serwer `recordedAt` deskryptora dla danego pierścienia. */
    fun lastUploadedStateAt(ringId: String): Long = prefs.getLong(KEY_LAST_UPLOADED_STATE + ringId, 0)
    fun setLastUploadedStateAt(ringId: String, at: Long) =
        prefs.edit { putLong(KEY_LAST_UPLOADED_STATE + ringId, at) }

    /** Ostatni potwierdzony przez serwer timestamp pomiaru tętna (live). */
    fun lastUploadedLiveHrTs(ringId: String): Long = prefs.getLong(KEY_LAST_UPLOADED_LIVE + ringId, 0)
    fun setLastUploadedLiveHrTs(ringId: String, ts: Long) =
        prefs.edit { putLong(KEY_LAST_UPLOADED_LIVE + ringId, ts) }

    /** Ostatni potwierdzony przez serwer counter sportu dla danego pierścienia. */
    fun lastUploadedSportCounter(ringId: String): Long = prefs.getLong(KEY_LAST_UPLOADED_SPORT + ringId, 0)
    fun setLastUploadedSportCounter(ringId: String, counter: Long) =
        prefs.edit { putLong(KEY_LAST_UPLOADED_SPORT + ringId, counter) }

    /** Cel snu w minutach (domyślnie 8 h) — do średniej i deficytu na widżecie. */
    var sleepTargetMinutes: Int
        get() = prefs.getInt(KEY_SLEEP_TARGET, 480)
        set(v) = prefs.edit { putInt(KEY_SLEEP_TARGET, v.coerceIn(300, 720)) }

    // --- auto-pomiar HR w tle (D-15) ------------------------------------------------------

    /** Czy service ma sam mierzyć tętno co [autoHrMinutes], gdy pierścień jest na palcu. */
    var autoHrEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_HR, true)
        set(v) = prefs.edit { putBoolean(KEY_AUTO_HR, v) }

    /**
     * Co ile sekund auto-pomiar. Domyślnie 150 s = 2,5 min — tyle, ile pierścień sam próbkuje
     * do epok (krok `0x96` = 150 s), czyli „fabryczny" interwał. Starszy klucz (minuty) migruje.
     */
    var autoHrSeconds: Int
        get() = when {
            prefs.contains(KEY_AUTO_HR_SEC) -> prefs.getInt(KEY_AUTO_HR_SEC, 150)
            prefs.contains(KEY_AUTO_HR_MIN) -> prefs.getInt(KEY_AUTO_HR_MIN, 2) * 60
            else -> 150
        }
        set(v) = prefs.edit { putInt(KEY_AUTO_HR_SEC, v.coerceIn(30, 7200)) }

    // --- nazwa pierścienia (alias użytkownika) --------------------------------------------

    /** Nazwa nadana przez użytkownika („FC42" → „FRODO"); null = domyślna z BLE. */
    fun aliasFor(address: String): String? =
        prefs.getString(KEY_ALIAS + address.uppercase(), null)?.takeIf { it.isNotBlank() }

    fun setAlias(address: String, alias: String) =
        prefs.edit { if (alias.isBlank()) remove(KEY_ALIAS + address.uppercase()) else putString(KEY_ALIAS + address.uppercase(), alias.trim()) }

    // --- kawa: ostatni log, do przycisku „cofnij" ------------------------------------------

    /** Identyfikator ostatnio zalogowanej kawy; null = nie ma czego cofać. */
    var lastCoffeeClientId: String?
        get() = prefs.getString(KEY_LAST_COFFEE_ID, null)
        set(v) = prefs.edit {
            if (v == null) remove(KEY_LAST_COFFEE_ID) else putString(KEY_LAST_COFFEE_ID, v)
        }

    /** Kiedy zalogowano ostatnią kawę (unix ms); 0 = nigdy. */
    var lastCoffeeAt: Long
        get() = prefs.getLong(KEY_LAST_COFFEE_AT, 0)
        set(v) = prefs.edit { putLong(KEY_LAST_COFFEE_AT, v) }

    companion object {
        const val FILE = "ringlink"
        const val KEY_RINGS = "rings"
        const val KEY_ADDRESS = "ring_address"
        const val KEY_NAME = "ring_name"
        const val KEY_EPOCH = "epoch_anchor"
        const val KEY_EPOCH_DONE = "epoch_calibrated"
        const val KEY_LAST_SYNC = "last_sync"
        const val KEY_BUZZ_NOTIF = "buzz_notifications"
        const val KEY_BUZZ_CALLS = "buzz_calls"
        const val KEY_EXPORT_HC = "export_health_connect"
        const val KEY_STEP_GOAL = "step_goal"
        const val KEY_LOW_BATTERY = "low_battery_percent"
        const val KEY_WARNED = "low_battery_warned_"
        const val KEY_SLEEP = "estimate_sleep"
        const val KEY_TEMP_HOURLY = "temperature_hourly_migrated"
        const val KEY_STEPS_PENDING = "steps_phone_clock_pending"
        const val KEY_STEP_QUARTERS_GEN = "step_quarters_generation"
        const val KEY_STEP_QUARTERS_BUILT = "step_quarters_built_generation"
        const val KEY_FULL_DAY_HOURS = "full_day_hours"
        const val KEY_REDERIVE = "rederive_from_"
        const val KEY_WEAR_RULES = "wear_rules_version"
        const val KEY_WEATHER = "weather_enabled"
        const val KEY_WEATHER_LOCATION = "weather_location"
        const val KEY_WEATHER_AT = "weather_received_at"
        const val KEY_MUTED = "muted_packages"
        const val KEY_QUIET_FROM = "quiet_from"
        const val KEY_QUIET_TO = "quiet_to"
        const val KEY_QUIET_MIGRATED = "quiet_hours_migrated"
        const val KEY_UPLOAD_ENDPOINT = "upload_endpoint"
        const val KEY_UPLOAD_TOKEN = "upload_token"
        const val KEY_LAST_UPLOADED = "last_uploaded_counter_"
        const val KEY_LAST_UPLOADED_STATE = "last_uploaded_state_"
        const val KEY_LAST_UPLOADED_SPORT = "last_uploaded_sport_"
        const val KEY_LAST_UPLOADED_LIVE = "last_uploaded_live_"
        const val KEY_AUTO_HR = "auto_hr_enabled"
        const val KEY_AUTO_HR_MIN = "auto_hr_minutes"
        const val KEY_AUTO_HR_SEC = "auto_hr_seconds"
        const val KEY_SLEEP_TARGET = "sleep_target_minutes"
        const val KEY_ALIAS = "ring_alias_"
        const val KEY_LAST_COFFEE_ID = "last_coffee_client_id"
        const val KEY_LAST_COFFEE_AT = "last_coffee_at"
    }
}
