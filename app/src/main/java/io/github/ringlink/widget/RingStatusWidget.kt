package io.github.ringlink.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.os.PowerManager
import android.text.format.DateFormat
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
import io.github.ringlink.protocol.LiveMode
import io.github.ringlink.data.EpochEntity
import io.github.ringlink.data.RingDatabase
import io.github.ringlink.data.Settings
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

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_REFRESH) {
            RingService.refresh(context, "widget")
            // "↻" = zapytaj pierścienie teraz: odśwież stan i zmierz tętno na żądanie (D‑15).
            RingService.measure(context, spo2 = false)
            request(context)
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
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
        request(context)
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val renderLock = Mutex()
        private val dirty = AtomicBoolean(false)
        @Volatile private var lastDrawn: List<String>? = null
        @Volatile private var dueJob: Job? = null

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

        /** Wykresy w widżecie pokazują ostatnie tyle godzin. */
        private const val CHART_HOURS = 12L

        /** Gotowe do wstawienia wykresy: wartości + podpis. */
        /** Serie do wykresów: (czas w ms, wartość). */
        private data class Charts(
            val hr: List<Pair<Long, Float>>,
            val spo2: List<Pair<Long, Float>>,
            val rr: List<Pair<Long, Float>>,
            val steps: List<Pair<Long, Float>>,
            val stepsTotal: Int,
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
            // Nobody is looking. The screen coming on asks for a redraw, and for fresh state.
            if (!force && !context.getSystemService(PowerManager::class.java).isInteractive) return@withLock null
            val now = System.currentTimeMillis()
            val settings = Settings(context)
            val running = RingService.instance != null
            val tiles = tiles(context, settings, running)
            val low = settings.lowBatteryPercent
            val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val asOf = tiles.mapNotNull { it.lastSeenAt }.maxOrNull()
            val title = context.getString(R.string.app_name) +
                (asOf?.let { " · " + DateFormat.getTimeFormat(context).format(Date(it)) } ?: "")
            val words = listOf("running=$running", "night=$night", title) + tiles.map { t ->
                listOf(t.name, RingTileText.battery(t), RingTileText.status(t, now), RingTileText.case(t, now), RingTileText.tone(t, low, now))
                    .joinToString("|")
            }
            if (force || words != lastDrawn) {
                manager.updateAppWidget(ids, views(context, tiles, low, now, running, title, charts(context, settings, now)))
                lastDrawn = words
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
                val freshLive = if (ring.address.equals(primary, ignoreCase = true)) liveHr else null
                val epochHr = dao.latestHeartRate(ring.address)
                RingTile(
                    name = ring.shortName,
                    battery = latest?.batteryPercent ?: state?.battery,
                    connected = state?.connected == true,
                    charging = if (judged) state!!.onCharger else latest?.onCharger ?: false,
                    wearKnown = judged,
                    worn = state?.worn == true,
                    lastSeenAt = latest?.recordedAt,
                    docked = latest?.caseBattery != null,
                    casePercent = case?.caseBattery,
                    casePlugged = case?.caseCharging == true,
                    caseSeenAt = case?.recordedAt,
                    hr = freshLive?.value ?: epochHr?.heartRate,
                    hrAt = freshLive?.at ?: epochHr?.let { (it.counter + settings.epochAnchor) * 1000L },
                )
            }
        }

        private fun views(context: Context, tiles: List<RingTile>, low: Int, now: Long, running: Boolean, title: String, charts: Charts?): RemoteViews {
            val full = fullViews(context, tiles, low, now, running, title, charts)
            if (Build.VERSION.SDK_INT < 31) return full
            // The launcher picks the larger layout that fits the widget's size.
            val rows = tiles.size.coerceAtLeast(1)
            return RemoteViews(
                mapOf(
                    SizeF(120f, 24f + 20f * rows) to compactViews(context, tiles, low, now, running),
                    SizeF(160f, 40f + 46f * rows) to full,
                ),
            )
        }

        private fun fullViews(context: Context, tiles: List<RingTile>, low: Int, now: Long, running: Boolean, title: String, charts: Charts?): RemoteViews {
            val v = RemoteViews(context.packageName, R.layout.widget_ring_status)
            v.setTextViewText(R.id.widget_title, if (running) title else NOT_RUNNING)
            v.setOnClickPendingIntent(R.id.widget_refresh, refresh(context))
            setColor(context, v, R.id.widget_title, if (running) R.color.widget_dim else R.color.widget_low)
            v.setViewVisibility(R.id.widget_empty, if (tiles.isEmpty()) View.VISIBLE else View.GONE)
            v.setTextViewText(R.id.widget_empty, NO_RING)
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
                val status = RingTileText.status(t, now)
                val hr = RingTileText.hr(t, now)
                v.setTextViewText(row.status, if (hr == null) status else "$status · $hr")
                val case = RingTileText.case(t, now)
                v.setViewVisibility(row.case, if (case == null) View.GONE else View.VISIBLE)
                v.setTextViewText(row.case, case ?: "")
            }
            v.setOnClickPendingIntent(android.R.id.background, openApp(context))
            applyCharts(context, v, charts)
            return v
        }

        /**
         * Serie do wykresów z ostatnich [CHART_HOURS] godzin.
         *
         * Wszystko, co pierścień realnie mierzy: tętno, SpO₂, oddechy (epoki 0x4c) i kroki
         * (deskryptory). Ciśnienia nie ma — producent je modeluje, nie mierzy (patrz docs).
         */
        private suspend fun charts(context: Context, settings: Settings, now: Long): Charts? {
            val primary = settings.primaryAddress ?: return null
            val dao = RingDatabase.get(context).dao()
            val fromCounter = (now / 1000 - settings.epochAnchor) - CHART_HOURS * 3600
            val epochs = dao.epochsForRingSince(primary, fromCounter)

            fun series(sel: (EpochEntity) -> Int?): List<Pair<Long, Float>> =
                epochs.mapNotNull { e ->
                    sel(e)?.let { (e.counter + settings.epochAnchor) * 1000L to it.toFloat() }
                }

            val hr = series { it.heartRate }
            if (hr.size < 2) return null
            val spo2 = series { it.spo2 }
            val rr = epochs.mapNotNull { e ->
                e.respiratoryRate?.let { (e.counter + settings.epochAnchor) * 1000L to it.toFloat() }
            }

            val states = runCatching {
                dao.deviceStatesSince(primary, now - CHART_HOURS * 3_600_000)
            }.getOrDefault(emptyList()).sortedBy { it.recordedAt }

            // Kroki są licznikiem narastającym — rysujemy przyrost między odczytami.
            val steps = ArrayList<Pair<Long, Float>>()
            var total = 0
            states.forEachIndexed { i, s ->
                if (i == 0) return@forEachIndexed
                val d = s.steps - states[i - 1].steps
                if (d >= 0) {
                    steps += s.recordedAt to d.toFloat()
                    total += d
                }
            }

            return Charts(hr, spo2, rr, steps, total)
        }

        private fun applyCharts(context: Context, v: RemoteViews, charts: Charts?) {
            v.setViewVisibility(R.id.widget_charts, if (charts == null) View.GONE else View.VISIBLE)
            if (charts == null) return

            setChart(v, context, charts.hr, R.id.chart_hr_caption, R.id.chart_hr,
                R.color.chart_hr, CHART_HOURS) { "HR" }
            setChart(v, context, charts.spo2, R.id.chart_spo2_caption, R.id.chart_spo2,
                R.color.chart_spo2, CHART_HOURS) { "SpO₂" }
            setChart(v, context, charts.rr, R.id.chart_rr_caption, R.id.chart_rr,
                R.color.chart_rr, CHART_HOURS) { "Oddechy" }
            setChart(v, context, charts.steps, R.id.chart_steps_caption, R.id.chart_steps,
                R.color.chart_steps, CHART_HOURS) { "Kroki ${charts.stepsTotal}" }
        }

        /** Jeden blok: podpis z zakresem i średnią + bitmapa z osiami; blok bez danych ginie. */
        private fun setChart(
            v: RemoteViews,
            context: Context,
            points: List<Pair<Long, Float>>,
            captionId: Int,
            imageId: Int,
            colorRes: Int,
            hours: Long,
            label: () -> String,
        ) {
            val visible = points.size >= 2
            v.setViewVisibility(captionId, if (visible) View.VISIBLE else View.GONE)
            v.setViewVisibility(imageId, if (visible) View.VISIBLE else View.GONE)
            if (!visible) return
            val vals = points.map { it.second }
            val unit = when (label().substringBefore(' ')) {
                "SpO₂" -> "%"
                "HR" -> ""
                "Oddechy" -> "/min"
                else -> ""
            }
            val decimals = if (label().startsWith("Oddechy")) 1 else 0
            val avg = vals.average()
            val caption = "%s %s–%s%s · śr. %s%s (%d h)".format(
                label(),
                vals.min().toInt(), vals.max().toInt(), unit,
                if (decimals > 0) String.format(Locale.US, "%.1f", avg) else avg.toInt().toString(),
                unit, hours,
            )
            v.setTextViewText(captionId, caption)
            v.setImageViewBitmap(imageId, Sparkline.render(points, context.getColor(colorRes), unit, decimals))
        }

        private fun compactViews(context: Context, tiles: List<RingTile>, low: Int, now: Long, running: Boolean): RemoteViews {
            val v = RemoteViews(context.packageName, R.layout.widget_ring_status_compact)
            v.setViewVisibility(R.id.widget_title, if (running) View.GONE else View.VISIBLE)
            v.setTextViewText(R.id.widget_title, NOT_RUNNING)
            v.setViewVisibility(R.id.widget_empty, if (tiles.isEmpty()) View.VISIBLE else View.GONE)
            v.setTextViewText(R.id.widget_empty, NO_RING)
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
                line.append("  ").append(RingTileText.status(t, now))
                RingTileText.hr(t, now)?.let { line.append(" · ").append(it) }
                RingTileText.case(t, now)?.let { line.append(" · ").append(it) }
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

        private fun refresh(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, RingStatusWidget::class.java).setAction(ACTION_REFRESH),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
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

        private const val ACTION_REFRESH = "io.github.ringlink.widget.REFRESH"
        private const val NOT_RUNNING = "RingLink is not running — tap to open it"
        private const val NO_RING = "No ring added yet — open RingLink to add one."
        private const val SPAN_LOW = 0xFFE53935.toInt()
        private const val SPAN_CHARGING = 0xFF43A047.toInt()
    }
}
