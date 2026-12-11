package io.github.ringlink.upload

import io.github.ringlink.L
import io.github.ringlink.data.DeviceStateEntity
import io.github.ringlink.data.EpochEntity
import io.github.ringlink.data.RingDao
import io.github.ringlink.data.LiveHrEntity
import io.github.ringlink.data.SportEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Buduje payload JSON dla `POST /ingest`.
 *
 * Wydzielone z [Uploader], żeby dało się testować na JVM bez sieci. Epoki wysyłamy z surowym
 * `counter` (tożsamość) i pochodnym `ts = (counter + kotwica) * 1000` w milisekundach; deskryptory
 * z `recordedAt` (też milisekundy). Kontrakt po stronie serwera: `server/README.md` w repo Frodo.
 */
object Payload {

    fun build(
        ringId: String,
        epochs: List<EpochEntity>,
        states: List<DeviceStateEntity>,
        epochAnchor: Long,
        sport: List<SportEntity> = emptyList(),
        liveHr: List<LiveHrEntity> = emptyList(),
    ): JSONObject {
        val root = JSONObject()
        root.put("ring_id", ringId)

        if (epochs.isNotEmpty()) {
            val arr = JSONArray()
            for (e in epochs) {
                arr.put(JSONObject().apply {
                    put("counter", e.counter)
                    put("ts", (e.counter + epochAnchor) * 1000L)
                    put("channel", e.channel)
                    put("layout", e.layout)
                    e.heartRate?.let { put("hr", it) }
                    e.hrvRmssd?.let { put("rmssd", it) }
                    put("confidence", e.confidence)
                    e.respiratoryRate?.let { put("respiratory_rate", it) }
                    e.spo2?.let { put("spo2", it) }
                    put("motion_sum", e.motionSum)
                    e.motionCounts?.let { put("motion", JSONArray("[${it}]")) }
                })
            }
            root.put("epochs", arr)
        }

        if (states.isNotEmpty()) {
            val arr = JSONArray()
            for (d in states) {
                arr.put(JSONObject().apply {
                    put("ts", d.recordedAt)
                    put("battery", d.batteryPercent)
                    put("charging", d.onCharger)
                    put("steps", d.steps)
                    put("skin_temp_1", d.skinTempA)
                    put("skin_temp_2", d.skinTempB)
                    put("battery_mv", d.batteryMillivolts)
                    d.caseBattery?.let { put("case_charge", it) }
                    d.caseCharging?.let { put("case_plugged", it) }
                    put("state", d.state)
                    d.rssi?.let { put("rssi", it) }
                })
            }
            root.put("descriptors", arr)
        }

        if (sport.isNotEmpty()) {
            val arr = JSONArray()
            for (s in sport) {
                arr.put(JSONObject().apply {
                    put("counter", s.counter)
                    put("ts", (s.counter + epochAnchor) * 1000L)
                    s.heartRate?.let { put("hr", it) }
                    put("steps", s.steps)
                })
            }
            root.put("sport", arr)
        }

        if (liveHr.isNotEmpty()) {
            val arr = JSONArray()
            for (h in liveHr) {
                arr.put(JSONObject().apply {
                    put("ts", h.at)
                    put("hr", h.hr)
                })
            }
            root.put("live_hr", arr)
        }

        return root
    }
}

/** Klient HTTP dla endpointu Frodo (`POST /ingest`), bez zewnętrznej biblioteki HTTP. */
class Uploader(private val endpoint: String, private val token: String) {

    /** Ostatnie potwierdzenie serwera; null = brak potwierdzenia dla danego typu. */
    data class Ack(
        val epochCounter: Long?,
        val descriptorAt: Long?,
        val sportCounter: Long? = null,
        val liveHrTs: Long? = null,
    )

