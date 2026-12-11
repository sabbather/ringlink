package io.github.ringlink.ble

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.ringlink.L
import io.github.ringlink.R
import io.github.ringlink.data.Ring
import io.github.ringlink.data.RingDatabase
import io.github.ringlink.data.StepStore
import io.github.ringlink.data.WearRules
import io.github.ringlink.data.WearState
import io.github.ringlink.weather.WeatherStore
import io.github.ringlink.widget.RingStatusWidget
import io.github.ringlink.data.RingRepository
import io.github.ringlink.data.Settings
import io.github.ringlink.health.HealthExporter
import io.github.ringlink.protocol.Descriptor
import io.github.ringlink.protocol.EpochRecord
import io.github.ringlink.protocol.Opcodes
import io.github.ringlink.protocol.LiveMeasurement
import io.github.ringlink.protocol.LiveMode
import io.github.ringlink.upload.UploadWorker
import io.github.ringlink.protocol.RecordSink
import io.github.ringlink.protocol.RingClock
import io.github.ringlink.protocol.SyncSession
import io.github.ringlink.trigger.BurstLimiter
import io.github.ringlink.trigger.CallMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds a live connection to every configured ring.
 *
 * Several rings at once is the point, not a curiosity: one charges while the other is worn, and the
 * user swaps when the worn one runs low. Android is happy to hold multiple GATT links, so all of
 * them stay connected and a notification buzzes whichever ring is actually on a finger.
 *
 * Runs as a `connectedDevice` foreground service — the one Bluetooth-relevant service type with no
 * runtime cap and no restriction on starting from boot.
 */
class RingService : Service() {

    private val scope = CoroutineScope(SupervisorJob())
    private lateinit var settings: Settings
    private lateinit var repo: RingRepository
    private lateinit var exporter: HealthExporter
    private lateinit var clock: RingClock

    private val clients = ConcurrentHashMap<String, RingBleClient>()
    private val connectLocks = ConcurrentHashMap<String, Mutex>()
    private val idleJobs = ConcurrentHashMap<String, Job>()
    private val notificationBurst = BurstLimiter()
    private val chargerWatch = ChargerWatch()
    private val lastDescriptorAt = ConcurrentHashMap<String, Long>()
    private val lastWakeAt = ConcurrentHashMap<String, Long>()
    /** Kiedy usługa ostatnio widiała gotowe łącze z pierścieniem — stąd liczy się jego nieobecność. */
    private val lastReadyAt = ConcurrentHashMap<String, Long>()
    @Volatile private var lastFallbackSyncAt = 0L
    private val syncing = Mutex()
    private val measuring = Mutex()
    private var watchdogJob: Job? = null
    private var syncRetryJob: Job? = null
    @Volatile private var syncRetryPending = false
    private var autoHrJob: Job? = null
    @Volatile private var lastAutoHrAt = 0L
    /** Po nieudanej próbie (pierścień poza palcem) kolejna dopiero po pauzie — oszczędza baterię. */
    @Volatile private var autoHrPausedUntil = 0L
    /** Ile razy z rzędu auto-pomiar nie dał tętna; pierwsza porażka ma krótszą pauzę. */
    @Volatile private var autoHrMisses = 0
    private var liveJob: Job? = null
    @Volatile private var liveActive = false
    /** The ring a sync session is running on, if any. */
    @Volatile private var sessionRing: String? = null
    private val lastRssiAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastStateRequestAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val noticeKeys = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var settleJob: Job? = null

