package com.bandspin.relay.transport

import com.bandspin.relay.model.WearableSyncBatch
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.token.ParsedConnectionToken
import com.bandspin.relay.util.gzipCompressOrNull
import com.mifitness.miclient.createPlatformHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException

/**
 * 穿戴数据包单次投递结果。
 */
sealed interface RelayUploadResult {
    data class Delivered(val statusCode: Int, val rawBytes: Int, val sentBytes: Int) : RelayUploadResult
    data class Failed(val message: String, val retryable: Boolean) : RelayUploadResult
}

/**
 * 穿戴数据包投递传输接口（便于在单元测试中替换为断言假桩）。
 */
interface RelayTransport {
    suspend fun uploadBatch(
        endpoint: ParsedConnectionToken.RemoteEndpoint,
        batch: WearableSyncBatch,
    ): RelayUploadResult
}

internal fun relayHttpClient() = createPlatformHttpClient().config {
    followRedirects = false
    install(HttpTimeout) {
        connectTimeoutMillis = 12_000L
        requestTimeoutMillis = 20_000L
        socketTimeoutMillis = 20_000L
    }
}

/** Custom receivers use the original all-or-nothing HTTP contract. */
class KtorRelayUploader(
    private val clientFactory: () -> HttpClient = ::relayHttpClient,
) : RelayTransport {

    private val sharedClient: HttpClient by lazy(clientFactory)

    override suspend fun uploadBatch(
        endpoint: ParsedConnectionToken.RemoteEndpoint,
        batch: WearableSyncBatch,
    ): RelayUploadResult {
        val rawJson = WearableSyncSchema.json.encodeToString(
            WearableSyncBatch.serializer(),
            batch,
        )
        val rawBytes = rawJson.encodeToByteArray()
        val gzipped = gzipCompressOrNull(rawBytes)
        val payloadBytes = gzipped ?: rawBytes

        return try {
            val response = sharedClient.post(endpoint.endpointUrl) {
                contentType(ContentType.Application.Json)
                header(HEADER_SCHEMA_VERSION, batch.schemaVersion.toString())
                if (!endpoint.bearerToken.isNullOrBlank()) {
                    header(HttpHeaders.Authorization, "Bearer ${endpoint.bearerToken}")
                }
                if (gzipped != null) {
                    header(HttpHeaders.ContentEncoding, "gzip")
                }
                setBody(payloadBytes)
            }
            val code = response.status.value
            when {
                code in 200..299 -> RelayUploadResult.Delivered(
                    statusCode = code,
                    rawBytes = rawBytes.size,
                    sentBytes = payloadBytes.size,
                )
                code == 401 || code == 403 -> RelayUploadResult.Failed(
                    message = "连接口令无效或已过期（HTTP $code）",
                    retryable = false,
                )
                code in 300..499 && code != 408 && code != 429 -> RelayUploadResult.Failed(
                    message = "同步地址拒绝请求（HTTP $code）",
                    retryable = false,
                )
                else -> RelayUploadResult.Failed(
                    message = "云端中转站暂不可用（HTTP $code）",
                    retryable = true,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            RelayUploadResult.Failed(
                message = "网络连接超时或无法访问同步地址",
                retryable = true,
            )
        }
    }

    companion object {
        const val HEADER_SCHEMA_VERSION: String = "X-BandSpin-Schema"
    }
}
