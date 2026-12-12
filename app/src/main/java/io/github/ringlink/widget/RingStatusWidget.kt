package io.github.ringlink.widget

import android.app.PendingIntent
import android.graphics.Bitmap
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.os.PowerManager
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import io.github.ringlink.L
import io.github.ringlink.R
import io.github.ringlink.ble.RingService
import io.github.ringlink.health.SleepDetector
import io.github.ringlink.health.SleepInput
import io.github.ringlink.protocol.LiveMode
import io.github.ringlink.data.AutonomicLoad
import io.github.ringlink.data.EpochEntity
import io.github.ringlink.data.LoadBucket
import io.github.ringlink.data.LoadDay
import io.github.ringlink.data.LoadEpoch
import io.github.ringlink.data.LoadTrend
import io.github.ringlink.data.LoadWeek
import io.github.ringlink.data.Spo2Rules
import io.github.ringlink.data.Stillness
import io.github.ringlink.data.RingDao
import io.github.ringlink.data.RingDatabase
import io.github.ringlink.data.Settings
import io.github.ringlink.data.StepAnalytics
import io.github.ringlink.data.StepStore
import io.github.ringlink.data.StoredQuarter
import io.github.ringlink.data.WearState
import io.github.ringlink.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A home-screen widget with each ring's charge and state and its charging case.
 *
 * Drawn by the app, not on a timer: the service asks for a redraw whenever a ring changes, a redraw
 * that would show the same words is skipped, and one is booked for the moment the words would
 * change on their own — a ring going quiet, an "… ago" moving on. The system's half-hourly update
 * covers the times the app is not running.
 */
class RingStatusWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.firstOrNull()?.let { id ->
            val opts = manager.getAppWidgetOptions(id)
            maxHeightDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
            maxWidthDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
        }
        val pending = goAsync()
        scope.launch {
            try {
                draw(context.applicationContext, force = true)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: android.os.Bundle) {
        maxHeightDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
        maxWidthDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
        request(context)
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val renderLock = Mutex()
        private val dirty = AtomicBoolean(false)
        @Volatile private var lastDrawn: List<String>? = null
        /** Kiedy widżet był faktycznie przerysowany — stąd liczy się przerwa do następnego. */
        @Volatile private var lastDrawnAt: Long? = null
        @Volatile private var dueJob: Job? = null
        /** Wysokość przydzielona przez launcher (dp); 0 = nieznana. */
        @Volatile private var maxHeightDp = 0
        @Volatile private var maxWidthDp = 0

        /** Bloki w kolejności ważności; wysokości muszą zgadzać się z layoutem. */
        private val BLOCKS = listOf(
            "sleep" to 84,
            "hr" to 104,
            "spo2" to 98,
            "hrv" to 98,
            "load" to 98,
            "steps" to 92,
        )

        private data class Row(val root: Int, val name: Int, val battery: Int, val status: Int, val case: Int, val line: Int)

        private val ROWS = listOf(
            Row(R.id.ring1, R.id.ring1_name, R.id.ring1_battery, R.id.ring1_status, R.id.ring1_case, R.id.ring1_line),
            Row(R.id.ring2, R.id.ring2_name, R.id.ring2_battery, R.id.ring2_status, R.id.ring2_case, R.id.ring2_line),
            Row(R.id.ring3, R.id.ring3_name, R.id.ring3_battery, R.id.ring3_status, R.id.ring3_case, R.id.ring3_line),
        )

        /** How soon a change is drawn: changes come in bursts, and one redraw covers a burst. */
        private const val SETTLE_MS = 2_000L

        /** A live HR reading this fresh is shown as current; older falls back to the latest epoch. */
        private const val HR_STALE_MS = 15 * 60_000L

        /** Jeden słupek obciążenia: dwie godziny — do dwunastu na dobę. */
        private const val LOAD_BUCKET_MS = 2 * 3_600_000L
        private const val BUCKET_MS = 15 * 60_000L
        /** Okno wykresu liczone co kwadrans: przez ten czas ten sam rysunek jest aktualny. */
        private const val CACHE_STEP_MS = 15 * 60_000L

        /** Ile nocy mieści się obok kafla kroków; cztery kafle to jeszcze czytelna szerokość. */
        private const val MAX_NIGHTS = 3

        /** Noce do kafli: tylko ostatnie [MAX_NIGHTS], ale średnia z całego tygodnia. */
        private data class SleepWeek(
            val labels: List<String>,
            val hours: List<Float>,
            val averageHours: Float,
            val nights: List<ComboChart.Night>,
        )

        /** Dane jednego odświeżenia: serie w koszykach 15 min + noce + kafelki snu. */
        private data class Charts(
            val from: Long,
            val to: Long,
            val hr: List<ComboChart.Point>,
            val spo2: List<ComboChart.Point>,
            /** Obciążenie: mediana koszyków 2 h; 1,0 = Twoja norma. */
            val loadBuckets: List<LoadBucket>,
            /** Średnia z dzisiejszych koszyków — linia ciągła na wykresie. */
            val loadAverage: Double?,
            /** Mediana ostatnich 7 dni i tydzień wcześniej — kafel trendu. */
            val weekLoad: LoadWeek?,
            /** Mediana każdego z siedmiu dni — mini-słupki na kaflu. */
            val loadDays: List<LoadDay>,
            val nights: List<ComboChart.Night>,
            val sleepLabels: List<String>,
            val sleepHours: List<Float>,
            /** Średnia z ostatnich siedmiu nocy — również tych, których kafle już się nie mieszczą. */
            val sleepAverageHours: Float,
            /** Kroki od północy, suma wszystkich pierścieni; null, gdy nie było jeszcze odczytu. */
            val stepsToday: Int?,
            val stepGoal: Int,
        )

        /**
         * Ask for a redraw soon. A request made while one is pending is covered by it; the flag is
         * cleared before the state is read, so a change landing during a redraw asks for another.
         */
        fun request(context: Context) {
            if (dirty.getAndSet(true)) return
            val app = context.applicationContext
            scope.launch {
                delay(SETTLE_MS)
                dirty.set(false)
                draw(app, force = false)
            }
        }

        private suspend fun draw(app: Context, force: Boolean) {
            try {
                // Zmiany idą seriami (próbka live co ~2 s): najczęściej co 5 s, a najświeższy
                // stan i tak trafia na ekran przy następnym rysowaniu.
                if (!force) delay(WidgetThrottle.waitBeforeRedraw(lastDrawnAt, System.currentTimeMillis()))
                val due = render(app, force)
                dueJob?.cancel()
                if (due != null) {
                    dueJob = scope.launch {
                        delay((due - System.currentTimeMillis()).coerceAtLeast(SETTLE_MS))
                        draw(app, force = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A widget is not worth the service it shares the process with.
                L.e("widget: redraw failed", e)
            }
        }

        /** Returns when the words drawn will next change by themselves, if they will. */
        private suspend fun render(context: Context, force: Boolean): Long? = renderLock.withLock {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, RingStatusWidget::class.java))
            if (ids.isEmpty()) return@withLock null
            // Nikt nie patrzy (ekran zgaszony): nie rysujemy, ale nie gubimy też żądania —
            // wracamy po dłuższej chwili, a włączenie ekranu prosi o rysowanie od razu.
            if (!force && !context.getSystemService(PowerManager::class.java).isInteractive) {
                return@withLock System.currentTimeMillis() + WidgetThrottle.SCREEN_OFF_RETRY_MS
            }
            val now = System.currentTimeMillis()
            val settings = Settings(context)
            val running = RingService.instance != null
            val words = RingTileWords.from(context.resources)
            val tiles = tiles(context, settings, running)
            val low = settings.lowBatteryPercent
            val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val drawn = listOf("running=$running", "night=$night") +
                tiles.map { t -> RingTileText.signature(t, low, now, words) }
            if (force || drawn != lastDrawn) {
                manager.updateAppWidget(
                    ids,
                    views(context, tiles, low, now, running, charts(context, settings, now), words),
                )
                lastDrawn = drawn
                lastDrawnAt = now
            }
            RingTileText.nextChange(tiles, now)
        }

        private suspend fun tiles(context: Context, settings: Settings, running: Boolean): List<RingTile> {
            val dao = RingDatabase.get(context).dao()
            // Only the service holds a link. Without it no ring is heard, however recent its row.
            val live = if (running) RingService.state.value else null
            val now = System.currentTimeMillis()
            // Live HR (D‑15): LastMeasurement nie niesie adresu pierścienia, więc świeży pomiar
            // liczy się tylko dla pierścienia głównego; pozostałe pokazują ostatnią epokę.
            val liveHr = live?.lastMeasurement
                ?.takeIf { it.mode == LiveMode.HEART_RATE && now - it.at <= HR_STALE_MS }
            val primary = settings.primaryAddress
            return settings.rings.take(ROWS.size).map { ring ->
                val latest = dao.latestDeviceStateNow(ring.address)
                val case = dao.latestCaseReading(ring.address)
                val state = live?.ringOrNull(ring.address)
                // Set only by a reading this run of the service has handled.
                val judged = state?.skinTemp != null
                // Dowód w którąkolwiek stronę; cisza w chłodnej dłoni nie mówi nic.
                val wearDecided = state?.wear == WearState.WORN || state?.wear == WearState.OFF
                val freshLive = if (ring.address.equals(primary, ignoreCase = true)) liveHr else null
                val epochHr = dao.latestHeartRate(ring.address)
                // Pomiar live z bazy: po restarcie usługi stan w pamięci jest pusty,
                // a ostatni pomiar wciąż jest w Room — bez tego widżet pokazywał „6 godz. temu".
                val storedLive = dao.latestLiveHr(ring.address)
                val latestHr = RingTileText.newestHr(
                    listOf(
                        freshLive?.let { it.value to it.at },
                        storedLive?.let { it.hr to it.at },
                        epochHr?.let { e ->
                            e.heartRate?.let { hr -> hr to (e.counter + settings.epochAnchor) * 1000L }
                        },
                    ),
                )
                RingTile(
                    name = settings.aliasFor(ring.address) ?: ring.shortName,
                    battery = latest?.batteryPercent ?: state?.battery,
                    connected = state?.connected == true,
                    charging = if (judged) state!!.onCharger else latest?.onCharger ?: false,
                    wearKnown = wearDecided,
                    worn = state?.wear == WearState.WORN,
                    lastSeenAt = latest?.recordedAt,
                    docked = latest?.caseBattery != null,
                    casePercent = case?.caseBattery,
                    casePlugged = case?.caseCharging == true,
                    caseSeenAt = case?.recordedAt,
                    // Najnowszy z trzech źródeł, nie „live, choćby był starszy od epoki".
                    hr = latestHr?.first,
                    hrAt = latestHr?.second,
                )
            }
        }

        private fun views(
            context: Context,
            tiles: List<RingTile>,
            low: Int,
            now: Long,
            running: Boolean,
            charts: Charts?,
            words: RingTileWords,
        ): RemoteViews {
            val full = fullViews(context, tiles, low, now, running, charts, words)
            if (Build.VERSION.SDK_INT < 31) return full
            // The launcher picks the larger layout that fits the widget's size.
            val rows = tiles.size.coerceAtLeast(1)
            return RemoteViews(
                mapOf(
                    SizeF(120f, 24f + 20f * rows) to compactViews(context, tiles, low, now, running, words),
                    SizeF(160f, 40f + 46f * rows) to full,
                ),
            )
        }

        private fun fullViews(
            context: Context,
            tiles: List<RingTile>,
            low: Int,
            now: Long,
            running: Boolean,
            charts: Charts?,
            words: RingTileWords,
        ): RemoteViews {
            val v = RemoteViews(context.packageName, R.layout.widget_ring_status)
            v.setViewVisibility(R.id.widget_empty, if (tiles.isEmpty()) View.VISIBLE else View.GONE)
            v.setTextViewText(R.id.widget_empty, context.getString(R.string.widget_no_ring))
            ROWS.forEachIndexed { i, row ->
                val t = tiles.getOrNull(i)
                if (t == null) {
                    v.setViewVisibility(row.root, View.GONE)
                    return@forEachIndexed
                }
                v.setViewVisibility(row.root, View.VISIBLE)
                v.setTextViewText(row.name, t.name)
                v.setTextViewText(row.battery, RingTileText.battery(t))
                setColor(context, v, row.battery, toneColor(RingTileText.tone(t, low, now)))
                // Bez usługi nie ma łącza: to musi być widać w linii pierścienia, bo widżet
                // nie ma już osobnego paska tytułu.
                val status = if (running) RingTileText.status(t, now, words) else context.getString(R.string.widget_not_running)
                val hr = RingTileText.hr(t, now, words)
                v.setTextViewText(row.status, if (hr == null || !running) status else "$status · $hr")
                val case = RingTileText.case(t, now, words)
                v.setViewVisibility(row.case, if (case == null) View.GONE else View.VISIBLE)
                v.setTextViewText(row.case, case ?: "")
            }
            v.setOnClickPendingIntent(android.R.id.background, openApp(context))
            v.setOnClickPendingIntent(R.id.widget_sync, syncNow(context))
            v.setContentDescription(R.id.widget_sync, context.getString(R.string.widget_sync))
            applyCharts(context, v, charts, tiles.size)
            return v
        }

        /** Zapamiętany wynik: ten sam, dopóki dane i okno (co 15 min) się nie zmienią. */
        private class ChartCache(val key: String?, val charts: Charts?)

        /** Bitmapy rysowane od nowa tylko dla innych danych, wysokości albo motywu. */
        private class BitmapCache(
            val charts: Charts?,
            val widthPx: Int,
            val heightPx: Int,
            val night: Int,
            val twoRows: Boolean,
            val sleep: Bitmap,
            /** Kafel obciążenia na całą szerokość; null w trybie jednego rzędu. */
            val tiles2: Bitmap?,
            val combo: Bitmap,
        )

        @Volatile private var chartCache: ChartCache? = null
        @Volatile private var bitmapCache: BitmapCache? = null
        /** Jedna instancja dla widżetu: kolejne rysowania nie tworzą nowych store'ów. */
        @Volatile private var stepStore: StepStore? = null

        private fun stepStore(context: Context): StepStore =
            stepStore ?: StepStore(RingDatabase.get(context).dao(), Settings(context))
                .also { stepStore = it }

        /**
         * Dane do widżetu: 12 h metryk w koszykach 15 min + kafelki snu + noce (tło).
         *
         * Koszyki, bo surowe pomiary są zaszumione (58→124 w ciągu dnia) — mediana i pasmo
         * min–max pokazują trend, nie sejsmograf. HRV i stres zostają punktami: są rzadkie.
         *
         * Tętno łączy dwa źródła: epoki (historia ściągana z pierścienia przy synccie) i pomiary
         * z auto-pomiaru (co 2,5 min, w bazie telefonu). Między syncami epok brakuje, więc bez
         * pomiarów z telefonu wykres miałby dziurę od ostatniego synca do teraz.
         *
         * Wynik jest zapamiętywany: dopóki dane i okno się nie zmienią, kolejne rysowanie nie
         * czyta historii ani nie liczy snu ponownie — tylko dwoma małymi zapytaniami sprawdza,
         * czy coś się zmieniło.
         */
        private suspend fun charts(context: Context, settings: Settings, now: Long): Charts? {
            val primary = settings.primaryAddress ?: return null
            val dao = RingDatabase.get(context).dao()
            // Wykres obejmuje dzisiaj od północy: „średnia dnia” musi dotyczyć tego samego dnia.
            val zone = ZoneId.systemDefault()
            val from = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                .atStartOfDay(zone).toInstant().toEpochMilli()
            val key = runCatching {
                val e = dao.epochStamp(primary)
                val l = dao.liveHrStamp(primary)
                val s = dao.stepStamp()
                "${e.n}|${e.newest}|${l.n}|${l.newest}|${s.n}|${s.newest}|${now / CACHE_STEP_MS}|" +
                    "${settings.epochAnchor}|${settings.sleepTargetMinutes}|${settings.stepGoal}"
            }.getOrNull()
            chartCache?.takeIf { it.key == key }?.let { return it.charts }

            val charts = runCatching { computeCharts(dao, settings, primary, now, from, stepStore(context)) }
                .onFailure { L.w("widget: charts not computed: $it") }
                .getOrNull()
            chartCache = ChartCache(key, charts)
            return charts
        }

        private suspend fun computeCharts(
            dao: RingDao,
            settings: Settings,
            primary: String,
            now: Long,
            from: Long,
            steps: StepStore,
        ): Charts? {
            val epochs = dao.epochsForRingSince(primary, from / 1000 - settings.epochAnchor)

            fun ts(e: EpochEntity) = (e.counter + settings.epochAnchor) * 1000L

            // 15 dni: 14 dni normy (kończące się 12 h temu), bieżący tydzień i poprzedni do
            // strzałki trendu. Baza i ocena liczą się z tych samych, sprawdzonych odczytów.
            fun loadEpoch(e: EpochEntity) = LoadEpoch(ts(e), e.heartRate, e.hrvRmssd, e.confidence, e.motionSum)
            val recentFrom = now - (AutonomicLoad.BASELINE_DAYS + 1) * 86_400_000L
            val recent = dao.epochsForRingSince(primary, recentFrom / 1000 - settings.epochAnchor)
            val stillMax = Stillness.max(recent.map { it.motionSum })

            // SpO₂ tylko z dobrych, nieruchomych epok: 87% przy confidence 2 i ruchu 175 to
            // artefakt, a nie saturacja. Prawdziwy dołek nocny (79%, confidence 9–10) zostaje.
            val spo2Raw = if (stillMax == null) emptyList() else epochs.mapNotNull { e ->
                val value = e.spo2 ?: return@mapNotNull null
                if (!Spo2Rules.usable(e.confidence, e.motionSum, stillMax)) return@mapNotNull null
                ts(e) to value.toFloat()
            }

            // Pomiary tętna z telefonu trafiają do tych samych koszyków co epoki.
            val live = dao.liveHrSince(primary, from)
            val hrRaw = epochs.mapNotNull { e -> e.heartRate?.let { ts(e) to it.toFloat() } } +
                live.map { it.at to it.hr.toFloat() }

            val hr = bucket(hrRaw, BUCKET_MS)
            val spo2 = bucket(spo2Raw, BUCKET_MS)

            val normFrom = now - AutonomicLoad.BASELINE_DAYS * 86_400_000L
            val normTo = now - AutonomicLoad.BASELINE_END_HOURS * 3_600_000L
            val baseline = AutonomicLoad.baseline(
                recent.filter { ts(it) in normFrom until normTo }.map { loadEpoch(it) },
            )
            val loadSamples = baseline?.let { b ->
                AutonomicLoad.samples(recent.map { loadEpoch(it) }, b)
            } ?: emptyList()
            val loadBuckets = AutonomicLoad.buckets(loadSamples, from, LOAD_BUCKET_MS)
            val loadAverage = AutonomicLoad.dayAverage(loadBuckets)
            val weekLoad = AutonomicLoad.week(loadSamples, now)

            // Siedem lokalnych dób do mini-słupków; granice liczone jawnie, więc zmiana czasu
            // nie przesuwa słupków o godzinę.
            val zone = ZoneId.systemDefault()
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val daySpans = (6 downTo 0).map { back ->
                val day = today.minusDays(back.toLong())
                day.atStartOfDay(zone).toInstant().toEpochMilli() to
                    day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            }
            val loadDays = AutonomicLoad.days(loadSamples, daySpans)

            val week = sleepWeek(dao, primary, settings, now)
            val stepsToday = stepsToday(dao, steps, now)
            if (epochs.isEmpty() && live.isEmpty() && week.hours.isEmpty() && stepsToday == null) return null
            return Charts(
                from = from, to = now,
                hr = hr, spo2 = spo2,
                loadBuckets = loadBuckets, loadAverage = loadAverage, weekLoad = weekLoad,
                loadDays = loadDays,
                nights = week.nights,
                sleepLabels = week.labels, sleepHours = week.hours,
                sleepAverageHours = week.averageHours,
                stepsToday = stepsToday, stepGoal = settings.stepGoal,
            )
        }

        /**
         * Kroki od północy, suma wszystkich pierścieni — ta sama liczba, co na zakładce Kroki.
         *
         * Najpierw dociągamy końcówkę kwartałów: tabela jest aktualizowana po syncu, ale widżet
         * może być pierwszym, który zajrzy po dłuższej przerwie. Gdy wszystko jest bieżące, to
         * tylko kilka tanich zapytań.
         */
        private suspend fun stepsToday(dao: RingDao, store: StepStore, now: Long): Int? {
            runCatching { store.refresh(now) }
                .onFailure { L.w("widget: steps not refreshed: $it") }
            val zone = ZoneId.systemDefault()
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val from = today.atStartOfDay(zone).toInstant().toEpochMilli()
            val rows = runCatching { dao.stepQuartersBetween(from, now) }.getOrDefault(emptyList())
            if (rows.isEmpty()) return null
            val merged = StepAnalytics.merge(
                rows.map { StoredQuarter(it.ringId, it.startMillis, it.steps, it.worn) },
            )
            val day = StepAnalytics.daily(merged, today, today, zone, today = today).single()
            return if (day.heard) day.steps else null
        }

        /** Mediana + min/max w koszykach — pasmo zamiast surowego szumu. */
        private fun bucket(points: List<Pair<Long, Float>>, bucketMs: Long): List<ComboChart.Point> =
            points.groupBy { it.first / bucketMs }
                .toSortedMap()
                .map { (k, v) ->
                    val values = v.map { it.second }.sorted()
                    ComboChart.Point(
                        t = k * bucketMs + bucketMs / 2,
                        v = values[values.size / 2],
                        lo = values.first(),
                        hi = values.last(),
                    )
                }

        /**
         * Sen: kafelki ostatnich [MAX_NIGHTS] nocy (data, godziny), średnia z 7 nocy do tytułu
         * i zakresy wszystkich nocy do cieniowania wykresu.
         *
         * Liczą się tylko noce (patrz [SleepDetector.isNight]). Drzemka w ciągu dnia, doliczona do
         * nocy z tego samego dnia, zawyżała kafelek: 7,9 h snu i 2,9 h wieczornego odpoczynku
         * pokazywały się jako 10,8 h.
         */
        private suspend fun sleepWeek(
            dao: io.github.ringlink.data.RingDao,
            ringId: String,
            settings: Settings,
            now: Long,
        ): SleepWeek {
            val from = (now / 1000 - settings.epochAnchor) - 8 * 86_400L
            val epochs = runCatching { dao.epochsForRingSince(ringId, from) }.getOrDefault(emptyList())
            if (epochs.isEmpty()) return SleepWeek(emptyList(), emptyList(), 0f, emptyList())

            val periods = SleepDetector.detect(
                epochs.map { SleepInput(it.counter, it.heartRate, it.motionSum) },
            ).filter { SleepDetector.isNight(it, settings.epochAnchor) }
            val dayFmt = java.text.SimpleDateFormat("dd.MM", Locale.getDefault())
            val byNight = linkedMapOf<String, Float>()
            val nights = ArrayList<ComboChart.Night>()
            periods.forEach { p ->
                val start = (p.startCounter + settings.epochAnchor) * 1000L
                val end = (p.endCounter + settings.epochAnchor) * 1000L
                if (end > now) return@forEach
                nights += ComboChart.Night(start, end)
                val hours = p.seconds / 3600f
                if (hours < 1f) return@forEach
                val key = dayFmt.format(java.util.Date(end))
                byNight[key] = (byNight[key] ?: 0f) + hours
            }
            val last7 = byNight.entries.toList().takeLast(7)
            // Średnia z tygodnia, choć kafli mieści się tylko [MAX_NIGHTS] — inaczej po
            // zmniejszeniu liczby kafli „śr.” skakałaby z każdą nową nocą.
            val average = if (last7.isEmpty()) 0f else last7.map { it.value }.average().toFloat()
            val shown = last7.takeLast(MAX_NIGHTS)
            return SleepWeek(shown.map { it.key }, shown.map { it.value }, average, nights)
        }

        private fun applyCharts(context: Context, v: RemoteViews, charts: Charts?, rows: Int = 1) {
            v.setViewVisibility(R.id.widget_charts, if (charts == null) View.GONE else View.VISIBLE)
            if (charts == null) return

            // Kafelki: sen (do trzech nocy) + zawsze kafel kroków, gdy tylko są jakieś dane.
            val tilesVisible = charts.sleepHours.isNotEmpty() || charts.stepsToday != null ||
                charts.weekLoad != null
            v.setViewVisibility(R.id.chart_sleep, if (tilesVisible) View.VISIBLE else View.GONE)

            // Drugi rząd tylko na tyle wysokiego widżetu, żeby wykres jeszcze oddychał.
            // Na niskim obciążenie wraca do pierwszego rzędu (pięć kafli).
            val twoRows = WidgetSpace.twoTileRows(maxHeightDp, rows, tilesVisible)
            v.setViewVisibility(R.id.chart_tiles2, if (twoRows) View.VISIBLE else View.GONE)

            // Jeden wykres zbiorczy wypełniający resztę wysokości. Odejmowane są: linie
            // pierścieni, kafelki snu i wewnętrzne odstępy układu (po 12 dp z każdej strony).
            val wDp = (if (maxWidthDp > 0) maxWidthDp else 360) - 24
            val availableDp = WidgetSpace.availableDp(
                maxHeightDp, rows,
                tileRows = if (!tilesVisible) 0 else if (twoRows) 2 else 1,
            )
            val comboVisible = availableDp >= 200
            v.setViewVisibility(R.id.chart_combo, if (comboVisible) View.VISIBLE else View.GONE)
            val density = context.resources.displayMetrics.density
            val widthPx = (wDp * density).toInt().coerceIn(320, ComboChart.W)
            val heightPx = if (comboVisible) (availableDp * density).toInt().coerceIn(260, 2400) else 0
            val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK

            // Te same dane, wysokość i motyw: bitmapy są gotowe, nie rysujemy ich ponownie.
            val cached = bitmapCache?.takeIf {
                it.charts === charts && it.widthPx == widthPx && it.heightPx == heightPx &&
                    it.night == night && it.twoRows == twoRows
            }
            val bitmaps = cached
                ?: renderCharts(context, charts, widthPx, heightPx, night, twoRows).also { bitmapCache = it }

            if (tilesVisible) v.setImageViewBitmap(R.id.chart_sleep, bitmaps.sleep)
            bitmaps.tiles2?.let { v.setImageViewBitmap(R.id.chart_tiles2, it) }
            if (comboVisible) v.setImageViewBitmap(R.id.chart_combo, bitmaps.combo)
        }

        private fun renderCharts(
            context: Context,
            charts: Charts,
            widthPx: Int,
            heightPx: Int,
            night: Int,
            twoRows: Boolean,
        ): BitmapCache {
            val target = Settings(context).sleepTargetMinutes / 60.0
            val avg = charts.sleepAverageHours.toDouble()
            val deficit = (target - avg).coerceAtLeast(0.0)
            // Tytuł w dwóch wariantach: deficyt albo cel osiągnięty — w języku telefonu.
            // Bez żadnej nocy nie ma czego średnicować: zostaje sam kafel kroków.
            val title = if (charts.sleepHours.isEmpty()) null else if (deficit > 0.05) {
                context.getString(R.string.widget_sleep_title_deficit, one(avg), one(deficit), target.toInt().toString())
            } else {
                context.getString(R.string.widget_sleep_title_met, one(avg), target.toInt().toString())
            }
            // Kafel obciążenia 7 dni: mediana + strzałka wobec poprzedniego tygodnia.
            // Strzałka pojawia się tylko wtedy, gdy jest z czym porównać.
            val weekLoad = charts.weekLoad
            val loadTrend = weekLoad?.let { AutonomicLoad.trend(it.median, it.previous) }
            val loadArrow = when (loadTrend) {
                LoadTrend.UP -> "↑"
                LoadTrend.DOWN -> "↓"
                LoadTrend.FLAT -> "→"
                null -> null
            }
            val loadArrowColor = when (loadTrend) {
                LoadTrend.UP -> context.getColor(R.color.widget_low)
                LoadTrend.DOWN -> context.getColor(R.color.widget_charging)
                else -> context.getColor(R.color.widget_dim)
            }
            val sleep = Sparkline.renderSleepTiles(
                charts.sleepLabels, charts.sleepHours, target.toFloat(), title,
                context.getColor(R.color.widget_charging),
                context.getColor(R.color.chart_hrv),
                context.getColor(R.color.widget_low),
                context.getColor(R.color.widget_text),
                context.getColor(R.color.widget_dim),
                stepsToday = charts.stepsToday,
                stepGoal = charts.stepGoal,
                stepsTitle = context.getString(R.string.widget_steps_tile),
                stepColor = context.getColor(R.color.widget_steps),
                stepMetColor = context.getColor(R.color.widget_steps_goal),
                loadText = if (twoRows) null else weekLoad?.let {
                    String.format(Locale.getDefault(), "%.2f", it.median) + "×"
                },
                loadArrow = if (twoRows) null else loadArrow,
                loadArrowColor = loadArrowColor,
                loadTitle = context.getString(R.string.widget_load7_tile),
                loadColor = context.getColor(R.color.chart_load),
            )

            // Drugi rząd: obciążenie na całą szerokość z siedmioma mini-słupkami dni.
            val loadRow = if (twoRows && weekLoad != null) {
                Sparkline.renderLoadTile(
                    title = context.getString(R.string.widget_load7_tile),
                    value = String.format(Locale.getDefault(), "%.2f", weekLoad.median) + "×",
                    arrow = loadArrow,
                    arrowColor = loadArrowColor,
                    days = charts.loadDays.map { it.median?.toFloat() },
                    color = context.getColor(R.color.chart_load),
                    textColor = context.getColor(R.color.widget_text),
                    dimColor = context.getColor(R.color.widget_dim),
                )
            } else {
                null
            }

            val strips = ArrayList<ComboChart.Strip>()
            if (charts.hr.size >= 1) strips += ComboChart.Strip(
                context.getString(
                    R.string.widget_hr_strip,
                    charts.hr.minOf { it.lo ?: it.v }.toInt().toString(),
                    charts.hr.maxOf { it.hi ?: it.v }.toInt().toString(),
                ),
                context.getColor(R.color.chart_hr), ComboChart.Mode.BAND, charts.hr,
            )
            if (charts.spo2.size >= 1) strips += ComboChart.Strip(
                context.getString(
                    R.string.widget_spo2_strip,
                    charts.spo2.minOf { it.lo ?: it.v }.toInt().toString(),
                    charts.spo2.maxOf { it.hi ?: it.v }.toInt().toString(),
                ),
                context.getColor(R.color.chart_spo2), ComboChart.Mode.BAND, charts.spo2,
            )
            // Obciążenie: słupki 2 h, średnia dnia (ciągła) i norma 1,00× (przerywana).
            // Bez bazy nie ma czego liczyć — pasek znika zamiast pokazywać zero.
            charts.loadAverage?.let { average ->
                strips += ComboChart.Strip(
                    context.getString(
                        R.string.widget_load_strip,
                        String.format(Locale.getDefault(), "%.2f", average),
                    ),
                    context.getColor(R.color.chart_load),
                    ComboChart.Mode.BARS,
                    charts.loadBuckets.map { ComboChart.Point(it.at, it.load.toFloat()) },
                    listOf(
                        ComboChart.Ref(average.toFloat(), context.getColor(R.color.chart_load), dashed = false),
                        ComboChart.Ref(1f, context.getColor(R.color.widget_dim), dashed = true),
                    ),
                )
            }

            val combo = if (heightPx > 0) {
                ComboChart.render(
                    strips, charts.from, charts.to, charts.nights,
                    context.getColor(R.color.widget_text),
                    context.getColor(R.color.widget_dim),
                    widthPx,
                    heightPx,
                )
            } else {
                Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }
            return BitmapCache(charts, widthPx, heightPx, night, twoRows, sleep, loadRow, combo)
        }

        private fun one(v: Double): String =
            String.format(Locale.US, "%.1f", v).replace('.', ',')

        private fun compactViews(
            context: Context,
            tiles: List<RingTile>,
            low: Int,
            now: Long,
            running: Boolean,
            words: RingTileWords,
        ): RemoteViews {
            val v = RemoteViews(context.packageName, R.layout.widget_ring_status_compact)
            v.setViewVisibility(R.id.widget_empty, if (tiles.isEmpty()) View.VISIBLE else View.GONE)
            v.setTextViewText(R.id.widget_empty, context.getString(R.string.widget_no_ring))
            ROWS.forEachIndexed { i, row ->
                val t = tiles.getOrNull(i)
                v.setViewVisibility(row.line, if (t == null) View.GONE else View.VISIBLE)
                if (t == null) return@forEachIndexed
                val line = SpannableStringBuilder()
                line.append(t.name, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                line.append("  ")
                val tone = RingTileText.tone(t, low, now)
                val battery = RingTileText.battery(t)
                if (tone == BatteryTone.LOW || tone == BatteryTone.CHARGING) {
                    // Spans carry a fixed colour, so only the two tones that read on either theme.
                    val color = if (tone == BatteryTone.LOW) SPAN_LOW else SPAN_CHARGING
                    line.append(battery, ForegroundColorSpan(color), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    line.append(battery, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (running) {
                    line.append("  ").append(RingTileText.status(t, now, words))
                    RingTileText.hr(t, now, words)?.let { line.append(" · ").append(it) }
                    RingTileText.case(t, now, words)?.let { line.append(" · ").append(it) }
                } else {
                    line.append("  ").append(context.getString(R.string.widget_not_running))
                }
                v.setTextViewText(row.line, line)
            }
            v.setOnClickPendingIntent(android.R.id.background, openApp(context))
            return v
        }

        private fun toneColor(tone: BatteryTone) = when (tone) {
            BatteryTone.LOW -> R.color.widget_low
            BatteryTone.CHARGING -> R.color.widget_charging
            BatteryTone.NORMAL -> R.color.widget_text
            BatteryTone.UNKNOWN -> R.color.widget_dim
        }

        private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** The refresh icon asks the running service to drain the ring's history now. */
        private fun syncNow(context: Context): PendingIntent = PendingIntent.getService(
            context, 1,
            Intent(context, RingService::class.java).setAction(RingService.ACTION_SYNC),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /**
         * By resource where the launcher can resolve it, so the colours follow its light or dark
         * theme. Older launchers get the colour as it is now; the theme is part of what decides a
         * redraw, so a switch is redrawn.
         */
        private fun setColor(context: Context, v: RemoteViews, id: Int, color: Int) {
            if (Build.VERSION.SDK_INT >= 31) {
                v.setColorStateList(id, "setTextColor", color)
            } else {
                v.setTextColor(id, context.getColor(color))
            }
        }

        private const val SPAN_LOW = 0xFFE53935.toInt()
        private const val SPAN_CHARGING = 0xFF43A047.toInt()
    }
}
