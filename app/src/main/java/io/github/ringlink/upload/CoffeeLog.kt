package io.github.ringlink.upload

import android.content.Context
import io.github.ringlink.L
import io.github.ringlink.data.PendingCoffeeEntity
import io.github.ringlink.data.RingDatabase
import io.github.ringlink.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Zapis kawy dostępny z kilku miejsc (ekran, kafelek Quick Settings): bufor lokalny
 * + próba natychmiastowej wysyłki, a resztę dociągnie UploadWorker.
 */
object CoffeeLog {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    const val DEFAULT_DOSE_MG = 80

    fun log(context: Context, doseMg: Int = DEFAULT_DOSE_MG) {
        val app = context.applicationContext
        scope.launch {
            runCatching {
                val dao = RingDatabase.get(app).dao()
                dao.insertCoffee(PendingCoffeeEntity(ts = System.currentTimeMillis(), doseMg = doseMg))
                val settings = Settings(app)
                val endpoint = settings.uploadEndpoint
                val token = settings.uploadToken
                if (endpoint.isNotBlank() && token.isNotBlank()) {
                    flushPendingCoffee(dao, Uploader(endpoint, token))
                }
                L.i("coffee logged (${doseMg}mg)")
            }.onFailure { L.e("coffee log failed", it) }
        }
    }
}
