package io.github.ringlink.ui

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.provider.Settings as AndroidSettings
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.ringlink.R
import io.github.ringlink.ble.DiscoveredRing
import io.github.ringlink.ble.RingBleClient
import io.github.ringlink.ble.RingScanner
import io.github.ringlink.ble.RingService
import io.github.ringlink.L
import io.github.ringlink.backup.BackupSettings
import io.github.ringlink.backup.BackupFolder
import io.github.ringlink.backup.AutoBackup
import io.github.ringlink.backup.BackupJobs
import io.github.ringlink.data.CsvExport
import io.github.ringlink.data.Ring
import io.github.ringlink.data.StepStore
import io.github.ringlink.data.WeatherHourEntity
import io.github.ringlink.weather.WeatherReceiver
import io.github.ringlink.weather.WeatherStore
import io.github.ringlink.data.WornSpan
import io.github.ringlink.data.RingNames
import io.github.ringlink.data.Coverage
import java.util.Calendar
import io.github.ringlink.data.RingDatabase
import io.github.ringlink.data.RingRepository
import io.github.ringlink.data.Settings
import io.github.ringlink.data.DeviceStateEntity
import io.github.ringlink.data.AutonomicLoad
import io.github.ringlink.data.EpochEntity
import io.github.ringlink.data.PendingCoffeeEntity
import io.github.ringlink.data.LiveHrEntity
import io.github.ringlink.data.Summary
import io.github.ringlink.health.HealthExporter
import io.github.ringlink.health.SleepDetector
import io.github.ringlink.health.SleepInput
import io.github.ringlink.upload.CoffeeLog
import io.github.ringlink.upload.Uploader
import io.github.ringlink.upload.UploadWorker
import io.github.ringlink.upload.flushPendingCoffee
import io.github.ringlink.widget.RingStatusWidget
import io.github.ringlink.watch.AlarmNotifier
import io.github.ringlink.watch.CheckIn
import io.github.ringlink.watch.WatchSettings
import io.github.ringlink.protocol.RingClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class BondedRing(val name: String, val address: String)

/** How far back the history screen looks. */
enum class HistoryWindow(@StringRes val nameRes: Int, val seconds: Long) {
    DAY(R.string.window_day, 24 * 3600),
    WEEK(R.string.window_week, 7 * 24 * 3600),
    MONTH(R.string.window_month, 30 * 24 * 3600),
}

/** Settings and status for automatic backups. Running jobs report through [BackupJobs.state]. */
data class BackupUi(
    val autoEnabled: Boolean = false,
    val folderName: String? = null,
    val folderReachable: Boolean = true,
    val keep: Int = BackupSettings.DEFAULT_KEEP,
    val lastAt: Long = 0,
    val lastResult: String? = null,
)

