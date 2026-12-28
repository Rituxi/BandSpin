package com.bandspin.relay

import com.bandspin.relay.model.DailyPacket
import com.bandspin.relay.model.DailySeries
import com.bandspin.relay.model.WearableSyncBatch
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.state.KtorStateApi
import com.bandspin.relay.state.StateReply
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bettermifitness.sync.data.localstore.DailyMetrics
import com.bettermifitness.sync.sync.MetricKeys
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class StateApiTest {
    private val code = "stp_" + "c".repeat(32)
    private val key = "stw_" + "k".repeat(43)
    private val relay = "https://state.luro.928889.xyz/v1/relay"
    private val batch = WearableSyncBatch(
        sentAt = 1_778_342_400L,
        days = listOf(DailyPacket("2026-05-10", 480, series = DailySeries(hr5m = List(288) { 76 }))),
        withdrawnDates = listOf("2026-05-09"),
    )

    private fun encoded(url: String = relay, writer: String = key): String {
        val raw = """{"u":"$url","k":"$writer"}"""
        return "bs1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
    }

    private fun receipt(
        token: String? = null,
        sequence: Long = 1L,
        result: String = "stored",
        changed: Int = 1,
    ): String {
        val extra = if (token == null) """"result":"$result","changedDays":$changed""" else """"connectionToken":"$token""""
        return """{"ok":true,"data":{
            "id":"st_synthetic","generation":1,"metrics":["sleep","heart","activity"],"lastSequence":$sequence,
            "minDate":null,"detailFrom":"2026-04-01","lastSyncAt":null,"usedToday":0,"available":18,
            "nextQuotaAt":"2026-05-10T01:00:00.000Z","nextAutoAt":"2026-05-10T01:00:00.000Z",
            "nextManualAt":"2026-05-10T01:00:00.000Z","policy":{"enabled":true,"intervalMinutes":60,
            "manualCooldownSeconds":300,"dailyLimit":40,"detailDays":90,"revision":1},$extra}}"""
    }

    @Test
    fun exchangeStatusAndUploadUseDistinctCredentialsAndConfirmedReceipts() = runBlocking {
        var count = 0
        val engine = MockEngine { request ->
            val auth = request.headers[HttpHeaders.Authorization]
            when (++count) {
                1 -> {
                    assertEquals("https://state.luro.928889.xyz/v1/pairing/exchange", request.url.toString())
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("Bearer $code", auth)
                    assertEquals("{}", request.body.toByteArray().decodeToString())
                    respond(receipt(encoded(), 0), HttpStatusCode.Created)
                }
                2 -> {
                    assertEquals(relay, request.url.toString())
                    assertEquals(HttpMethod.Get, request.method)
                    assertEquals("Bearer $key", auth)
                    respond(receipt(sequence = 0))
                }
                else -> {
                    assertEquals(relay, request.url.toString())
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("Bearer $key", auth)
                    assertEquals("1", request.headers["X-BandSpin-Schema"])
                    assertEquals("1", request.headers["X-BandSpin-Sequence"])
                    assertEquals(if (count == 3) "manual" else "auto", request.headers["X-BandSpin-Trigger"])
                    assertEquals("gzip", request.headers[HttpHeaders.ContentEncoding])
                    val bytes = GZIPInputStream(request.body.toByteArray().inputStream()).use { it.readBytes() }
                    assertEquals(batch, WearableSyncSchema.json.decodeFromString<WearableSyncBatch>(bytes.decodeToString()))
                    when (count) {
                        3 -> respond(receipt())
                        4 -> respond(receipt(result = "replayed", changed = 0))
                        else -> respond(receipt(result = "unchanged", changed = 0))
                    }
                }
            }
        }
        HttpClient(engine).use { client ->
            val api = KtorStateApi { client }
            assertEquals(key, assertIs<StateReply.Success>(api.exchange(code)).writer)
            val checkpoint = assertIs<StateReply.Success>(api.status(key)).checkpoint
            assertEquals(1L, checkpoint.generation)
            assertEquals(300, checkpoint.policy.manualCooldownSeconds)
            repeat(3) { assertIs<StateReply.Success>(api.upload(key, 1, it == 0, batch)) }
        }
        assertEquals(5, count)
    }

    @Test
    fun policyIsOptionalAndDoesNotGrantNewScopes() = runBlocking {
        val standard = receipt().replace(""""sleep","heart","activity"""", """"sleep","heart","activity","workouts","oxygen"""")
        val extended = standard.replace(""""revision":1""", """"revision":1,"metrics":["stress","future"]""")
        val unknownGrant = extended.replace(""""oxygen"""", """"oxygen","stress"""")
        val replies = ArrayDeque(listOf(standard, extended, unknownGrant))
        val engine = MockEngine { respond(replies.removeFirst()) }
        HttpClient(engine).use { client ->
            val api = KtorStateApi { client }
            val old = assertIs<StateReply.Success>(api.status(key)).checkpoint
            val updated = assertIs<StateReply.Success>(api.status(key)).checkpoint
            assertTrue(old.sameConnection(updated))
            val enabled = setOf(MetricKeys.HEART_RATE, MetricKeys.STEPS)
            assertEquals(enabled, old.allowedMetrics(enabled))
            assertEquals(enabled + DailyMetrics.forEnabled(enabled), updated.allowedMetrics(enabled))
            assertTrue(updated.allowedMetrics(emptySet()).isEmpty())
            assertIs<StateReply.Failure>(api.status(key))
            Unit
        }
    }

    @Test
    fun invalidDestinationsAndMalformedSuccessesNeverAcknowledge() = runBlocking {
        val invalid = listOf(
            encoded("https://example.org/v1/relay"), encoded("$relay/"), encoded("$relay?test=1"),
            encoded(writer = code), encoded(writer = "wrong"), "not-a-token",
        )
        val replies = ArrayDeque(invalid.map { receipt(it, 0) } + listOf(
            receipt(sequence = 2), receipt(result = "partial"), receipt(changed = 3),
            receipt().replace("\"ok\":true", "\"ok\":false"), "{}", "<html>ok</html>",
        ))
        val engine = MockEngine {
            val status = if (it.url.encodedPath.endsWith("exchange")) HttpStatusCode.Created else HttpStatusCode.OK
            respond(replies.removeFirst(), status)
        }
        HttpClient(engine).use { client ->
            val api = KtorStateApi { client }
            repeat(invalid.size) { assertIs<StateReply.Failure>(api.exchange(code)) }
            repeat(6) { assertIs<StateReply.Failure>(api.upload(key, 1, false, batch)) }
        }
        assertTrue(replies.isEmpty())
    }

    @Test
    fun retryAfterAndErrorsNeverExposeResponseText() = runBlocking {
        val engine = MockEngine {
            respond(
                """{"ok":false,"error":{"code":"QUOTA","message":"$key"}}""",
                HttpStatusCode.TooManyRequests,
                headersOf("Retry-After", "987"),
            )
        }
        HttpClient(engine).use { client ->
            val failed = KtorStateApi { client }.upload(key, 1, true, batch)
            assertEquals(StateReply.Failure(429, "QUOTA", 987), failed)
            assertFalse(failed.toString().contains(key))
        }
    }

    @Test
    fun stateKeysCannotBecomeCustomReceiverCredentials() {
        assertTrue(ConnectionTokenCodec.isValidInput(" $code "))
        assertTrue(ConnectionTokenCodec.looksLikeClipboardCandidate(code))
        assertFalse(ConnectionTokenCodec.isValidInput(code.dropLast(1)))
        assertFalse(ConnectionTokenCodec.isValidInput("$code/extra"))
        assertFalse(ConnectionTokenCodec.isValidInput(key))
        assertFalse(ConnectionTokenCodec.isValidInput(encoded()))
        assertNull(ConnectionTokenCodec.parse(code))
        assertNull(ConnectionTokenCodec.parse(encoded("https://example.org/collect")))
        assertNull(ConnectionTokenCodec.parse("https://example.org/collect#k=$code"))
        assertNull(ConnectionTokenCodec.parse("https://example.org/collect?token=$key"))
        assertNull(ConnectionTokenCodec.parse(relay))
    }
}
