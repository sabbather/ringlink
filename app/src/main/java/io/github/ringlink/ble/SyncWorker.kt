package io.github.ringlink.ble

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.ringlink.L
import io.github.ringlink.data.Settings
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Periodic background sync.
 *
 * The heavy lifting stays in [RingService], which owns the Bluetooth link; this worker only nudges
 * it. That split matters on Android 12+, where a background component may not start a foreground
 * service — so if the service is not running the worker asks to be retried rather than forcing it.
 *
 * The normal sync is requested un-forced, so the service's own guards still apply: it skips
 * quiet hours (draining mid-night would shred the backlog the ring is still accumulating) and
 * skips syncing again too soon. The two night reads (03:00 and 06:00) are forced: they only read
 * stored history, so the chart fills in during the night without any PPG measurement.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val settings = Settings(applicationContext)
        if (settings.rings.isEmpty()) return Result.success()
        val force = inputData.getBoolean(KEY_FORCE, false)
        // Nocny odczyt tuż po normalnym synccie nie wnosi nic nowego.
        if (force && !nightSyncNeeded(System.currentTimeMillis(), settings.lastSyncAt)) {
            return Result.success()
        }

        val service = RingService.instance
        if (service == null) {
            // System mógł ubić foreground service (Huawei). Spróbuj ją podnieść —
            // inaczej tętno i sync stoją do najbliższego otwarcia apki.
            L.d("periodic sync: service not running, starting it")
            runCatching { RingService.start(applicationContext) }
            return Result.retry()
        }
        return try {
            service.syncAll(force = force)
            Result.success()
        } catch (t: Throwable) {
            L.e("periodic sync failed", t)
            Result.retry()
        }
    }

    companion object {
        private const val NAME = "ringlink-periodic-sync"

        fun schedule(context: Context) {
            // Godzina to kompromis: wykres widżetu nie ma widocznych dziur, a pierścień nie
            // zajmuje łącza co kilka minut. WorkManager nie gwarantuje co do minuty, ale
            // powrót łącza i otwarcie apki dociągają historię wcześniej.
            val request = PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setInitialDelay(30, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        /**
         * Ciche odczyty historii o 03:00 i 06:00. W nocy wykres był pusty do rana, bo godziny
         * ciszy blokują zwykły sync; sam odczyt flash nie świeci PPG, więc koszt jest znikomy.
         */
        fun scheduleNight(context: Context) {
            val zone = ZoneId.systemDefault()
            for (hour in NIGHT_SYNC_HOURS) {
                val request = PeriodicWorkRequestBuilder<SyncWorker>(24, TimeUnit.HOURS)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiresBatteryNotLow(true)
                            .build(),
                    )
                    .setInitialDelay(
                        delayToNextHour(System.currentTimeMillis(), hour, zone),
                        TimeUnit.MILLISECONDS,
                    )
                    .setInputData(workDataOf(KEY_FORCE to true))
                    .build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    "$NAME-night-$hour",
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
            }
        }

        private const val KEY_FORCE = "force"
        private val NIGHT_SYNC_HOURS = intArrayOf(3, 6)
    }
}

/** Nocny odczyt bliżej niż tyle po poprzednim synccie jest zbędny. */
internal const val NIGHT_SYNC_MIN_GAP_MS = 30 * 60_000L

internal fun nightSyncNeeded(nowMs: Long, lastSyncAt: Long): Boolean =
    nowMs - lastSyncAt >= NIGHT_SYNC_MIN_GAP_MS

/**
 * Ile ms do najbliższej pełnej [hour]:00 w strefie [zone]. Godzina, która właśnie mija albo już
 * minęła, liczy się nazajutrz — harmonogram nigdy nie startuje w przeszłości.
 */
internal fun delayToNextHour(nowMs: Long, hour: Int, zone: ZoneId = ZoneId.systemDefault()): Long {
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    var next = now.withHour(hour).withMinute(0).withSecond(0).withNano(0)
    if (!next.isAfter(now)) next = next.plusDays(1)
    return Duration.between(now, next).toMillis()
}