    suspend fun ingest(
        ringId: String,
        epochs: List<EpochEntity>,
        states: List<DeviceStateEntity>,
        epochAnchor: Long,
        sport: List<SportEntity> = emptyList(),
        liveHr: List<LiveHrEntity> = emptyList(),
    ): Ack = withContext(Dispatchers.IO) {
        val body = Payload.build(ringId, epochs, states, epochAnchor, sport, liveHr).toString()
        val conn = (URL(endpoint.trimEnd('/') + "/ingest").openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                error("ingest HTTP $code: $err")
            }
            val resp = conn.inputStream.bufferedReader().use { it.readText() }
            val ack = JSONObject(resp).optJSONObject("last_ack")
            Ack(
                epochCounter = ack.longOrNull("epoch"),
                descriptorAt = ack.longOrNull("descriptor"),
                sportCounter = ack.longOrNull("sport"),
                liveHrTs = ack.longOrNull("live_hr"),
            )
        } finally {
            conn.disconnect()
        }
    }

    /** Wynik testu połączenia — ekran dobiera do niego słowa w języku telefonu. */
    sealed interface PingResult {
        data object Ok : PingResult
        data object Unauthorized : PingResult
        data class Http(val code: Int) : PingResult
        data class NoConnection(val reason: String?) : PingResult
    }

    /** Test połączenia z endpointem (przycisk w W3‑min). */
    suspend fun ping(): PingResult = withContext(Dispatchers.IO) {
        val conn = (URL(endpoint.trimEnd('/') + "/ping").openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            when (val code = conn.responseCode) {
                in 200..299 -> PingResult.Ok
                401 -> PingResult.Unauthorized
                else -> PingResult.Http(code)
            }
        } catch (t: Throwable) {
            PingResult.NoConnection(t.message ?: t.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }

    /** Wysyła pojedynczy log kawy. Rzuca przy błędzie — bufor w forku ponowi. */
    suspend fun coffee(ts: Long, doseMg: Int?, clientId: String? = null) = withContext(Dispatchers.IO) {
        val body = coffeeBody(ts, doseMg, clientId)
        val conn = (URL(endpoint.trimEnd('/') + "/coffee").openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) error("coffee HTTP $code")
        } finally {
            conn.disconnect()
        }
    }

    /** Cofa na serwerze kawę o danym identyfikatorze. Rzuca przy błędzie sieci. */
    suspend fun undoCoffee(clientId: String) = withContext(Dispatchers.IO) {
        val url = endpoint.trimEnd('/') + "/coffee?client_id=" +
            URLEncoder.encode(clientId, "UTF-8")
        val conn = (URL(url).openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "DELETE"
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            val code = conn.responseCode
            // Odpowiedź trzeba przeczytać do końca, żeby połączenie dało się ponownie użyć.
            (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()
                ?.use { it.readText() }
            if (code != 200) error("undo coffee HTTP $code")
        } finally {
            conn.disconnect()
        }
    }
}

/** Ciało `POST /coffee` — bez Androida, żeby dało się sprawdzić na JVM. */
internal fun coffeeBody(ts: Long, doseMg: Int?, clientId: String?): String = JSONObject().apply {
    put("ts", ts)
    doseMg?.let { put("dose_mg", it) }
    clientId?.takeIf { it.isNotBlank() }?.let { put("client_id", it) }
}.toString()

/** Wysyłka i cofanie kawy idą pojedynczo: cofnięta kawa nie może „wskrzesić się" z wysyłki w toku. */
internal val coffeeLock = Mutex()

/** Wysyła zalogowane kawy z bufora i usuwa te, które poszły. Zatrzymuje się na pierwszym błędzie. */
suspend fun flushPendingCoffee(dao: RingDao, uploader: Uploader) = coffeeLock.withLock {
    val pending = dao.pendingCoffee()
    if (pending.isEmpty()) return@withLock
    val sent = ArrayList<Long>()
    for (c in pending) {
        try {
            uploader.coffee(c.ts, c.doseMg, c.clientId)
            sent += c.id
        } catch (t: Throwable) {
            L.e("coffee send failed", t)
            break
        }
    }
    if (sent.isNotEmpty()) dao.deleteCoffee(sent)
}

private fun JSONObject?.longOrNull(key: String): Long? {
    if (this == null) return null
    return if (!has(key) || isNull(key)) null else getLong(key)
}
