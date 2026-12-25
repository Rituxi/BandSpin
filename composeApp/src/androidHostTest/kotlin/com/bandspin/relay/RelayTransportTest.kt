package com.bandspin.relay

import com.bandspin.relay.model.DailyPacket
import com.bandspin.relay.model.DailySeries
import com.bandspin.relay.model.WearableSyncBatch
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.token.ParsedConnectionToken
import com.bandspin.relay.transport.KtorRelayUploader
import com.bandspin.relay.transport.RelayUploadResult
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RelayTransportTest {
    @Test
    fun gzipPostsStayOnChosenEndpointAndErrorsDoNotEchoBodies() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val received = AtomicReference<String>()
        val redirected = AtomicInteger()
        val auth = AtomicReference<String>()
        val schema = AtomicReference<String>()
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/accept") { exchange ->
            exchange.use {
                auth.set(it.requestHeaders.getFirst("Authorization"))
                schema.set(it.requestHeaders.getFirst("X-BandSpin-Schema"))
                if (it.requestHeaders.getFirst("Content-Encoding") == "gzip") {
                    received.set(GZIPInputStream(it.requestBody).bufferedReader().use { reader -> reader.readText() })
                }
                it.sendResponseHeaders(204, -1)
            }
        }
        server.createContext("/redirect") { exchange ->
            exchange.use {
                it.responseHeaders.set("Location", "$base/other")
                it.sendResponseHeaders(307, -1)
            }
        }
        server.createContext("/other") { exchange ->
            redirected.incrementAndGet()
            exchange.use { it.sendResponseHeaders(200, -1) }
        }
        server.createContext("/error") { exchange ->
            exchange.use {
                val bytes = "private-response".encodeToByteArray()
                it.sendResponseHeaders(400, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            val sender = KtorRelayUploader()
            val packet = DailyPacket("2026-05-10", 480, series = DailySeries(hr5m = List(288) { 74 }))
            val batch = WearableSyncBatch(sentAt = 1_778_342_400L, days = listOf(packet))
            // Construct a test-only destination directly. The public parser requires HTTPS.
            suspend fun post(path: String) = sender.uploadBatch(
                ParsedConnectionToken.RemoteEndpoint("", "$base/$path", "test-only", "loopback"), batch,
            )
            val success = assertIs<RelayUploadResult.Delivered>(post("accept"))
            assertTrue(success.sentBytes < success.rawBytes)
            assertEquals("Bearer test-only", auth.get())
            assertEquals("1", schema.get())
            assertEquals(WearableSyncSchema.json.encodeToString(WearableSyncBatch.serializer(), batch), received.get())
            assertIs<RelayUploadResult.Failed>(post("redirect"))
            assertEquals(0, redirected.get())
            val error = assertIs<RelayUploadResult.Failed>(post("error"))
            assertFalse(error.message.contains("private-response"))
        } finally {
            server.stop(0)
        }
    }
}
