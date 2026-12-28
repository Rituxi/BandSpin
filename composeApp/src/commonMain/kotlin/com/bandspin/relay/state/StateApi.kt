package com.bandspin.relay.state

import com.bandspin.relay.model.WearableSyncBatch
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bandspin.relay.transport.KtorRelayUploader
import com.bandspin.relay.transport.relayHttpClient
import com.bandspin.relay.util.LocalCalendarMath
import com.bandspin.relay.util.gzipCompressOrNull
import com.bettermifitness.sync.data.localstore.DailyMetrics
import com.bettermifitness.sync.sync.MetricKeys
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val standardGroups = setOf("sleep", "heart", "oxygen", "activity", "workouts")
private val scopes = mapOf(
    "sleep" to setOf(MetricKeys.SLEEP),
    "heart" to setOf(MetricKeys.HEART_RATE, MetricKeys.RESTING_HEART_RATE, MetricKeys.HRV),
    "oxygen" to setOf(MetricKeys.SPO2),
    "activity" to setOf(MetricKeys.STEPS, MetricKeys.DISTANCE, MetricKeys.ACTIVE_CALORIES, MetricKeys.VO2_MAX),
    "workouts" to setOf(MetricKeys.WORKOUTS),
    "temperature" to setOf(MetricKeys.TEMPERATURE),
    "body" to setOf(MetricKeys.WEIGHT),
    "bloodPressure" to setOf(MetricKeys.BLOOD_PRESSURE),
)

@Serializable
data class StatePolicy(
    val enabled: Boolean,
    val intervalMinutes: Int,
    val manualCooldownSeconds: Int,
    val dailyLimit: Int,
    val detailDays: Int,
    val revision: Long,
    /** Optional server capabilities. An old policy has no extension fields. */
    val metrics: Set<String> = emptySet(),
) {
    val supportsDailyReports: Boolean get() = "stress" in metrics
}

/** Only the non-secret part of an exchange or receipt is serializable. */
@Serializable
data class StateCheckpoint(
    val id: String,
    val generation: Long,
    val metrics: Set<String>,
    val lastSequence: Long,
    val lastSyncAt: Instant? = null,
    val minDate: String? = null,
    val detailFrom: String,
    val usedToday: Int,
    val available: Int,
    val nextQuotaAt: Instant,
    val nextAutoAt: Instant,
    val nextManualAt: Instant,
    val policy: StatePolicy,
) {
    init {
        require(id.isNotBlank() && generation > 0 && lastSequence in 0..9_007_199_254_740_991L)
        require(metrics.isNotEmpty() && scopes.keys.containsAll(metrics))
        require(minDate == null || LocalCalendarMath.parseIsoDateToEpochDay(minDate) != null)
        require(LocalCalendarMath.parseIsoDateToEpochDay(detailFrom) != null)
    }

    internal fun dailyMetrics(granted: Set<String>) =
        DailyMetrics.forEnabled(granted, stress = metrics == standardGroups)

    fun allowedMetrics(enabled: Set<String>): Set<String> {
        val granted = enabled.intersect(metrics.flatMap { scopes.getValue(it) }.toSet())
        return if (policy.supportsDailyReports) granted + dailyMetrics(granted) else granted
    }

    fun sameConnection(other: StateCheckpoint): Boolean =
        id == other.id && generation == other.generation && metrics == other.metrics
}

sealed interface StateReply {
    class Success(val checkpoint: StateCheckpoint, val writer: String? = null) : StateReply
    data class Failure(val status: Int, val code: String, val retryAfter: Long? = null) : StateReply
}

interface StateApi {
    suspend fun exchange(code: String): StateReply
    suspend fun status(writer: String): StateReply
    suspend fun upload(writer: String, sequence: Long, manual: Boolean, batch: WearableSyncBatch): StateReply
}

class KtorStateApi(clientFactory: () -> HttpClient = ::relayHttpClient) : StateApi {
    private val client by lazy(clientFactory)

    override suspend fun exchange(code: String): StateReply {
        require(ConnectionTokenCodec.isPairingCode(code))
        return request(pairing = true) {
            client.post(ConnectionTokenCodec.STATE_EXCHANGE) {
                header(HttpHeaders.Authorization, "Bearer ${code.trim()}")
                contentType(ContentType.Application.Json)
                setBody("{}".encodeToByteArray())
            }
        }
    }

    override suspend fun status(writer: String) = request {
        client.get(ConnectionTokenCodec.STATE_RELAY) {
            header(HttpHeaders.Authorization, "Bearer $writer")
        }
    }

    override suspend fun upload(
        writer: String,
        sequence: Long,
        manual: Boolean,
        batch: WearableSyncBatch,
    ) = request(sequence = sequence, count = batch.days.size + batch.withdrawnDates.size) {
        val bytes = WearableSyncSchema.json.encodeToString(WearableSyncBatch.serializer(), batch).encodeToByteArray()
        val gzip = gzipCompressOrNull(bytes)
        client.post(ConnectionTokenCodec.STATE_RELAY) {
            header(HttpHeaders.Authorization, "Bearer $writer")
            header(KtorRelayUploader.HEADER_SCHEMA_VERSION, batch.schemaVersion.toString())
            header("X-BandSpin-Sequence", sequence.toString())
            header("X-BandSpin-Trigger", if (manual) "manual" else "auto")
            contentType(ContentType.Application.Json)
            if (gzip != null) header(HttpHeaders.ContentEncoding, "gzip")
            setBody(gzip ?: bytes)
        }
    }

    private suspend fun request(
        pairing: Boolean = false,
        sequence: Long? = null,
        count: Int = 0,
        send: suspend () -> HttpResponse,
    ): StateReply = try {
        val response = send()
        val status = response.status.value
        val json = WearableSyncSchema.json
        val body = response.bodyAsText()
        if (status !in 200..299) {
            val code = runCatching {
                json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content
            }.getOrNull()
            val retry = response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.takeIf { it > 0 }
            StateReply.Failure(status, code.orEmpty(), retry)
        } else {
            val envelope = json.decodeFromString<Envelope>(body)
            require(envelope.ok && status == if (pairing) 201 else 200)
            val data = envelope.data
            val checkpoint = json.decodeFromJsonElement<StateCheckpoint>(data)
            if (sequence != null) {
                require(checkpoint.lastSequence == sequence)
                val receipt = json.decodeFromJsonElement<Receipt>(data)
                require(
                    when (receipt.result) {
                        "stored" -> receipt.changedDays in 1..count
                        "unchanged", "replayed" -> receipt.changedDays == 0
                        else -> false
                    },
                )
            }
            val writer = if (pairing) {
                require(checkpoint.lastSequence == 0L)
                requireNotNull(ConnectionTokenCodec.stateWriter(data.getValue("connectionToken").jsonPrimitive.content))
            } else null
            StateReply.Success(checkpoint, writer)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // An undecodable success is also an unknown outcome. Never log the body, URL or credential.
        StateReply.Failure(0, "UNCONFIRMED")
    }

    @Serializable
    private data class Envelope(val ok: Boolean, val data: JsonObject)

    @Serializable
    private data class Receipt(val result: String, val changedDays: Int)
}