data class UiState(
    val rings: List<Ring> = emptyList(),
    val candidates: List<BondedRing> = emptyList(),
    val discovered: List<DiscoveredRing> = emptyList(),
    val scanning: Boolean = false,
    val storedEpochs: Int = 0,
    val pendingExport: Int = 0,
    val healthConnectAvailable: Boolean = false,
    val healthConnectGranted: Boolean = false,
    val notificationAccess: Boolean = false,
    val buzzOnNotifications: Boolean = true,
    val buzzOnCalls: Boolean = true,
    val exportToHealthConnect: Boolean = true,
    val estimateSleep: Boolean = true,
    val stepGoal: Int = 10_000,
    val exportMessage: String? = null,
    val backup: BackupUi = BackupUi(),
    val watchEnabled: Boolean = false,
    val daysSinceExposure: Long? = null,
    val checkInPending: Boolean = false,
    val lastCheckIn: Long = 0,
    val weatherEnabled: Boolean = false,
    val weatherLocation: String? = null,
    val weatherReceivedAt: Long = 0,
    val uploadEndpoint: String = "",
    val uploadToken: String = "",
    val serverStatus: String? = null,
    val autoHrEnabled: Boolean = true,
    val autoHrSeconds: Int = 150,
    val ringAlias: String = "",
    /** Kiedy zalogowano ostatnią kawę (unix ms); 0 = nie ma czego cofnąć. */
    val lastCoffeeAt: Long = 0,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val settings = Settings(app)
    private val watch = WatchSettings(app)
    // Declared up here because init{} reads it via refresh(); declared further down it was still
    // null at that point, and the screen crashed on opening.
    private val backupSettings = BackupSettings(app)
    private val repo = RingRepository(RingDatabase.get(app).dao())
    val exporter = HealthExporter(app, repo, settings)

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private val clock = RingClock(settings.epochAnchor)

    /** Counters are stored raw, so a window is converted through the ring's own clock. */
    private val window = MutableStateFlow(HistoryWindow.DAY)
    val selectedWindow: StateFlow<HistoryWindow> = window

    private fun cursorFor(w: HistoryWindow): Long =
        clock.cursorForNow(System.currentTimeMillis() / 1000) - w.seconds

    @OptIn(ExperimentalCoroutinesApi::class)
    val history: StateFlow<List<EpochEntity>> = window
        .flatMapLatest { repo.epochsSince(cursorFor(it)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Epoki z 15 dni dla zakładki obciążenia: 14 dni normy plus bieżąca doba.
     *
     * Norma kończy się 12 h temu, więc bieżąca noc nie jest porównywana sama ze sobą — inaczej
     * po kilku złych nocach mediana spadałaby razem z wynikiem.
     */
    val loadHistory: StateFlow<List<EpochEntity>> =
        repo.epochsSince(
            clock.cursorForNow(System.currentTimeMillis() / 1000) -
                (AutonomicLoad.BASELINE_DAYS + 1) * 86_400L,
        ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Pierścień, którego epoki są bazą obciążenia — ten sam, co w widżecie. */
    fun primaryAddress(): String? = settings.primaryAddress

    /**
     * Live-descriptor history. Unlike epochs these carry phone wall-clock times, so they need no
     * ring-clock conversion — and they exist only while the phone was connected, which is why the
     * temperature trace has gaps that the heart-rate one does not.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val deviceStates: StateFlow<List<DeviceStateEntity>> = window
        .flatMapLatest { repo.deviceStatesSinceFlow(System.currentTimeMillis() - it.seconds * 1000) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun selectWindow(w: HistoryWindow) { window.value = w }

    /** Kotwica czasu epok — do przeliczania counterów na daty w ekranach metryk. */
    fun epochAnchor(): Long = settings.epochAnchor

    /** Cel snu (minuty) — ekran snu pokazuje deficyt wobec niego. */
    fun sleepTargetMinutes(): Int = settings.sleepTargetMinutes

    private val names = RingNames(app, settings)

    /** Name for any ring that has history, configured or not. */
    fun ringOf(address: String): Ring = names.ring(address)

    /** Which ring the History tab is showing; null for all of them. */
    private val ringFilter = MutableStateFlow<String?>(null)
    val selectedRing: StateFlow<String?> = ringFilter

    /**
     * Pomiary tętna z auto-pomiaru (co 2,5 min) w wybranym oknie, dla wybranego pierścienia.
     *
     * Epoki przychodzą z pierścienia dopiero przy synchronizacji, więc między syncami wykres
     * tętna miałby dziurę od ostatniego synca do teraz. Te pomiary są w bazie telefonu, a więc
     * mogą ją wypełnić.
     */
    val liveHr: StateFlow<List<LiveHrEntity>> = combine(window, ringFilter) { w, ring -> w to ring }
        .flatMapLatest { (w, ring) -> repo.liveHrSince(System.currentTimeMillis() - w.seconds * 1000, ring) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun selectRing(address: String?) { ringFilter.value = address }

    /** History for the chosen ring, or for every ring. */
    val visibleHistory: StateFlow<List<EpochEntity>> = combine(history, ringFilter) { rows, ring ->
        if (ring == null) rows else rows.filter { it.ringId == ring }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Which ring was on the finger, and when, across the selected window.
     *
     * Computed over every ring regardless of the filter, since its whole point is to show how the
     * window divides between them.
     */
    val coverage: StateFlow<List<WornSpan>> = history
        .map { Coverage.spans(it) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Rings that were actually worn within the window, for the filter. */
    val ringsInWindow: StateFlow<List<Ring>> = coverage
        .map { spans -> spans.map { it.ringId }.distinct().map { names.ring(it) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The window as wall-clock seconds, for drawing the coverage strip on the same axis. */
    fun windowBounds(): Pair<Long, Long> {
        val now = System.currentTimeMillis() / 1000
        return (now - window.value.seconds) to now
    }

    /**
     * Summary of what is on screen.
     *
     * Computed here rather than in SQL so that it follows the ring filter: a summary across both
     * rings while the charts show one would describe something the user is not looking at.
     */
    val summary: StateFlow<Summary?> = visibleHistory
        .map { rows -> summarise(rows) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private fun summarise(rows: List<EpochEntity>): Summary? {
        if (rows.isEmpty()) return null
        val hr = rows.mapNotNull { it.heartRate }
        val spo2 = rows.mapNotNull { it.spo2 }
        return Summary(
            firstCounter = rows.minOf { it.counter },
            lastCounter = rows.maxOf { it.counter },
            samples = rows.size,
            avgHeartRate = hr.takeIf { it.isNotEmpty() }?.average(),
            minHeartRate = hr.minOrNull(),
            maxHeartRate = hr.maxOrNull(),
            avgHrv = rows.mapNotNull { it.hrvRmssd }.takeIf { it.isNotEmpty() }?.average(),
            avgSpo2 = spo2.takeIf { it.isNotEmpty() }?.average(),
            minSpo2 = spo2.minOrNull(),
            avgRespiratoryRate = rows.mapNotNull { it.respiratoryRate }.takeIf { it.isNotEmpty() }?.average(),
        )
    }

    /**
     * Midnight today, in the ring's counter space.
     *
     * Counters are stored raw, so every "today" query has to be expressed in them rather than in
     * wall-clock milliseconds.
     */
    private fun todayStartCounter(): Long {
        val midnight = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis / 1000
        return clock.cursorForNow(midnight)
    }

    private val today = MutableStateFlow(todayStartCounter())

    /** Steps by hour, day, week and month, over the whole period of use. */
    val steps = StepsModel(
        viewModelScope,
        StepStore(RingDatabase.get(app).dao(), settings),
        settings,
    ) { names.ring(it).shortName }

    /** Steps since midnight, every ring added up — the same figure the Steps tab shows. */
    val stepsToday: StateFlow<Int> = steps.view
        .map { it?.todayDay?.steps ?: 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Over the last day rather than since midnight: a morning reading needs last night to exist. */
    val restingHeartRate: StateFlow<Int?> = today
        .flatMapLatest { repo.restingHeartRate(it - DAY_SECONDS, it + DAY_SECONDS) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun refreshToday() { today.value = todayStartCounter() }

    /** A detected night with the vitals measured during it — what a sleep screen is expected to show. */
    data class Night(
        /** The ring that recorded it — the one on the finger that night. */
        val ringId: String,
        val startUnix: Long,
        val endUnix: Long,
        val averageHeartRate: Int?,
        val lowestHeartRate: Int?,
        val averageSpo2: Int?,
        val averageHrv: Int?,
    ) {
        val hours: Double get() = (endUnix - startUnix) / 3600.0
    }

    /**
     * Nights in the selected window, newest first.
     *
     * Recomputed from stored epochs rather than read back from Health Connect, so the app does not
     * depend on an export having succeeded — and so turning the estimate off makes it disappear from
     * both places at once.
     */
    val nights: StateFlow<List<Night>> = combine(history, ringFilter) { rows, ring -> rows to ring }
        .map { (rows, ring) ->
            if (!settings.estimateSleep) return@map emptyList()
            // One ring at a time. Run over a mix, the detector would read two sensors interleaved
            // as one restless person and compare each against a baseline taken from both.
            rows.groupBy { it.ringId }
                .filterKeys { ring == null || it == ring }
                .flatMap { (ringId, own) -> nightsFor(ringId, own) }
                .sortedByDescending { it.startUnix }
        }
        // Off the main thread: detection walks a whole window of readings, and a month of them is
        // not something to run where it can stall the UI.
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private fun nightsFor(ringId: String, rows: List<EpochEntity>): List<Night> {
        // Tylko noce: drzemka w ciągu dnia nie jest „nocą" i nie liczy się do średniej snu.
        val periods = SleepDetector.detect(rows.map { SleepInput(it.counter, it.heartRate, it.motionSum) })
            .filter { SleepDetector.isNight(it, settings.epochAnchor) }
        return periods.map { period ->
            val inside = rows.filter { it.counter in period.startCounter..period.endCounter }
            val hr = inside.mapNotNull { it.heartRate }
            Night(
                ringId = ringId,
                startUnix = clock.toUnixSeconds(period.startCounter),
                endUnix = clock.toUnixSeconds(period.endCounter),
                averageHeartRate = hr.averageOrNull(),
                lowestHeartRate = hr.minOrNull(),
                averageSpo2 = inside.mapNotNull { it.spo2 }.averageOrNull(),
                averageHrv = inside.mapNotNull { it.hrvRmssd }.averageOrNull(),
            )
        }
    }

    /** Convert a stored counter to a wall-clock instant for charting. */
    fun timeOf(counter: Long): Long = clock.toUnixSeconds(counter)

    val service: StateFlow<RingService.State> = RingService.observable

    init {
        // The service holds the rings' links. Opening the app — from the widget saying it is not
        // running, say — is the moment to make sure it does.
        if (settings.rings.isNotEmpty()) {
            runCatching { RingService.start(app) }
            // Otwarcie apki = użytkownik jest obecny: jeśli dane są stare, ściągnij je teraz,
            // nie czekając na poranny cykl ani na koniec godzin ciszy.
            val stale = System.currentTimeMillis() - settings.lastSyncAt > 2 * 3_600_000L
            if (stale) runCatching { RingService.start(app, RingService.ACTION_SYNC) }
        }
        repo.epochCount().onEach { n -> _ui.update { it.copy(storedEpochs = n) } }.launchIn(viewModelScope)
        repo.pendingExportCount().onEach { n -> _ui.update { it.copy(pendingExport = n) } }.launchIn(viewModelScope)
        refresh()
    }

    private var refreshJob: kotlinx.coroutines.Job? = null

    fun refresh() {
        // A restore may have brought back a different goal or full-day threshold, or weather on.
        steps.prefsChanged()
        WeatherReceiver.sync(getApplication())
        refreshBackup()
        // Wszystko, co leży w ustawieniach apki (pierścienie, serwer, tętno w tle), pokazuje się
        // od razu. Czekało tu na wywołania do innych procesów — raz przez ponad dwie minuty
        // ekran Status mówił „Nie ma jeszcze żadnego pierścienia" przy połączonym pierścieniu.
        _ui.update { it.withLocalSettings() }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val configured = settings.rings
            val candidates = bondedRings().filterNot { c ->
                configured.any { it.address.equals(c.address, ignoreCase = true) }
            }
            val available = exporter.isAvailable()
            // Health Connect bywa niedostępny albo wolny: czekamy najwyżej chwilę, a nie w
            // nieskończoność — to tylko ikona uprawnień, reszta ekranu od niego nie zależy.
            val granted = withTimeoutOrNull(HEALTH_CONNECT_TIMEOUT_MS) {
                runCatching { exporter.hasPermissions() }.getOrDefault(false)
            } ?: false
            // Atomicznie: nic zapisanego w międzyczasie przez inny koroutine nie zostanie nadpisane.
            _ui.update {
                it.copy(
                    candidates = candidates,
                    healthConnectAvailable = available,
                    healthConnectGranted = granted,
                )
            }
        }
    }

    /** Ustawienia czytane wprost z pamięci apki — natychmiastowe, bez innych procesów. */
    private fun UiState.withLocalSettings(): UiState = copy(
        rings = settings.rings,
        notificationAccess = hasNotificationAccess(getApplication()),
        buzzOnNotifications = settings.buzzOnNotifications,
        buzzOnCalls = settings.buzzOnCalls,
        exportToHealthConnect = settings.exportToHealthConnect,
        estimateSleep = settings.estimateSleep,
        stepGoal = settings.stepGoal,
        watchEnabled = watch.enabled,
        daysSinceExposure = watch.daysSinceExposure,
        checkInPending = watch.pendingSince != 0L,
        lastCheckIn = watch.lastCheckInAt,
        weatherEnabled = settings.weatherEnabled,
        weatherLocation = settings.weatherLocation,
        weatherReceivedAt = settings.weatherReceivedAt,
        uploadEndpoint = settings.uploadEndpoint,
        uploadToken = settings.uploadToken,
        autoHrEnabled = settings.autoHrEnabled,
        autoHrSeconds = settings.autoHrSeconds,
        ringAlias = settings.primaryAddress?.let { settings.aliasFor(it) } ?: "",
        lastCoffeeAt = settings.lastCoffeeAt,
    )

    /**
     * Rings that this phone is already bonded with. BLE bonds live in the Bluetooth stack and are
     * shared by every app, so a ring paired through the vendor app shows up here with no scanning
     * (and therefore no scan or location permission).
     */
    @SuppressLint("MissingPermission")
    private fun bondedRings(): List<BondedRing> {
        val app = getApplication<Application>()
        val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: return emptyList()
        return runCatching {
            adapter.bondedDevices
                .filter { RingBleClient.looksLikeRing(it.name) }
                .map { BondedRing(it.name ?: it.address, it.address) }
        }.getOrDefault(emptyList())
    }

    private var scanJob: kotlinx.coroutines.Job? = null

    /**
     * Look for rings that are not paired yet.
     *
     * Adopting a new ring is the only thing that needs a scan; once bonded it is reachable without
     * one. Connecting to a discovered ring is what creates the bond — the ring pairs with
     * "Just Works", so there is no code to enter.
     */
    fun startScan() {
        if (scanJob?.isActive == true) return
        _ui.update { it.copy(scanning = true, discovered = emptyList()) }
        scanJob = viewModelScope.launch {
            val known = settings.rings.map { it.address.lowercase() }.toSet()
            withTimeoutOrNull(SCAN_MILLIS) {
                RingScanner(getApplication()).scan().collect { list ->
                    _ui.update { it.copy(
                        discovered = list.filterNot { it.address.lowercase() in known },
                    ) }
                }
            }
            _ui.update { it.copy(scanning = false) }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        _ui.update { it.copy(scanning = false) }
    }

    /** Adopt a discovered ring: storing it makes the service connect, which performs the bonding. */
    fun addDiscovered(ring: DiscoveredRing) {
        settings.addRing(Ring(ring.address, ring.name))
        stopScan()
        refresh()
        RingService.start(getApplication())
    }

    fun addRing(ring: BondedRing) {
        settings.addRing(Ring(ring.address, ring.name))
        refresh()
        RingService.start(getApplication())
    }

    fun removeRing(address: String) {
        settings.removeRing(address)
        refresh()
    }

    fun setBuzzOnNotifications(on: Boolean) {
        settings.buzzOnNotifications = on
        _ui.update { it.copy(buzzOnNotifications = on) }
    }

    fun setBuzzOnCalls(on: Boolean) {
        settings.buzzOnCalls = on
        _ui.update { it.copy(buzzOnCalls = on) }
    }

    fun setWatchEnabled(on: Boolean) {
        watch.enabled = on
        if (on) {
            if (watch.exposureAt == 0L) watch.exposureAt = System.currentTimeMillis()
            watch.lastCheckInAt = System.currentTimeMillis()
            CheckIn.schedule(getApplication())
        } else {
            CheckIn.cancel(getApplication())
        }
        refresh()
    }

    fun acknowledgeCheckIn() {
        CheckIn.acknowledge(getApplication())
        refresh()
    }

    /** Fire a check-in right now, so the alarm path can be proven before it is relied on. */
    fun testAlarm() {
        AlarmNotifier(getApplication()).raise(
            title = str(R.string.ci_test_title),
            body = str(R.string.ci_test_body),
        )
        RingService.start(getApplication(), RingService.ACTION_BUZZ)
    }

    fun setStepGoal(goal: Int) {
        settings.stepGoal = goal
        steps.prefsChanged()
        refresh()
    }

    fun setWeatherEnabled(on: Boolean) {
        settings.weatherEnabled = on
        WeatherStore.enabled = on
        if (!on) {
            // A weather app drops RingLink from its list once the receiver is off, so switched back
            // on it needs setting up again — and the card should say so, not show an old report.
            settings.weatherReceivedAt = 0
            settings.weatherLocation = null
        }
        WeatherReceiver.sync(getApplication())
        // History judged with the weather is judged again without it, and the other way round.
        settings.invalidateStepQuarters()
        if (on) viewModelScope.launch { runCatching { weather.warm() } }
        _ui.update {
            it.copy(weatherEnabled = on, weatherLocation = settings.weatherLocation, weatherReceivedAt = settings.weatherReceivedAt)
        }
    }

    private val weather = WeatherStore(RingDatabase.get(app).dao())

    /** A report lands in the receiver, not here; the card follows it as it comes. */
    private val weatherPrefs = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Settings.KEY_WEATHER_AT || key == Settings.KEY_WEATHER_LOCATION) {
            _ui.update {
                it.copy(weatherLocation = settings.weatherLocation, weatherReceivedAt = settings.weatherReceivedAt)
            }
        }
    }

    init {
        app.getSharedPreferences(Settings.FILE, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(weatherPrefs)
    }

    override fun onCleared() {
        getApplication<Application>().getSharedPreferences(Settings.FILE, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(weatherPrefs)
        super.onCleared()
    }

    /**
     * The outdoor temperature now, from the last weather report, if one covers this hour or the
     * one before. Re-read every few minutes so it moves on with the clock as well as with reports.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val outdoorNow: StateFlow<WeatherHourEntity?> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(5 * 60_000L)
        }
    }
        .flatMapLatest { now ->
            weather.atFlow(now).map {
                it?.takeIf { h -> settings.weatherEnabled && now - h.hourStart < 2 * 3_600_000L && WeatherStore.usable(h.hourStart, h.receivedAt) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setEstimateSleep(on: Boolean) {
        settings.estimateSleep = on
        _ui.update { it.copy(estimateSleep = on) }
    }

    fun setExport(on: Boolean) {
        settings.exportToHealthConnect = on
        _ui.update { it.copy(exportToHealthConnect = on) }
    }

    // ---- upload na własny serwer (W3-min) ------------------------------------------------

    fun setUploadEndpoint(v: String) {
        settings.uploadEndpoint = v.trim()
        _ui.update { it.copy(uploadEndpoint = v.trim()) }
    }

    fun setUploadToken(v: String) {
        settings.uploadToken = v.trim()
        _ui.update { it.copy(uploadToken = v.trim()) }
    }

    fun testConnection() {
        val endpoint = settings.uploadEndpoint
        val token = settings.uploadToken
        if (endpoint.isBlank() || token.isBlank()) {
            _ui.update { it.copy(serverStatus = str(R.string.server_setup_needed)) }
            return
        }
        _ui.update { it.copy(serverStatus = str(R.string.server_connecting)) }
        viewModelScope.launch {
            val status = when (val result = Uploader(endpoint, token).ping()) {
                Uploader.PingResult.Ok -> "ok"
                Uploader.PingResult.Unauthorized -> str(R.string.ping_unauthorized)
                is Uploader.PingResult.Http -> str(R.string.ping_http, result.code.toString())
                is Uploader.PingResult.NoConnection -> str(R.string.ping_no_connection, result.reason ?: "")
            }
            _ui.update { it.copy(serverStatus = status) }
        }
    }

    fun uploadNow() {
        val endpoint = settings.uploadEndpoint
        if (endpoint.isBlank() || settings.uploadToken.isBlank()) {
            _ui.update { it.copy(serverStatus = str(R.string.server_setup_needed)) }
            return
        }
        UploadWorker.runNow(getApplication())
        _ui.update { it.copy(serverStatus = str(R.string.server_upload_scheduled)) }
    }

    fun setAutoHr(on: Boolean) {
        settings.autoHrEnabled = on
        _ui.update { it.copy(autoHrEnabled = on) }
    }

    fun setAutoHrSeconds(seconds: Int) {
        settings.autoHrSeconds = seconds
        _ui.update { it.copy(autoHrSeconds = settings.autoHrSeconds) }
    }

    /** Nazwa pierścienia widoczna w apce i na widżecie („FC42" → „FRODO"). */
    fun setRingAlias(address: String?, alias: String) {
        val target = address ?: settings.primaryAddress ?: return
        settings.setAlias(target, alias)
        _ui.update { it.copy(ringAlias = alias.trim()) }
        RingStatusWidget.request(getApplication())
    }

    /** Wyłącz optymalizację baterii — inaczej system ubija usługę i tętno przestaje płynąć. */
    fun requestBatteryExemption() {
        val app = getApplication<Application>()
        val pm = app.getSystemService(android.os.PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(app.packageName) == true) {
            _ui.update { it.copy(serverStatus = str(R.string.battery_already_off)) }
            return
        }
        runCatching {
            app.startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:${app.packageName}"),
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure {
            // Niektóre ROM-y nie mają tego ekranu — otwórz listę aplikacji.
            runCatching {
                app.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    /** Log kawy (fast path, W2b): zapis do bufora + próba natychmiastowej wysyłki. */
    fun logCoffee(doseMg: Int = COFFEE_DOSE_MG) {
        CoffeeLog.log(getApplication(), doseMg)
        _ui.update {
            it.copy(
                serverStatus = str(R.string.coffee_logged, doseMg.toString()),
                lastCoffeeAt = System.currentTimeMillis(),
            )
        }
    }

    /** Cofa ostatnio zalogowaną kawę — z bufora na telefonie i z serwera. */
    fun undoCoffee() {
        viewModelScope.launch {
            val result = CoffeeLog.undo(getApplication())
            refresh()
            val message = when (result) {
                CoffeeLog.UndoResult.UNDONE -> str(R.string.coffee_undone)
                CoffeeLog.UndoResult.NOTHING_TO_UNDO -> str(R.string.coffee_nothing_to_undo)
                CoffeeLog.UndoResult.SERVER_UNREACHABLE -> str(R.string.coffee_undo_offline)
            }
            _ui.update { it.copy(serverStatus = message) }
        }
    }

    private fun str(@StringRes id: Int, vararg args: Any): String =
        getApplication<Application>().getString(id, *args)

    fun connect() = RingService.start(getApplication())
    fun syncNow() = RingService.start(getApplication(), RingService.ACTION_SYNC)
    fun testBuzz() = RingService.start(getApplication(), RingService.ACTION_BUZZ)
    fun reExport() = RingService.start(getApplication(), RingService.ACTION_REEXPORT)

    // ---- backups ----------------------------------------------------------------------------

    /** Manual backups and restores run outside this screen; it only shows their progress. */
    val backupJob: StateFlow<BackupJobs.State> = BackupJobs.state

    private var folderLookup: kotlinx.coroutines.Job? = null

    init {
        var wasBusy = false
        BackupJobs.state.onEach { job ->
            if (wasBusy && !job.busy) refresh()
            wasBusy = job.busy
        }.launchIn(viewModelScope)
    }

    /**
     * Update the automatic-backup status. Cheap settings apply at once; the folder's name and
     * reachability need a query to its provider, slow for a cloud folder, so that runs off the main
     * thread and is applied only if the folder is still the one it looked up.
     */
    private fun refreshBackup() {
        _ui.update {
            it.copy(
                backup = it.backup.copy(
                    autoEnabled = backupSettings.enabled,
                    keep = backupSettings.keep,
                    lastAt = backupSettings.lastAt,
                    lastResult = backupSettings.lastResult,
                ),
            )
        }
        folderLookup?.cancel()
        val tree = backupSettings.folder
        folderLookup = viewModelScope.launch(Dispatchers.IO) {
            val folder = tree?.let { BackupFolder(getApplication(), it) }
            val name = folder?.displayName()
            val reachable = folder?.reachable() ?: true
            if (backupSettings.folder == tree) {
                _ui.update { it.copy(backup = it.backup.copy(folderName = name, folderReachable = reachable)) }
            }
        }
    }

    fun backupTo(uri: android.net.Uri) = BackupJobs.backupTo(getApplication(), uri)
    fun openRestore(uri: android.net.Uri) = BackupJobs.openRestore(getApplication(), uri)
    fun confirmRestore() = BackupJobs.confirmRestore(getApplication())
    fun cancelRestore() = BackupJobs.cancelRestore()

    fun setAutoBackup(on: Boolean) {
        backupSettings.enabled = on
        AutoBackup.schedule(getApplication())
        refreshBackup()
    }

    fun chooseBackupFolder(tree: android.net.Uri) {
        runCatching { AutoBackup.useFolder(getApplication(), tree) }
            .onFailure { L.e("could not keep folder permission", it) }
        // A folder chosen with automatic backups already on should not wait a day for the first one.
        if (backupSettings.enabled) AutoBackup.runSoon(getApplication())
        refreshBackup()
    }

    fun setBackupKeep(n: Int) {
        backupSettings.keep = n
        refreshBackup()
    }

    fun backupToFolderNow() = BackupJobs.backupToFolder(getApplication())

    fun dismissBackupNotice() = BackupJobs.dismissNotice(getApplication())

    fun exportCsv(uri: android.net.Uri) {
        viewModelScope.launch {
            val rows = runCatching {
                CsvExport(getApplication(), RingDatabase.get(getApplication()).dao())
                    .writeTo(uri, clock)
            }.onFailure { L.e("csv export failed", it) }.getOrDefault(0)
            val res = getApplication<Application>().resources
            _ui.update { it.copy(
                exportMessage = if (rows > 0) res.getQuantityString(R.plurals.csv_rows_exported, rows, rows)
                else res.getString(R.string.csv_export_failed),
            ) }
        }
    }
    fun measureHeartRate() = RingService.measure(getApplication(), spo2 = false)
    fun startLive(minutes: Int) = RingService.startLive(getApplication(), minutes)
    fun stopLive() = RingService.stopLive(getApplication())    fun measureSpo2() = RingService.measure(getApplication(), spo2 = true)
    fun findRing() = RingService.start(getApplication(), RingService.ACTION_FIND)

    private companion object {
        const val SCAN_MILLIS = 20_000L
        const val DAY_SECONDS = 24 * 3600L
        const val COFFEE_DOSE_MG = 80
        /** Najdłużej tyle czeka ekran na odpowiedź Health Connect o uprawnienia. */
        const val HEALTH_CONNECT_TIMEOUT_MS = 5_000L
    }

    private fun hasNotificationAccess(context: Context): Boolean {
        val enabled = AndroidSettings.Secure.getString(
            context.contentResolver, "enabled_notification_listeners",
        ) ?: return false
        return enabled.contains(context.packageName)
    }
}

/** Mean as a whole number, or null when there is nothing to average. */
private fun List<Int>.averageOrNull(): Int? = if (isEmpty()) null else (sum().toDouble() / size).toInt()