    /** What the phone itself notices that makes a fresh look at the rings worthwhile. */
    private val phoneEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    refreshStatus("screen")
                    RingStatusWidget.request(context)
                }
                BluetoothAdapter.ACTION_STATE_CHANGED ->
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                        BluetoothAdapter.STATE_TURNING_OFF -> dropAllLinks()
                        BluetoothAdapter.STATE_ON -> {
                            L.i("Bluetooth is back on")
                            scope.launch { connectAll() }
                        }
                    }
            }
        }
    }
    private val noticeWords by lazy { ServiceNoticeText.Words.from(resources) }
    private val connectionWords by lazy { ConnectionStatusText.Words.from(resources) }
    private val stepStore by lazy { StepStore(RingDatabase.get(this).dao(), settings) }
    private var callMonitor: CallMonitor? = null
    private var callAlertJob: Job? = null
    private var notificationStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = Settings(this)
        repo = RingRepository(RingDatabase.get(this).dao())
        exporter = HealthExporter(this, repo, settings)
        clock = RingClock(settings.epochAnchor, settings.epochCalibrated)
        if (settings.buzzOnCalls) {
            callMonitor = CallMonitor(
                context = this,
                onRingingStarted = { startCallAlert() },
                onRingingStopped = { stopCallAlert() },
            ).also { it.start() }
        }
        startForegroundNotification()
        publishRings()
        // Po restarcie usługi stary komunikat (np. „No reading") nie ma już sensu —
        // dotyczył poprzedniego procesu i tylko mylił.
        state.value = state.value.copy(measuring = null, status = getString(R.string.service_connecting))
        val phoneFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(phoneEvents, phoneFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(phoneEvents, phoneFilter)
        }
        scope.launch { restoreCaseHistory() }
        WeatherStore.enabled = settings.weatherEnabled
        scope.launch { runCatching { WeatherStore(RingDatabase.get(this@RingService).dao()).warm() } }
        startAutoHeartRate()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_SYNC -> scope.launch { syncAll(force = true) }
            ACTION_BUZZ -> {
                val key = intent.getStringExtra(EXTRA_KEY)
                scope.launch { buzz(key) }
            }
            ACTION_REEXPORT -> scope.launch { reExport() }
            ACTION_EXPORT_HISTORY -> {
                scope.launch { connectAll() }
                scope.launch { exportHistory() }
            }
            ACTION_MEASURE -> {
                val mode = if (intent.getStringExtra(EXTRA_MODE) == MODE_SPO2) {
                    LiveMode.SPO2
                } else {
                    LiveMode.HEART_RATE
                }
                scope.launch { measureNow(mode) }
            }
            ACTION_FIND -> scope.launch { findRing() }
            ACTION_LIVE -> monitorLive(intent.getIntExtra(EXTRA_LIVE_MINUTES, 15))
            ACTION_LIVE_STOP -> stopLive()
            ACTION_REFRESH -> scope.launch {
                connectAll()
                refreshStatus("started to refresh")
            }
            else -> scope.launch {
                connectAll()
                // „Połącz" przy już stojącym łączu nie zmienia połączenia, więc linia stanu
                // musi wrócić do prawdy także wtedy, gdy nie było żadnego zdarzenia GATT.
                updateConnectionStatus()
            }
        }
        startWatchdog()
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(phoneEvents) }
        instance = null
        // No ring is heard once the service is gone; the widget should not say otherwise.
        RingStatusWidget.request(applicationContext)
        idleJobs.values.forEach { it.cancel() }
        watchdogJob?.cancel()
        syncRetryJob?.cancel()
        callAlertJob?.cancel()
        callMonitor?.stop()
        clients.values.forEach { it.disconnect() }
        scope.cancel()
        super.onDestroy()
    }

    // --- connections ------------------------------------------------------------------------------

    private fun clientFor(address: String): RingBleClient =
        clients.getOrPut(address) {
            RingBleClient(this).apply {
                onConnectionChange = { up ->
                    updateRing(address) { it.copy(connected = up) }
                    updateConnectionStatus()
                    if (up) startIdleLoop(address) else idleJobs.remove(address)?.cancel()
                }
                onReady = { scope.launch { onRingReady(address) } }
            }
        }

    /**
     * Bluetooth going off takes every link and pending background connect with it, without
     * necessarily saying so. Closed here, so that turning it back on starts them afresh; a client
     * still believing in its background connect would wait for it forever.
     */
    private fun dropAllLinks() {
        L.i("Bluetooth is going off")
        clients.forEach { (address, client) ->
            client.disconnect()
            idleJobs.remove(address)?.cancel()
            updateRing(address) { it.copy(connected = false) }
        }
        updateConnectionStatus()
    }

    private suspend fun connectAll() {
        settings.rings.forEach { ring -> ensureConnected(ring.address) }
    }

    private suspend fun ensureConnected(address: String): Boolean {
        val client = clientFor(address)
        if (client.isConnected) return true

        val lock = connectLocks.getOrPut(address) { Mutex() }
        // Those who waited on the lock find the link up too, but only the one who made it syncs.
        var madeIt = false
        val ok = lock.withLock {
            if (client.isConnected) return@withLock true
            L.i("connecting to $address")
            val connected = client.connect(address)
            L.i("connect $address -> $connected")
            updateRing(address) { it.copy(connected = connected) }
            madeIt = connected
            // Identity, the idle loop and waking the ring's telemetry happen in onRingReady, which
            // runs for every connection — including background connects nobody is awaiting.
            connected
        }

        // Outside the lock: syncAll() calls ensureConnected() again and a Mutex is not reentrant.
        // Historia po (ponownym) połączeniu jest ściągana w onRingReady, gdy łącze już gotowe.
        return ok
    }

    /**
     * While not syncing, someone has to answer the ring: it sends a heartbeat every ~2.5 min and a
     * descriptor every ~30-60 s. Left unanswered the link goes stale and frames pile up.
     */
    private fun startIdleLoop(address: String) {
        idleJobs.remove(address)?.cancel()
        val client = clientFor(address)
        idleJobs[address] = scope.launch {
            while (isActive) {
                val frame = withTimeoutOrNull(30_000) { client.incoming.receive() } ?: continue
                if (frame.isEmpty()) continue
                when (frame[0].toInt() and 0xff) {
                    Opcodes.RESP_HEARTBEAT -> client.write(Opcodes.HEARTBEAT_ACK)
                    Opcodes.RESP_DESCRIPTOR_QUERY, Opcodes.RESP_DESCRIPTOR_FETCH ->
                        Descriptor.parse(frame)?.let { handleDescriptor(address, it) }
                }
            }
        }
    }

    /**
     * Warn once per discharge that a ring is running low.
     *
     * A ring that dies stops recording, and the gap is not recoverable afterwards — so this is worth
     * interrupting for. The flag is cleared when the ring goes on charge, which is what makes it a
     * once-per-discharge warning rather than a repeating nag.
     */
    private fun checkBattery(address: String, percent: Int, onCharger: Boolean) {
        val threshold = settings.lowBatteryPercent
        if (onCharger) {
            if (settings.lowBatteryWarned(address)) settings.setLowBatteryWarned(address, false)
            return
        }
        if (threshold <= 0 || percent > threshold) return
        if (settings.lowBatteryWarned(address)) return

        settings.setLowBatteryWarned(address, true)
        val name = settings.aliasFor(address)
            ?: settings.rings.firstOrNull { it.address == address }?.shortName ?: address
        L.i("low battery on $name: $percent%")
        notifyLowBattery(address, name, percent)
    }

    private fun notifyLowBattery(address: String, ringName: String, percent: Int) {
        // In the two-ring routine the useful thing to say is which ring to put on instead.
        val spare = state.value.rings.firstOrNull {
            it.address != address && it.connected && (it.battery ?: 0) >= SWAP_READY_PERCENT
        }
        val text = if (spare != null) {
            getString(R.string.low_battery_swap, spare.shortName, (spare.battery ?: 0).toString())
        } else {
            getString(R.string.low_battery_charge)
        }
        postRingNotice(KIND_LOW_BATTERY, address, getString(R.string.low_battery_title, ringName, percent.toString()), text)
    }

    /**
     * Follow the charging case through the ring docked in it.
     *
     * The case has no radio; a docked ring reports its charge in descriptor byte 17. That is all
     * the "connection to the charger" there can be, so this is where it is turned into something
     * useful: remembering the case once the ring is out, and saying when the spare is ready or the
     * case is about to stop being able to charge it.
     */
    private fun watchCharger(address: String, d: Descriptor, charging: Boolean) {
        val casePercent = d.caseBatteryPercent
        if (casePercent != null) {
            updateRing(address) {
                it.copy(caseLastPercent = casePercent, caseLastSeenAt = System.currentTimeMillis())
            }
        }
        val name = settings.aliasFor(address)
            ?: settings.rings.firstOrNull { it.address == address }?.shortName ?: address
        // A notice is about a moment. Once that has passed — the ring taken off the charger, the
        // case plugged in — it would only go on saying something no longer true.
        val caseFine = casePercent != null &&
            (d.caseCharging || casePercent > ChargerWatch.DEFAULT_CASE_LOW_PERCENT)
        val noticeKey = "$charging|$caseFine"
        if (noticeKeys.put(address, noticeKey) != noticeKey) {
            if (!charging) cancelRingNotice(KIND_CHARGED, address)
            if (caseFine) cancelRingNotice(KIND_CASE_LOW, address)
        }
        val events = chargerWatch.update(
            ChargerWatch.Reading(
                ringId = address,
                battery = d.batteryPercent,
                charging = charging,
                casePercent = casePercent,
                casePluggedIn = d.caseCharging,
            ),
        )
        for (event in events) {
            when (event) {
                is ChargerWatch.Event.RingCharged -> {
                    L.i("$name charged to ${event.battery}%")
                    postRingNotice(KIND_CHARGED, address, getString(R.string.charged_title, name), getString(R.string.charged_text))
                }
                is ChargerWatch.Event.CaseLow -> {
                    L.i("$name's case is at ${event.casePercent}%")
                    postRingNotice(
                        KIND_CASE_LOW,
                        address,
                        getString(R.string.case_low_title, name, event.casePercent.toString()),
                        getString(R.string.case_low_text),
                    )
                }
            }
        }
    }

    /** Pre-fill what was last known about each ring's case, so it shows before the ring is docked. */
    private suspend fun restoreCaseHistory() {
        for (ring in settings.rings) {
            val last = runCatching { repo.latestCaseReading(ring.address) }.getOrNull() ?: continue
            updateRing(ring.address) {
                it.copy(caseLastPercent = last.caseBattery, caseLastSeenAt = last.recordedAt)
            }
        }
    }

    /**
     * Post a notice about one ring.
     *
     * The id is derived from the kind and the ring with floorMod, so it is never negative and two
     * rings never overwrite each other's notice — the previous `hashCode() % 100` could do both.
     */
    private fun postRingNotice(kind: Int, address: String, title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    BATTERY_CHANNEL_ID,
                    getString(R.string.notice_channel_battery),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val notification = Notification.Builder(this, BATTERY_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(noticeId(kind, address), notification) }
    }

    private fun noticeId(kind: Int, address: String) =
        BATTERY_NOTIFICATION_ID + kind * 1000 + Math.floorMod(address.hashCode(), 1000)

    private fun cancelRingNotice(kind: Int, address: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(noticeId(kind, address)) }
    }

    /**
     * Everything that follows from one descriptor, whichever route it arrived by.
     *
     * Descriptors come both from the idle loop and in the middle of a sync. They used to take two
     * paths, and the sync path only stored them — so a reading that arrived during a sync never
     * reached the battery check or the charger watch.
     */
    private suspend fun handleDescriptor(address: String, d: Descriptor) {
        val rssi = rssiFor(address)
        // A reading already taken off the link is stored even if the loop that took it is being
        // cancelled — by a sync starting, say — or it would simply be lost.
        val chargerChanged = withContext(NonCancellable) { repo.recordDescriptor(address, d, rssi) }
        lastDescriptorAt[address] = System.currentTimeMillis()
        val charging = repo.isCharging(address)
        if (chargerChanged) onChargerChanged(address, charging)
        updateRing(address) {
            it.copy(
                battery = d.batteryPercent,
                onCharger = charging,
                wear = repo.wearState(address),
                skinTemp = d.skinTempA,
                caseBattery = d.caseBatteryPercent,
                caseCharging = d.caseCharging,
            )
        }
        checkBattery(address, d.batteryPercent, charging)
        watchCharger(address, d, charging)
    }

    /**
     * Ask every ring for its state now, instead of waiting for it to report.
     *
     * A ring on a finger reports only twice in two and a half minutes, so what the phone shows can
     * be well behind what has happened. This is what the moments that matter call: the screen
     * coming on, the app opening, the widget's refresh, a ring going on or off its charger.
     */
    fun refreshStatus(reason: String) {
        L.d("status refresh: $reason")
        settings.rings.forEach { ring -> scope.launch { requestState(ring.address) } }
    }

    private suspend fun requestState(address: String) {
        // Either of these already has the link, and brings descriptors of its own.
        if (measuring.isLocked || syncing.isLocked || sessionRing == address) return
        val now = System.currentTimeMillis()
        val last = lastStateRequestAt[address]
        if (last != null && now - last < STATE_REQUEST_GAP_MS) return
        lastStateRequestAt[address] = now
        val client = clientFor(address)
        if (!client.isConnected) {
            if (!client.backgroundConnectArmed) ensureConnected(address)
            return
        }
        val seenBefore = lastDescriptorAt[address]
        // Refused means the link is busy, or still being set up — which wakes the ring itself.
        if (!client.writeOnce(Opcodes.FETCH)) return
        // Answered as a descriptor, which the idle loop handles like any other: within a second on
        // both generations. A link that has not been authenticated yet needs a session first.
        delay(STATE_REPLY_WAIT_MS)
        if (lastDescriptorAt[address] == seenBefore) {
            L.d("no state from $address on request; opening a session")
            wakeTelemetry(address)
        }
    }

    /**
     * A ring went on or off its charger: the one moment rings are known to be changing hands.
     *
     * The other ring is usually moving the opposite way, so all of them are asked now, and again
     * over the next minutes while the finger warms the one just put on.
     */
    private fun onChargerChanged(address: String, charging: Boolean) {
        L.i("$address ${if (charging) "went on" else "came off"} its charger")
        // Zdjęcie z ładowarki to zwykle poranek: nocna historia czeka w pierścieniu.
        syncSoon("charger ${if (charging) "on" else "off"}")
        settleJob?.cancel()
        settleJob = scope.launch {
            for (wait in SETTLE_REQUESTS_MS) {
                delay(wait)
                refreshStatus("charger change")
            }
        }
    }

    /**
     * The link's signal strength, read at most every [RSSI_EVERY_MS] per ring and never while a
     * session — a sync or a measurement — owns the link: it is a GATT operation of its own, and the
     * session's writes come first.
     */
    private suspend fun rssiFor(address: String): Int? {
        if (sessionRing == address || measuring.isLocked) return null
        val now = System.currentTimeMillis()
        val last = lastRssiAt[address]
        if (last != null && now - last < RSSI_EVERY_MS) return null
        lastRssiAt[address] = now
        return try {
            clientFor(address).readRssi()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Everything a fresh connection needs, however it came about.
     *
     * This used to run only after a direct connect. A ring that came back through the background
     * connect — most of the time, since the ring advertises only in short windows — got the idle
     * loop and nothing else, so its battery, temperature and case stayed blank until the watchdog
     * noticed the silence.
     */
    private suspend fun onRingReady(address: String) {
        val client = clientFor(address)
        // Standard GATT, and the only trustworthy source for generation and firmware.
        runCatching { client.readDeviceInfo() }.getOrNull()?.let { info ->
            L.i("$address is ${info.summary()}")
            updateRing(address) { it.copy(info = info) }
        }
        // Not under a sync of this ring: the idle loop would take the frames its session waits
        // for — the authentication reply among them — and the sync restarts the loop itself.
        if (sessionRing != address) startIdleLoop(address)
        // A new connection deserves its first wake straight away; the rate limit is there to stop
        // repeated wakes of one silent connection, not to delay the first one after a reconnect.
        lastWakeAt.remove(address)
        wakeTelemetry(address)
        maybeSyncAfterReconnect(address)
    }

    /** The ring's sink for a sync, with descriptors routed through [handleDescriptor]. */
    private fun liveSink(address: String): RecordSink {
        val base = repo.sinkFor(address)
        return object : RecordSink by base {
            override suspend fun onDescriptor(descriptor: Descriptor) = handleDescriptor(address, descriptor)

            override suspend fun onEpochs(channel: Int, records: List<EpochRecord>) {
                base.onEpochs(channel, records)
                // Stored first, then noted: these epochs' pulse will re-judge the quarters they cover.
                records.minOfOrNull { it.counter }?.let { settings.notePulseEpochs(address, it) }
            }
        }
    }

    /**
     * Get the ring reporting its state — battery, temperature, charging, and the case.
     *
     * A connection on its own is not enough. On a Gen 3 the ring sends no descriptor at all until a
     * session is open: a documented observation, and what was seen here, where battery and case
     * stayed blank after every reconnect until the next sync. That left the charger effectively out
     * of reach for hours at a time.
     *
     * So after connecting this authenticates and asks, trying the two documented state requests in
     * turn — `07 00 00` for a `0x87`, then `d0 00 00` for a `0x10`. Neither is destructive: history
     * is only lost when a page is acknowledged, and nothing here acknowledges anything. If the ring
     * still says nothing, a sync is the one thing known to wake it, so that is the fallback —
     * outside quiet hours, which exist to leave the night's backlog alone.
     */
    private suspend fun wakeTelemetry(address: String) {
        if (measuring.isLocked) return
        // At most once per stale period per ring. Without this a ring that never answers would be
        // woken on every watchdog tick, each failure falling back to a full sync — a sync every
        // 45 seconds, for as long as it stayed silent.
        val now = System.currentTimeMillis()
        val last = lastWakeAt[address]
        if (last != null && now - last < TELEMETRY_STALE_MS) return
        // A sync opens its own session, which is all this does; never run alongside one. Counted as
        // a wake only once it can run: stamped before, a wake skipped for a sync whose session then
        // failed left the ring silent for the whole stale period.
        if (!syncing.tryLock()) return
        if (measuring.isLocked) {
            // Started between the check above and the lock; it owns the link now.
            syncing.unlock()
            return
        }
        lastWakeAt[address] = now
        var flowing = false
        try {
            val client = clientFor(address)
            if (!client.isConnected) return
            idleJobs.remove(address)?.cancelAndJoin()
            val session = SyncSession(address, client, liveSink(address), clock)
            if (!session.authenticate()) {
                L.w("telemetry: authentication failed for $address")
                return
            }
            // 07 first: measured on a Gen 3 (FR05.010), d0 drew no answer in 6 s while 07 brought a
            // descriptor within a second. d0 stays as the fallback, being what other firmware is
            // documented to answer.
            for ((label, request) in listOf("07" to Opcodes.FETCH, "d0" to Opcodes.STATUS_QUERY)) {
                client.write(request)
                val d = awaitDescriptor(client, TELEMETRY_WAIT_MS)
                if (d != null) {
                    handleDescriptor(address, d)
                    L.i("telemetry flowing for $address after $label")
                    flowing = true
                    return
                }
            }
            L.w("telemetry: $address sent no state after 07 or d0")
        } finally {
            // Restarted before the lock goes, so a sync queued on it finds the loop to stop; and not
            // at all under a measurement, which would lose its frames to it.
            if (!measuring.isLocked) startIdleLoop(address)
            syncing.unlock()
            val nowMs = System.currentTimeMillis()
            if (!flowing &&
                !measuring.isLocked &&
                !settings.isQuietHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) &&
                nowMs - lastFallbackSyncAt > FALLBACK_SYNC_MIN_GAP_MS
            ) {
                // Bounded separately from the wake: a link that keeps dropping and coming back must
                // not turn into a sync on every reconnect.
                lastFallbackSyncAt = nowMs
                scope.launch { syncAll(force = true) }
            }
        }
    }

    /** Wait for a descriptor, answering heartbeats meanwhile so the link stays healthy. */
    private suspend fun awaitDescriptor(client: RingBleClient, timeoutMs: Long): Descriptor? =
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                val frame = client.incoming.receive()
                if (frame.isEmpty()) continue
                when (frame[0].toInt() and 0xff) {
                    Opcodes.RESP_HEARTBEAT -> client.write(Opcodes.HEARTBEAT_ACK)
                    Opcodes.RESP_DESCRIPTOR_QUERY, Opcodes.RESP_DESCRIPTOR_FETCH ->
                        Descriptor.parse(frame)?.let { return@withTimeoutOrNull it }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                // A measurement or sync owns the link while it runs, and reconnecting under it
                // tears the session down — which is exactly how a measurement came back empty.
                if (measuring.isLocked || syncing.isLocked) continue
                val now = System.currentTimeMillis()
                settings.rings.forEach { ring ->
                    val lastState = lastDescriptorAt[ring.address]
                    val quietFor = if (lastState == null) Long.MAX_VALUE else now - lastState
                    if (clientFor(ring.address).isConnected && quietFor > TELEMETRY_STALE_MS) {
                        val since = if (lastState == null) "since connecting" else "for ${quietFor / 1000}s"
                        L.d("watchdog: no state from ${ring.address} $since, waking it")
                        wakeTelemetry(ring.address)
                    }
                }
                settings.rings.forEach { ring ->
                    val client = clientFor(ring.address)
                    if (!client.isConnected && !client.backgroundConnectArmed) {
                        L.d("watchdog: ${ring.address} is down, reconnecting")
                        ensureConnected(ring.address)
                    }
                }
            }
        }
    }

    // --- actions ---------------------------------------------------------------------------------

    /**
     * Auto-pomiar tętna w tle (D-15).
     *
     * D-15 zakłada pomiar co 10–15 min, gdy pierścień jest w zasięgu, plus pomiar na żądanie.
     * Tutaj jest tylko ten pierwszy. Celowo korzysta z [measureNow], a nie z własnych komend:
     * pomiar zatrzymuje i przywraca pętlę idle, bierze locki i wysyła wyłącznie udokumentowane
     * `06 01 00` / `95 00 00` (R02 — żadnych nowych opcodów).
     *
     * Nie mierzy, gdy: pomiar/sync już trwa, pierścień jest na ładowarce, trwają godziny
     * ciszy, albo użytkownik wyłączył auto-pomiar w W3-min.
     */
    private fun startAutoHeartRate() {
        if (autoHrJob?.isActive == true) return
        autoHrJob = scope.launch {
            while (isActive) {
                delay(AUTO_HR_TICK_MS)
                val s = Settings(this@RingService)
                if (!s.autoHrEnabled) continue
                // Nocą pierścień sam mierzy tętno, HRV i SpO₂ do epok snu. Pomiar z apki dodaje
                // do tego tylko włączany co 2,5 min pomiar PPG — zużycie baterii pierścienia.
                if (s.isQuietHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))) continue
                if (liveActive) continue
                if (measuring.isLocked || syncing.isLocked) continue
                val now = System.currentTimeMillis()
                if (now - lastAutoHrAt < s.autoHrSeconds * 1000L) continue
                if (now < autoHrPausedUntil) continue

                // Etykieta „worn" nie jest warunkiem: po kwadransie na chłodnej dłoni gaśnie,
                // a wtedy pomiar jest właśnie potrzebny. Udany odczyt potwierdza palec i ją
                // przywraca, nieudany kończy się pauzą — pierwszą krótszą, potem dłuższą.
                val candidates = s.rings.filter { ring ->
                    val st = state.value.ringOrNull(ring.address)
                    AutoHrRules.eligible(
                        connected = clientFor(ring.address).isConnected,
                        onCharger = st?.onCharger == true,
                    )
                }
                val target = AutoHrRules.preferred(candidates) { ring ->
                    state.value.ringOrNull(ring.address)?.wear == WearState.WORN
                } ?: continue

                lastAutoHrAt = now
                L.d("auto HR: ${target.address}")
                val result = runCatching { measureNow(LiveMode.HEART_RATE, background = true) }
                    .onFailure { L.e("auto HR failed", it) }
                    .getOrNull()
                if (result == null) {
                    autoHrMisses = (autoHrMisses + 1).coerceAtMost(2)
                    autoHrPausedUntil = System.currentTimeMillis() + autoHrRetryDelayMs(autoHrMisses)
                } else {
                    autoHrMisses = 0
                    autoHrPausedUntil = 0L
                }
                RingStatusWidget.request(this@RingService)
            }
        }
    }

    /**
     * Tryb „live": tętno próbkowane co ~2 s przez wybrany czas.
     *
     * Protokół nie streaminguje tętna sam z siebie — trzeba go pollować, a `95 00 00` nie
     * częściej niż co ~2 s (to dolna granica, nie nasze ograniczenie). Dlatego live to seria
     * krótkich sesji pomiarowych (30 s + 5 s przerwy), a nie jedna nieskończona: przerwy
     * pozwalają pętli idle odetchnąć — w ich trakcie liczą się kroki i dochodzą deskryptory.
     *
     * W trakcie sesji (30 s) powiadomienia nie zabrzęczą pierścieniem, bo pomiar dzierżawi
     * kanał ramek. To świadomy kompromis trybu live — włączany ręcznie, na wybrany czas.
     */
    fun monitorLive(minutes: Int) {
        if (liveJob?.isActive == true) return
        liveActive = true
        liveJob = scope.launch {
            val until = System.currentTimeMillis() + minutes * 60_000L
            try {
                while (isActive && System.currentTimeMillis() < until) {
                    measureNow(LiveMode.HEART_RATE, LIVE_CHUNK_SECONDS)
                    delay(LIVE_GAP_MS)
                }
                state.value = state.value.copy(status = getString(R.string.service_live_finished))
            } finally {
                liveActive = false
            }
        }
    }

    fun stopLive() {
        liveJob?.cancel()
        liveJob = null
        liveActive = false
        state.value = state.value.copy(measuring = null, status = getString(R.string.service_live_stopped))
    }

    /**
     * Keep buzzing for as long as the phone rings.
     *
     * A notification is a fact to be told once; a ringing phone is a thing waiting to be answered,
     * and the ring is often the only part of it the wearer can feel. So this repeats until the call
     * is picked up or gives up, rather than announcing itself once and leaving.
     *
     * It is bounded anyway: no real call rings past [MAX_CALL_ALERT_MS], and if the end of the call
     * were ever missed the ring must not be left buzzing indefinitely.
     */
    private fun startCallAlert() {
        callAlertJob?.cancel()
        callAlertJob = scope.launch {
            val until = System.currentTimeMillis() + MAX_CALL_ALERT_MS
            while (isActive && System.currentTimeMillis() < until) {
                buzz(null, BuzzPattern.CALL)
                delay(CALL_ALERT_INTERVAL_MS)
            }
        }
    }

    private fun stopCallAlert() {
        callAlertJob?.cancel()
        callAlertJob = null
    }

    /**
     * How an alert feels on the finger.
     *
     * Built from repeats of the one vibrate command verified on this hardware rather than from the
     * protocol's pattern byte, of which only 0x01 has been confirmed here. Repetition is
     * distinguishable on a finger and cannot misfire on a ring whose firmware reads that byte
     * differently.
     */
    enum class BuzzPattern(val pulses: Int, val gapMs: Long) {
        NOTIFICATION(1, 0),
        CALL(3, 260),
    }

    suspend fun buzz(key: String?, pattern: BuzzPattern = BuzzPattern.NOTIFICATION) {
        val requestedAt = System.currentTimeMillis()
        if (key != null && !notificationBurst.allows(requestedAt)) {
            L.d("buzz skipped: burst budget spent ($key)")
            return
        }

        settings.rings.forEach { ring -> ensureConnected(ring.address) }

        val connected = settings.rings.filter { clientFor(it.address).isConnected }
        if (connected.isEmpty()) {
            L.w("buzz dropped: no ring connected")
            return
        }
        // Prefer rings that look worn; fall back to any that is merely not charging, so a ring
        // whose temperature has not arrived yet is not passed over.
        val notCharging = connected.filterNot { state.value.ringOrNull(it.address)?.onCharger == true }
        // By what the rings say now, not the held state: a ring just taken off keeps that for a
        // while, and would take the buzz from the one on the finger.
        val worn = WearRules.buzzTargets(notCharging, { repo.isWornNow(it.address) }, { repo.isJustOffCharger(it.address) })
        val targets = worn.ifEmpty { connected }

        if (System.currentTimeMillis() - requestedAt > STALE_BUZZ_MS) {
            L.w("buzz dropped: connecting took too long to still be useful")
            return
        }

        var delivered = false
        targets.forEach { ring ->
            val client = clientFor(ring.address)
            val ok = if (ring.canVibrate) {
                var any = false
                repeat(pattern.pulses) { pulse ->
                    if (client.writeReliably(Opcodes.VIBRATE)) any = true
                    if (pulse < pattern.pulses - 1) delay(pattern.gapMs)
                }
                any
            } else {
                // Only Gen 3 has a motor, but every generation has the Find-My-Ring LED — so an
                // older ring signals with light rather than saying nothing at all.
                blink(client)
            }
            if (ok) {
                delivered = true
                val how = if (ring.canVibrate) "buzz" else "blink"
                L.i("$how delivered to ${ring.shortName}${if (key != null) " ($key)" else ""}")
            } else {
                L.w("alert dropped: ${ring.shortName} did not accept the write")
            }
        }
        // Spend the budget only on a buzz the ring actually took: one that never arrived was not
        // felt, and must not silence the next notification.
        // Spend the budget only on a buzz the ring actually took: one that never arrived was not
        // felt, and must not silence the next notification.
        if (delivered && key != null) notificationBurst.spend()
    }

    /** Pulse the locator LED: the only signal a ring without a motor can give. */
    private suspend fun blink(client: RingBleClient): Boolean {
        if (!client.writeReliably(Opcodes.LED_ON)) return false
        delay(LED_ON_MS)
        // Best effort: the light times out on its own, so a failed off is not a failed alert.
        client.writeReliably(Opcodes.LED_OFF)
        return true
    }

    /**
     * Telefon odzyskał pierścień: nie czekać na kolejny cykl (do 6 godzin), tylko od razu ściągnąć
     * historię, którą pierścień zapisał bez połączenia.
     *
     * Wywoływane, gdy łącze jest już gotowe (po [onRingReady]). Sync następuje, gdy pierścień był
     * nieobecny co najmniej 5 minut, albo gdy to pierwszy kontakt od startu usługi, a ostatni sync
     * był ponad godzinę temu. Nocą (godziny ciszy) wolno tylko odczytać historię po dłuższej
     * nieobecności — to sam odczyt flash, bez pomiaru PPG. Krótkie zerwania nie syncują.
     */
    private fun maybeSyncAfterReconnect(address: String) {
        val now = System.currentTimeMillis()
        val away = lastReadyAt[address]?.let { now - it }
        lastReadyAt[address] = now
        if (syncing.isLocked || measuring.isLocked) return
        val quiet = settings.isQuietHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
        scope.launch {
            // Historia bywa starsza niż „ostatni sync": proces mógł zginąć albo ring był poza
            // zasięgiem. Wtedy sam powrót łącza jest okazją, nawet po krótkiej przerwie.
            val newest = runCatching {
                repo.newestCounter(address)?.let { clock.toEpochMillis(it) }
            }.getOrNull()
            val stale = staleHistoryWanted(now, settings.lastSyncAt, newest, quiet)
            if (!stale && !reconnectSyncWanted(away, now - settings.lastSyncAt, quiet)) return@launch
            L.i("ring $address is back (away ${away ?: "unknown"} ms): syncing now")
            syncAll(force = true)
        }
    }

    /** Sync poza zwykłym cyklem, gdy jest okazja: powrót łącza, zdjęcie z ładowarki. */
    private fun syncSoon(reason: String) {
        if (syncing.isLocked || measuring.isLocked) return
        if (System.currentTimeMillis() - settings.lastSyncAt < RECONNECT_SYNC_MIN_GAP_MS) return
        L.i("sync now: $reason")
        scope.launch { syncAll(force = true) }
    }

    /** Po nieudanym odczycie przy działającym łączu jedna spokojna próba za kilka minut. */
    private fun scheduleSyncRetry() {
        if (syncRetryPending) return
        syncRetryPending = true
        syncRetryJob = scope.launch {
            delay(SYNC_RETRY_MS)
            syncRetryPending = false
            // Udany sync w międzyczasie załatwił sprawę — nie budzimy pierścienia bez potrzeby.
            if (System.currentTimeMillis() - settings.lastSyncAt < SYNC_RETRY_MS) return@launch
            if (!syncing.isLocked && !measuring.isLocked) syncAll(force = true)
        }
    }

    /** Czy auto-sync może się teraz odbyć: poza godzinami ciszy i nie częściej niż co 6 godzin. */
    private fun shouldAutoSync(): Boolean {
        if (settings.isQuietHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))) return false
        return System.currentTimeMillis() - settings.lastSyncAt > MIN_SYNC_INTERVAL_MS
    }

    suspend fun syncAll(force: Boolean) {
        if (!force && !shouldAutoSync()) {
            L.d("sync skipped: outside the allowed window")
            return
        }
        syncing.withLock {
            // Queued behind another sync: that one may have just done what this was for.
            if (!force && !shouldAutoSync()) return@withLock
            if (measuring.isLocked) {
                L.d("sync skipped: a measurement has the link")
                return@withLock
            }
            state.value = state.value.copy(syncing = true, status = getString(R.string.service_syncing))
            var total = 0
            var attempted = 0
            var reached = 0
            try {
                for (ring in settings.rings) {
                    if (!ensureConnected(ring.address)) {
                        L.w("sync skipped for ${ring.shortName}: unreachable")
                        continue
                    }
                    attempted++
                    val epochs = syncOne(ring)
                    if (epochs != null) {
                        reached++
                        total += epochs
                    }
                }
                if (reached == 0) {
                    // Nie zapisuj „udanego" syncu, gdy żaden pierścień nie oddał historii:
                    // inaczej następna próba czeka godzinę, a widżet ma dziurę do następnego cyklu.
                    L.w("sync done: no ring reached")
                    state.value = state.value.copy(
                        status = getString(
                            if (attempted > 0) R.string.sync_failed else R.string.service_no_ring,
                        ),
                    )
                    // Łącze było, ale odczyt się nie udał (np. pierścień właśnie kończył
                    // pomiar). Spróbuj niedługo, zamiast czekać do następnej godziny.
                    if (attempted > 0) scheduleSyncRetry()
                    return@withLock
                }
                L.i("sync done: $total records from $reached ring(s)")
                settings.epochAnchor = clock.epoch()
                settings.epochCalibrated = clock.isCalibrated()
                settings.lastSyncAt = System.currentTimeMillis()
                rederivePending()
                state.value = state.value.copy(
                    status = resources.getQuantityString(R.plurals.service_synced, total, total),
                    lastSyncAt = settings.lastSyncAt,
                )
                if (settings.exportToHealthConnect) {
                    // Everything is already safe in the database; a Health Connect failure must not
                    // take the service down with it, nor skip the kinds after the one that failed.
                    try {
                        exportToHealthConnect()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        L.e("health connect export failed", e)
                    }
                }
                // Noc jest już w bazie — niech sama pojedzie na serwer (bez „Upload now").
                UploadWorker.afterSync(this)
            } finally {
                state.value = state.value.copy(syncing = false)
            }
        }
        // Widżet (wykresy, słupki snu) ma od razu pokazać nowe dane.
        RingStatusWidget.request(this)
    }

    /**
     * Re-judge the quarters that new epochs cover, by their pulse.
     *
     * After the rings' sessions, when their links are attended again — it can wait on a rebuild
     * holding the step store. What is pending is kept in settings until done, so a sync cut short
     * leaves it for the next.
     */
    private suspend fun rederivePending() {
        for (ring in settings.rings) {
            val counter = settings.pendingRederive(ring.address) ?: continue
            // Back far enough for an epoch's reach, the wear held across unsure readings, and the
            // quarter the epoch falls in.
            val from = clock.toEpochMillis(counter) - REDERIVE_MARGIN_MS
            try {
                stepStore.rederive(ring.address, from)
                settings.clearRederive(ring.address, counter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                L.e("step quarters not re-derived for ${ring.shortName}", e)
            }
        }
    }

    private suspend fun exportToHealthConnect() {
        val exported = exporter.exportAllPending(clock)
        val sleep = exporter.exportSleep(clock)
        val steps = exporter.migrateStepsIfPending() ?: exporter.exportSteps()
        val temperature = if (!settings.temperatureHourlyMigrated) {
            // Records written by earlier versions carry batch-derived ids and include
            // room-temperature readings; the hourly ones would sit on top of them. Once,
            // remove them and rewrite the history the new way.
            if (exporter.deleteExportedSkinTemperature()) {
                L.i("migrating skin temperature to hourly records")
                val n = exporter.exportTemperature(windowMillis = null)
                settings.temperatureHourlyMigrated = true
                n
            } else {
                exporter.exportTemperature()
            }
        } else {
            exporter.exportTemperature()
        }
        L.i("health connect export: $exported rows, $sleep sleep sessions, $steps step quarters, $temperature temperature hours")
    }

    /**
     * Drain one ring. Returns how many epochs landed, or null when the ring could not be read —
     * a null must not count as a successful sync, or the next attempt waits a whole cycle.
     */
    private suspend fun syncOne(ring: Ring): Int? {
        val client = clientFor(ring.address)
        sessionRing = ring.address
        val job = idleJobs.remove(ring.address)
        job?.cancelAndJoin()
        return try {
            val session = SyncSession(ring.address, client, liveSink(ring.address), clock)
            if (!session.authenticate()) {
                L.e("auth failed for ${ring.shortName}")
                return null
            }
            val epochBefore = clock.epoch()
            val stats = session.syncHistory()
            L.i("${ring.shortName}: ${stats.epochs} epochs, ${stats.pages} pages")
            // Saved now, not after every ring: the pulse is matched to readings through this
            // anchor, and the re-derivation that follows reads it from settings.
            settings.epochAnchor = clock.epoch()
            settings.epochCalibrated = clock.isCalibrated()
            if (clock.epoch() != epochBefore) {
                // Every epoch moved in time, so every pulse match stored so far is wrong.
                L.i("epoch anchor moved; step quarters will be rebuilt")
                settings.invalidateStepQuarters()
            }
            stats.epochs
        } finally {
            sessionRing = null
            delay(200)
            startIdleLoop(ring.address)
        }
    }

    /**
     * Take a reading right now, the way the vendor app's "measure" button does.
     *
     * The measurement owns the link while it runs — one consumer per frame channel — so the idle
     * loop is stopped first and restarted afterwards, exactly as a sync does. A reading is also
     * proof of a finger, so a successful one refreshes the wear state.
     */
    suspend fun measureNow(
        mode: LiveMode,
        durationSeconds: Int = LiveMeasurement.DEFAULT_DURATION_SECONDS,
        background: Boolean = false,
    ): Int? {
        val ring = settings.rings.firstOrNull { r ->
            clientFor(r.address).isConnected && state.value.ringOrNull(r.address)?.onCharger != true
        } ?: settings.rings.firstOrNull { clientFor(it.address).isConnected }

        if (ring == null) {
            state.value = state.value.copy(measuring = null, status = getString(R.string.service_no_ring))
            return null
        }
        if (!measuring.tryLock()) {
            L.d("measurement already running")
            return null
        }
        try {
            // A wake or sync has the link; two conversations on one channel would ruin both.
            if (syncing.isLocked) {
                state.value = state.value.copy(status = getString(R.string.service_waiting))
                val free = withTimeoutOrNull(MEASURE_WAIT_MS) { syncing.withLock { true } }
                if (free != true) {
                    state.value = state.value.copy(status = getString(R.string.service_sync_in_progress))
                    return null
                }
            }
            val client = clientFor(ring.address)
            idleJobs.remove(ring.address)?.cancelAndJoin()
            state.value = state.value.copy(
                measuring = Measuring(mode, ring.shortName, null, 0),
                status = getString(if (mode == LiveMode.SPO2) R.string.service_measuring_spo2 else R.string.service_measuring_hr),
            )
            L.i("live ${mode.name} measurement on ${ring.shortName}")

            val result = LiveMeasurement(client).measure(
                mode = mode,
                durationSeconds = durationSeconds,
                stillConnected = { client.isConnected },
            ) { sample ->
                state.value = state.value.copy(
                    measuring = Measuring(mode, ring.shortName, sample.value, sample.elapsedSeconds),
                )
                // Widget pokazuje tętno na bieżąco, także w trybie live (co ~2 s).
                RingStatusWidget.request(this@RingService)
            }

            if (result != null) {
                // Kontakt potwierdzony pomiarem, choć temperatura mogła mówić „stół".
                repo.noteWorn(ring.address)
                updateRing(ring.address) { it.copy(wear = WearState.WORN) }
                // Udany pomiar (także ręczny) zdejmuje pauzę po wcześniejszych nieudanych.
                autoHrMisses = 0
                autoHrPausedUntil = 0L
            }
            if (result != null && mode == LiveMode.HEART_RATE) {
                val at = System.currentTimeMillis()
                runCatching {
                    RingDatabase.get(this@RingService).dao()
                        .insertLiveHr(io.github.ringlink.data.LiveHrEntity(ring.address, at, result))
                    // Retencja: pomiary poza epokami trzymamy 30 dni.
                    RingDatabase.get(this@RingService).dao().pruneLiveHr(at - 30L * 86_400_000)
                }.onFailure { L.w("live HR not stored: $it") }
            }
            state.value = state.value.copy(
                measuring = null,
                lastMeasurement = result?.let { LastMeasurement(mode, it, System.currentTimeMillis()) }
                    ?: state.value.lastMeasurement,
                status = if (result != null) {
                    getString(
                        R.string.service_result,
                        getString(if (mode == LiveMode.SPO2) R.string.measure_spo2 else R.string.measure_heart_rate),
                        result.toString(),
                        if (mode == LiveMode.SPO2) "%" else " bpm",
                    )
                } else {
                    getString(R.string.service_no_reading)
                },
            )
            // Pomiar w tle nie jest komunikatem: linia stanu należy do łącza, a odczyt trafia
            // do serii tętna. Nieudany znaczy tylko, że dłoń się ruszała — nie „Brak odczytu”.
            if (background) updateConnectionStatus()
            L.i("live ${mode.name} result=$result")
            return result
        } finally {
            measuring.unlock()
            startIdleLoop(ring.address)
        }
    }

    /**
     * Blink every connected ring's locator LED, to find one that has been put down somewhere.
     *
     * Deliberately not restricted to worn rings: a ring you are looking for is by definition not on
     * your finger.
     */
    suspend fun findRing() {
        val connected = settings.rings.filter { clientFor(it.address).isConnected }
        if (connected.isEmpty()) {
            state.value = state.value.copy(status = getString(R.string.service_no_ring))
            return
        }
        state.value = state.value.copy(status = resources.getQuantityString(R.plurals.service_blinking, connected.size, connected.size))
        repeat(FIND_BLINKS) {
            connected.forEach { ring ->
                val client = clientFor(ring.address)
                client.writeReliably(Opcodes.LED_ON)
                // Gen 3 can buzz as well; on a ring without a motor the light is the whole signal.
                if (ring.canVibrate) client.writeReliably(Opcodes.VIBRATE)
            }
            delay(FIND_ON_MS)
            connected.forEach { clientFor(it.address).writeReliably(Opcodes.LED_OFF) }
            delay(FIND_OFF_MS)
        }
        state.value = state.value.copy(status = getString(R.string.service_connected))
    }

    /**
     * Rewrite everything this app has put into Health Connect.
     *
     * Sleep and steps are deleted first and recomputed over all of history: both are derived
     * rather than stored, and older versions derived them on a wrong basis. Recomputing only a
     * recent window — as this once did for sleep — would have deleted every older night outright.
     */
    private suspend fun reExport() {
        state.value = state.value.copy(status = getString(R.string.service_reexporting))
        val n = runCatching { exporter.reExportAll(clock) }
            .onFailure { L.e("re-export failed", it) }
            .getOrDefault(0)
        // Each derived kind is deleted immediately before it is rewritten, under the same gates as
        // the rewrite, so nothing is ever deleted that is not then written back.
        val (sleep, steps, temperature) = rewriteDerived(fresh = true)
        L.i("re-exported $n rows, $sleep sleep sessions, $steps step quarters, $temperature temperature hours")
        state.value = state.value.copy(status = getString(R.string.service_reexported, n.toString(), sleep.toString(), steps.toString()))
    }

    /**
     * Write sleep, steps and temperature for the whole history.
     *
     * With [fresh], what this app wrote before is removed first — needed when the way a kind is
     * derived has changed. Without it, records are only added or replaced in place by their ids.
     */
    private suspend fun rewriteDerived(fresh: Boolean): Triple<Int, Int, Int> {
        if (fresh && exporter.deleteExportedSleepSessions()) L.i("removed previously exported sleep sessions")
        val sleep = runCatching { exporter.exportSleep(clock, windowSeconds = null) }
            .onFailure { L.e("sleep export failed", it) }.getOrDefault(0)
        val steps = runCatching {
            // A rewrite on the new basis is the migration, whichever runs first.
            val migrated = if (fresh) null else exporter.migrateStepsIfPending()
            migrated ?: run {
                val deleted = fresh && exporter.deleteExportedSteps()
                if (deleted) L.i("removed previously exported steps")
                exporter.exportSteps(windowMillis = null).also { if (deleted) settings.stepsPhoneClockPending = false }
            }
        }.onFailure { L.e("steps export failed", it) }.getOrDefault(0)
        if (fresh && exporter.deleteExportedSkinTemperature()) L.i("removed previously exported skin temperature")
        val temperature = runCatching { exporter.exportTemperature(windowMillis = null) }
            .onFailure { L.e("temperature export failed", it) }.getOrDefault(0)
        return Triple(sleep, steps, temperature)
    }

    /** After a restore: everything waiting, plus the derived kinds over all of history. */
    private suspend fun exportHistory() {
        state.value = state.value.copy(status = getString(R.string.service_writing_history))
        val rows = runCatching { exporter.exportAllPending(clock) }
            .onFailure { L.e("history export failed", it) }.getOrDefault(0)
        val (sleep, steps, temperature) = rewriteDerived(fresh = false)
        L.i("history export: $rows rows, $sleep sleep sessions, $steps step quarters, $temperature temperature hours")
        state.value = state.value.copy(status = getString(R.string.service_history_written))
    }

    // --- state ------------------------------------------------------------------------------------

    /**
     * Rebuild the published ring list.
     *
     * Connection flags start false: the state flow is static and outlives the service, so carrying
     * the old values over would show a ring as connected when the process has just restarted and
     * holds no link at all.
     */
    private fun publishRings() {
        state.value = state.value.copy(
            rings = settings.rings.map { r ->
                val known = state.value.ringOrNull(r.address)
                RingState(r.address, r.name, connected = false, battery = known?.battery)
            },
        )
        updateNotification()
        RingStatusWidget.request(this)
    }

    /**
     * Linia stanu pod listą pierścieni mówi, co dzieje się z łączem.
     *
     * Wcześniej „Łączę z pierścieniem…" było ustawiane raz w [onCreate] i zostawało na ekranie
     * także po udanym połączeniu — jedyny tekst „Połączono" pojawiał się po „Znajdź".
     */
    private fun updateConnectionStatus() {
        val rings = state.value.rings
        state.value = state.value.copy(
            status = ConnectionStatusText.of(
                connected = rings.any { it.connected },
                hasRings = rings.isNotEmpty(),
                words = connectionWords,
            ),
        )
    }

    private fun updateRing(address: String, transform: (RingState) -> RingState) {
        val current = state.value.rings
        val existing = current.firstOrNull { it.address == address }
            ?: RingState(address, settings.rings.firstOrNull { it.address == address }?.name ?: address)
        state.value = state.value.copy(
            rings = (current.filterNot { it.address == address } + transform(existing))
                .sortedBy { it.address },
        )
        updateNotification()
        RingStatusWidget.request(this)
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.notice_channel_connection), NotificationManager.IMPORTANCE_MIN)
                    .apply { setShowBadge(false) },
            )
        }
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    /**
     * Keep the ongoing notification honest about what is actually reachable.
     *
     * This notification has to exist anyway — a foreground service requires one — so it may as well
     * be the status display. A ring that has quietly dropped off is otherwise invisible until a
     * notification fails to reach it, which is exactly the wrong moment to find out.
     */
    private fun updateNotification() {
        if (!notificationStarted) return
        val text = notificationText()
        // Deskryptor przychodzi co 30–60 s, ale prawie nic w powiadomieniu się nie zmienia:
        // system dostaje je ponownie tylko przy zmianie tekstu (wcześniej ~1000 razy na dobę).
        if (text == lastNotificationText) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(text)) }
            .onSuccess { lastNotificationText = text }
    }

    private fun notificationText(): Pair<String, String> = ServiceNoticeText.of(
        state.value.rings.map {
            ServiceNoticeText.Ring(it.name, it.connected, it.battery, it.onCharger, it.wear)
        },
        noticeWords,
    )

    /** Tekst ostatnio przekazany systemowi; bez zmiany powiadomienie nie jest wysyłane ponownie. */
    @Volatile
    private var lastNotificationText: Pair<String, String>? = null

    private fun buildNotification(text: Pair<String, String> = notificationText()): Notification {
        notificationStarted = true
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(text.first)
            .setContentText(text.second)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    data class RingState(
        val address: String,
        val name: String,
        val connected: Boolean = false,
        val battery: Int? = null,
        val onCharger: Boolean = false,
        /**
         * Judged from temperature, steps and the surroundings, not stated by the ring — see
         * [WearRules]. [WearState.UNKNOWN] means nothing has said either way, so no place is claimed.
         */
        val wear: WearState = WearState.UNKNOWN,
        val skinTemp: Double? = null,
        val info: DeviceInfo? = null,
        val caseBattery: Int? = null,
        val caseCharging: Boolean = false,
        /** The case's charge the last time this ring sat in it, kept after the ring is taken out. */
        val caseLastPercent: Int? = null,
        val caseLastSeenAt: Long? = null,
    ) {
        /** In the case right now, as opposed to merely remembered. */
        val docked: Boolean get() = caseBattery != null
        val shortName: String get() = name.substringAfterLast('-', name)
        val canVibrate: Boolean get() = Ring(address, name).canVibrate
    }

    /** A measurement in flight, so the UI can show the value settling. */
    data class Measuring(
        val mode: LiveMode,
        val ringName: String,
        val latest: Int?,
        val elapsedSeconds: Int,
    )

    data class LastMeasurement(val mode: LiveMode, val value: Int, val at: Long)

    data class State(
        val rings: List<RingState> = emptyList(),
        val measuring: Measuring? = null,
        val lastMeasurement: LastMeasurement? = null,
        val syncing: Boolean = false,
        val status: String = "",
        val lastSyncAt: Long = 0,
    ) {
        fun ringOrNull(address: String) = rings.firstOrNull { it.address == address }
    }

    companion object {
        const val ACTION_SYNC = "io.github.ringlink.SYNC"
        const val ACTION_REFRESH = "io.github.ringlink.REFRESH"
        const val ACTION_BUZZ = "io.github.ringlink.BUZZ"
        const val ACTION_STOP = "io.github.ringlink.STOP"
        const val ACTION_REEXPORT = "io.github.ringlink.REEXPORT"
        const val ACTION_EXPORT_HISTORY = "io.github.ringlink.EXPORT_HISTORY"
        const val ACTION_MEASURE = "io.github.ringlink.MEASURE"
        const val ACTION_LIVE = "io.github.ringlink.LIVE"
        const val ACTION_LIVE_STOP = "io.github.ringlink.LIVE_STOP"
        const val EXTRA_LIVE_MINUTES = "live_minutes"
        const val ACTION_FIND = "io.github.ringlink.FIND"
        const val EXTRA_MODE = "mode"
        const val MODE_SPO2 = "spo2"
        const val EXTRA_KEY = "key"

        private const val CHANNEL_ID = "ring_link"
        private const val NOTIFICATION_ID = 1
        private const val BATTERY_CHANNEL_ID = "ring_battery"
        private const val BATTERY_NOTIFICATION_ID = 100
        private const val KIND_LOW_BATTERY = 1
        private const val KIND_CHARGED = 2
        private const val KIND_CASE_LOW = 3

        /** A spare at least this full is worth suggesting as the one to swap to. */
        private const val SWAP_READY_PERCENT = 80

        /** How long to wait for the ring to answer a state request. */
        private const val TELEMETRY_WAIT_MS = 6_000L

        /**
         * Connected but silent for this long means the ring has stopped reporting. Descriptors
         * normally come every 30-60 s, so this is several missed ones, not one late one.
         */
        private const val TELEMETRY_STALE_MS = 3 * 60_000L
        private const val STATE_REQUEST_GAP_MS = 10_000L
        private const val MEASURE_WAIT_MS = 25_000L
        private const val STATE_REPLY_WAIT_MS = 3_000L
        /** Gaps between requests after a ring changes hands: at once, then as a finger warms it. */
        private val SETTLE_REQUESTS_MS = longArrayOf(0, 15_000, 30_000, 45_000, 90_000)
        private const val RSSI_EVERY_MS = 20_000L
        private const val REDERIVE_MARGIN_MS = 45 * 60_000L

        /** A sync used only to wake a silent ring, at most this often. */
        private const val FALLBACK_SYNC_MIN_GAP_MS = 30 * 60_000L
        /** Po nieudanym odczycie historii (łącze było) jedna ponowna próba za tyle. */
        private const val SYNC_RETRY_MS = 5 * 60_000L
        /**
         * Odstęp między zwykłymi auto-syncami. WorkManager chodzi co godzinę, więc zostawiamy
         * kilka minut zapasu na dryf i nieudane okno — inaczej każdy robot wypadałby tuż
         * przed upływem godziny i sync faktycznie szedłby co dwie.
         */
        private const val MIN_SYNC_INTERVAL_MS = 55 * 60_000L
        private const val STALE_BUZZ_MS = 15_000L
        private const val WATCHDOG_INTERVAL_MS = 45_000L
        /** Jak często pętla auto-pomiaru sprawdza, czy już czas (sam pomiar co N minut). */
        private const val AUTO_HR_TICK_MS = 60_000L
        /** Tryb live: długość jednej sesji pomiarowej i przerwa między nimi. */
        private const val LIVE_CHUNK_SECONDS = 30
        private const val LIVE_GAP_MS = 5_000L
        /** Gap between buzzes while the phone is ringing. */
        private const val CALL_ALERT_INTERVAL_MS = 3_000L

        /** A backstop, in case the end of a call is ever missed. */
        private const val MAX_CALL_ALERT_MS = 90_000L
        private const val LED_ON_MS = 400L
        private const val FIND_BLINKS = 6
        private const val FIND_ON_MS = 500L
        private const val FIND_OFF_MS = 400L

        @Volatile
        var instance: RingService? = null
            private set

        val state = MutableStateFlow(State())
        val observable: StateFlow<State> get() = state

        /** Get fresh state from the rings, starting the service if it is not there to do it. */
        fun refresh(context: Context, reason: String) {
            val running = instance
            when {
                running != null -> running.refreshStatus(reason)
                Settings(context).rings.isNotEmpty() ->
                    runCatching { start(context, ACTION_REFRESH) }.onFailure { L.w("could not start to refresh: $it") }
            }
        }

        fun start(context: Context, action: String? = null) {
            // Without it the service cannot go foreground as a connected device and takes the
            // whole app down with it — before the app could ask for the permission.
            if (Build.VERSION.SDK_INT >= 31 &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                L.w("service not started: Bluetooth permission not granted")
                return
            }
            val i = Intent(context, RingService::class.java).apply { this.action = action }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun measure(context: Context, spo2: Boolean) {
            val i = Intent(context, RingService::class.java).apply {
                action = ACTION_MEASURE
                if (spo2) putExtra(EXTRA_MODE, MODE_SPO2)
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        /** Tryb live: tętno co ~2 s przez [minutes] minut (patrz [monitorLive]). */
        fun startLive(context: Context, minutes: Int) {
            val i = Intent(context, RingService::class.java).apply {
                action = ACTION_LIVE
                putExtra(EXTRA_LIVE_MINUTES, minutes)
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun stopLive(context: Context) {
            val i = Intent(context, RingService::class.java).apply { action = ACTION_LIVE_STOP }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun buzzFor(context: Context, key: String) {
            val i = Intent(context, RingService::class.java).apply {
                action = ACTION_BUZZ
                putExtra(EXTRA_KEY, key)
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun listenerComponent(context: Context) = android.content.ComponentName(
            context, io.github.ringlink.trigger.RingNotificationListener::class.java,
        )
    }
}

/** Pierścień nieobecny tak długo = historia do ściągnięcia zaraz po powrocie łącza. */
private const val RECONNECT_AWAY_MIN_MS = 5 * 60_000L
/** Pierwszy kontakt od startu usługi: sync, jeśli ostatni był tak dawno temu. */
private const val RECONNECT_STALE_MS = 60 * 60_000L
/** Dwa synci nie idą jeden za drugim, nawet jeśli łącze skacze. */
private const val RECONNECT_SYNC_MIN_GAP_MS = 2 * 60_000L
/** Najnowsza epoka starsza niż tyle znaczy, że na wykresie będzie dziura. */
internal const val HISTORY_STALE_MS = 30 * 60_000L

/** Pierwsza porażka auto-pomiaru: szybka próba, zanim palec zdąży się rozgrzać. */
internal const val AUTO_HR_FIRST_MISS_BACKOFF_MS = 60_000L
/** Kolejne porażki: pierścień prawdopodobnie leży poza palcem, nie budzimy go co minutę. */
internal const val AUTO_HR_MISS_BACKOFF_MS = 5 * 60_000L

/** Pauza po [consecutiveMisses] nieudanych pomiarach z rzędu. */
internal fun autoHrRetryDelayMs(consecutiveMisses: Int): Long =
    if (consecutiveMisses <= 1) AUTO_HR_FIRST_MISS_BACKOFF_MS else AUTO_HR_MISS_BACKOFF_MS

/** Nocą sync dopiero po tak długiej nieobecności — bez PPG, tylko odczyt historii. */
private const val RECONNECT_QUIET_AWAY_MIN_MS = 30 * 60_000L

/**
 * Czy po odzyskaniu łącza od razu synchronizować historię.
 *
 * @param awayMs jak długo pierścień był nieobecny; null przy pierwszym kontakcie od startu usługi,
 *   gdy nieobecności nie da się zmierzyć
 * @param sinceSyncMs ile czasu minęło od ostatniej udanej synchronizacji
 * @param quiet czy trwają godziny ciszy; wtedy wolno tylko dłuższą przerwę odczytać z historii
 */
internal fun reconnectSyncWanted(awayMs: Long?, sinceSyncMs: Long, quiet: Boolean = false): Boolean {
    if (sinceSyncMs < RECONNECT_SYNC_MIN_GAP_MS) return false
    if (quiet) return awayMs != null && awayMs >= RECONNECT_QUIET_AWAY_MIN_MS
    // Pierwszy kontakt: nieobecność nieznana, więc liczy się wiek ostatniego synca.
    return if (awayMs == null) sinceSyncMs > RECONNECT_STALE_MS else awayMs >= RECONNECT_AWAY_MIN_MS
}

/**
 * Czy historia jest tak stara, że sam powrót łącza powinien ją ściągnąć — nawet po krótkiej
 * przerwie. Pierścień trzyma ponad dobę epok, więc [HISTORY_STALE_MS] to jeszcze nie ryzyko
 * utraty danych, tylko granica, po której wykres widżetu zaczyna mieć widoczną dziurę.
 *
 * W godzinach ciszy nie budzimy pierścienia bez potrzeby: tam liczy się tylko
 * [reconnectSyncWanted] (dłuższa nieobecność).
 */
internal fun staleHistoryWanted(
    nowMs: Long,
    lastSyncAt: Long,
    newestEpochAt: Long?,
    quiet: Boolean = false,
): Boolean {
    if (quiet) return false
    if (nowMs - lastSyncAt < RECONNECT_SYNC_MIN_GAP_MS) return false
    return newestEpochAt == null || nowMs - newestEpochAt > HISTORY_STALE_MS
}
