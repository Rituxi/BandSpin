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
import io.ktor.client.statement.bodyAsText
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

/**
 * 基于 Ktor 的标准 HTTPS + Gzip 穿戴数据投递器。
 */
class KtorRelayUploader(
    private val clientFactory: () -> HttpClient = {
        createPlatformHttpClient().config {
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
                socketTimeoutMillis = REQUEST_TIMEOUT_MS
            }
        }
    },
) : RelayTransport {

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

        val client = clientFactory()
        return try {
            val response = client.post(endpoint.endpointUrl) {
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
                code in 400..499 && code != 408 && code != 429 -> {
                    val snippet = runCatching { response.bodyAsText().take(120) }.getOrDefault("")
                    RelayUploadResult.Failed(
                        message = "同步地址拒绝请求（HTTP $code）${if (snippet.isNotBlank()) ": $snippet" else ""}",
                        retryable = false,
                    )
                }
                else -> RelayUploadResult.Failed(
                    message = "云端中转站暂不可用（HTTP $code）",
                    retryable = true,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RelayUploadResult.Failed(
                message = e.message?.take(160) ?: "网络连接超时或无法访问同步地址",
                retryable = true,
            )
        } finally {
            client.close()
        }
    }

    companion object {
        const val HEADER_SCHEMA_VERSION: String = "X-BandSpin-Schema"
        private const val CONNECT_TIMEOUT_MS: Long = 12_000L
        private const val REQUEST_TIMEOUT_MS: Long = 20_000L
    }
}
