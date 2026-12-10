package io.github.ringlink.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.ringlink.L
import io.github.ringlink.data.RingDatabase
import io.github.ringlink.data.Settings
import java.util.concurrent.TimeUnit

/**
 * Codzienny upload zgromadzonych danych na własny serwer (Frodo).
 *
 * Wysyła wszystko od ostatniego potwierdzonego przez serwer identyfikatora (P4): epoki wg
 * countera, deskryptory wg `recordedAt`. Serwer zapisuje idempotentnie i zwraca `last_ack`,
 * więc ponowienie po przerwie w sieci nie gubi ani nie duplikuje danych. Awaria = retry z
 * backoffem wykładniczym, a nie utrata dnia (persist-before-ACK na pierścieniu zostaje nietknięte).
 *
 * Nie dotyka warstwy BLE ani protokołu (R02/R03) — czyta tylko z Room, który jest trwałym
 * zapisem tego, co sync już ściągnął.
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val settings = Settings(applicationContext)
        val endpoint = settings.uploadEndpoint
        if (endpoint.isBlank() || settings.uploadToken.isBlank()) {
            L.d("upload: brak endpointu/tokenu, pomijam")
            return Result.success()
        }

        val dao = RingDatabase.get(applicationContext).dao()
        val uploader = Uploader(endpoint, settings.uploadToken)

        for (ring in settings.rings) {
            val ringId = ring.address
            try {
                val epochs = dao.epochsForRingSince(ringId, settings.lastUploadedCounter(ringId) + 1)
                val states = dao.deviceStatesSince(ringId, settings.lastUploadedStateAt(ringId) + 1)
                val sport = dao.sportSince(ringId, settings.lastUploadedSportCounter(ringId))
                val liveHr = dao.liveHrAfter(ringId, settings.lastUploadedLiveHrTs(ringId))
                if (epochs.isEmpty() && states.isEmpty() && sport.isEmpty() && liveHr.isEmpty()) continue

                val ack = uploader.ingest(ringId, epochs, states, settings.epochAnchor, sport, liveHr)
                ack.epochCounter?.let { settings.setLastUploadedCounter(ringId, it) }
                ack.descriptorAt?.let { settings.setLastUploadedStateAt(ringId, it) }
                ack.sportCounter?.let { settings.setLastUploadedSportCounter(ringId, it) }
                ack.liveHrTs?.let { settings.setLastUploadedLiveHrTs(ringId, it) }
                L.i("upload: $ringId wysłano ${epochs.size} epok + ${states.size} deskryptorów + ${sport.size} sport")
            } catch (t: Throwable) {
                L.e("upload nieudany dla $ringId", t)
                return Result.retry()
            }
        }
        // W2b: resztki logów kawy z bufora, których nie wysłał fast path.
        flushPendingCoffee(dao, uploader)
        return Result.success()
    }

    companion object {
        private const val NAME = "ringlink-daily-upload"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<UploadWorker>(3, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .setInitialDelay(10, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        /**
         * Upload po udanym syncu — żeby poranny drain sam wypchnął noc bez czekania na cykl.
         * Kilka minut zwłoki, żeby dane z syncu na pewno były już w bazie.
         */
        fun afterSync(context: Context) {
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setInitialDelay(2, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }

        /** Jednorazowy upload na żądanie (przycisk „Upload now" w W3‑min). */
        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
