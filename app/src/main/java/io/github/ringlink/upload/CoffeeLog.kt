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
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Zapis kawy dostępny z kilku miejsc (ekran, kafelek Quick Settings): bufor lokalny
 * + próba natychmiastowej wysyłki, a resztę dociągnie UploadWorker.
 *
 * Każda kawa dostaje identyfikator, pod którym serwer trzyma ją najwyżej raz —
 * ponowiona wysyłka (utracona odpowiedź) nie podwaja kawy. Ten sam identyfikator
 * służy do cofnięcia.
 */
object CoffeeLog {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    const val DEFAULT_DOSE_MG = 80

    /** Dawki do wyboru w apce: słaba kawa lub herbata, zwykła kawa, podwójne espresso. */
    val DOSES_MG = listOf(40, 80, 130)

    /** Wynik cofnięcia kawy — ekran dobiera do niego słowa. */
    enum class UndoResult { UNDONE, NOTHING_TO_UNDO, SERVER_UNREACHABLE }

    fun log(context: Context, doseMg: Int = DEFAULT_DOSE_MG) {
        val app = context.applicationContext
        scope.launch {
            runCatching {
                val settings = Settings(app)
                val dao = RingDatabase.get(app).dao()
                val coffee = PendingCoffeeEntity(
                    ts = System.currentTimeMillis(),
                    doseMg = doseMg,
                    clientId = UUID.randomUUID().toString(),
                )
                dao.insertCoffee(coffee)
                settings.lastCoffeeClientId = coffee.clientId
                settings.lastCoffeeAt = coffee.ts
                val endpoint = settings.uploadEndpoint
                val token = settings.uploadToken
                if (endpoint.isNotBlank() && token.isNotBlank()) {
                    flushPendingCoffee(dao, Uploader(endpoint, token))
                }
                L.i("coffee logged (${doseMg}mg)")
            }.onFailure { L.e("coffee log failed", it) }
        }
    }

    /**
     * Cofa ostatnio zalogowaną kawę: usuwa ją z bufora i z serwera.
     *
     * Nie rzuca. Gdy serwera nie da się osiągnąć, kawa zostaje oznaczona do cofnięcia
     * (ponowne „cofnij" dowiezie ją), zamiast zostać zapomniana na telefonie i policzoną
     * na serwerze.
     */
    suspend fun undo(context: Context): UndoResult {
        val app = context.applicationContext
        val settings = Settings(app)
        val clientId = settings.lastCoffeeClientId ?: return UndoResult.NOTHING_TO_UNDO
        return coffeeLock.withLock {
            RingDatabase.get(app).dao().deleteCoffeeByClient(clientId)
            val endpoint = settings.uploadEndpoint
            val token = settings.uploadToken
            if (endpoint.isNotBlank() && token.isNotBlank()) {
                try {
                    Uploader(endpoint, token).undoCoffee(clientId)
                } catch (t: Throwable) {
                    L.e("coffee undo failed", t)
                    return@withLock UndoResult.SERVER_UNREACHABLE
                }
            }
            settings.lastCoffeeClientId = null
            settings.lastCoffeeAt = 0
            UndoResult.UNDONE
        }
    }
}
