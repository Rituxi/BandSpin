package com.bandspin.relay.token

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 自包含连接口令（Connection Token）与同步地址编解码器。
 *
 * 核心安全与品牌中立约束：
 * - **零硬编码域名**：APK 源码与安装包内不包含任何私有云端域名或固定服务器地址；
 *   所有投递目标 URL 与鉴权密钥均由用户粘贴的连接口令自包含携带。
 * - 支持三种合法格式：
 *   1. `bs1_<Base64Url>`：正式自包含短口令，解码后包含目标 HTTPS 投递地址与可选 Bearer 密钥；
 *   2. `https://...`（及本地开发调试用的 `http://localhost` / `127.0.0.1` / `10.0.2.2`）：
 *      标准同步地址，支持通过 URL Fragment `#k=<secret>` 或 `#token=<secret>` 携带密钥（发送请求前自动剥离至请求头）；
 *   3. `sync_<8位以上字母数字>`：UI 预览与离线体验口令，在云端中转站尚未部署时即可完整体验界面与本地数据聚合。
 */
object ConnectionTokenCodec {

    const val BS1_PREFIX: String = "bs1_"
    const val PREVIEW_PREFIX: String = "sync_"
    private const val MIN_PREVIEW_SUFFIX_LEN: Int = 6

    private val tokenJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private val previewTokenRegex = Regex("^sync_[A-Za-z0-9_-]{$MIN_PREVIEW_SUFFIX_LEN,128}$")

    @Serializable
    private data class Bs1Payload(
        @SerialName("u") val url: String,
        @SerialName("k") val key: String? = null,
        @SerialName("l") val label: String? = null,
    )

    /**
     * 将目标投递地址与可选密钥编码为 `bs1_` 自包含短口令（供小程序端生成算法对齐及单元测试回环校验）。
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun encodeBs1Token(
        endpointUrl: String,
        bearerKey: String? = null,
        label: String? = null,
    ): String {
        val validated = parseHttpEndpoint(endpointUrl.trim())
            ?: throw IllegalArgumentException("Invalid endpoint URL for bs1 token")
        val effectiveKey = bearerKey?.trim()?.takeIf { it.isNotEmpty() } ?: validated.extractedSecret
        val payload = Bs1Payload(
            url = validated.cleanUrl,
            key = effectiveKey,
            label = label?.trim()?.takeIf { it.isNotEmpty() },
        )
        val jsonBytes = tokenJson.encodeToString(Bs1Payload.serializer(), payload).encodeToByteArray()
        val encoded = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(jsonBytes)
        return BS1_PREFIX + encoded
    }

    /**
     * 解析用户输入的连接口令或同步地址。合法时返回 [ParsedConnectionToken]，否则返回 `null`。
     */
    fun parse(rawInput: String): ParsedConnectionToken? {
        val trimmed = rawInput.trim()
        return when {
            trimmed.isEmpty() -> null
            trimmed.startsWith(BS1_PREFIX, ignoreCase = true) -> parseBs1(trimmed)
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) -> parseDirectUrl(trimmed)
            previewTokenRegex.matches(trimmed) -> ParsedConnectionToken.LocalPreview(
                rawToken = trimmed,
                maskedLabel = maskTokenTail(trimmed),
            )
            else -> null
        }
    }

    /**
     * 判断输入的字符串是否为合法的连接口令或同步地址。
     */
    fun isValid(rawInput: String): Boolean = parse(rawInput) != null

    /**
     * 智能判断剪贴板文本是否像一枚待粘贴的连接口令或同步地址，
     * 用于在口令页自动浮现内嵌「粘贴」胶囊，同时避免误识别普通聊天文本或小米登录回调链接。
     */
    fun looksLikeClipboardCandidate(clipboardText: String?): Boolean {
        val candidate = clipboardText?.trim()?.takeIf { it.length in 8..2048 && '\n' !in it }
            ?: return false
        if (candidate.startsWith("https://sts-hlth.io.mi.com", ignoreCase = true)) {
            return false
        }
        return when {
            candidate.startsWith(BS1_PREFIX, ignoreCase = true) -> parseBs1(candidate) != null
            previewTokenRegex.matches(candidate) -> true
            candidate.startsWith("https://", ignoreCase = true) -> parseDirectUrl(candidate) != null
            candidate.startsWith("http://localhost", ignoreCase = true) ||
                candidate.startsWith("http://127.0.0.1", ignoreCase = true) ||
                candidate.startsWith("http://10.0.2.2", ignoreCase = true) -> parseDirectUrl(candidate) != null
            else -> false
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun parseBs1(trimmed: String): ParsedConnectionToken.RemoteEndpoint? {
        val body = trimmed.substring(BS1_PREFIX.length).trim()
        if (body.length < 8) return null
        val normalizedBody = body.replace('+', '-').replace('/', '_').trimEnd('=')
        val decodedText = runCatching {
            Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                .decode(normalizedBody)
                .decodeToString()
        }.getOrNull()?.trim() ?: return null

        return if (decodedText.startsWith("{")) {
            val payload = runCatching {
                tokenJson.decodeFromString(Bs1Payload.serializer(), decodedText)
            }.getOrNull() ?: return null
            val endpoint = parseHttpEndpoint(payload.url) ?: return null
            val secret = payload.key?.trim()?.takeIf { it.isNotEmpty() } ?: endpoint.extractedSecret
            ParsedConnectionToken.RemoteEndpoint(
                rawToken = trimmed,
                endpointUrl = endpoint.cleanUrl,
                bearerToken = secret,
                maskedLabel = payload.label?.takeIf { it.isNotBlank() } ?: endpoint.hostLabel,
            )
        } else {
            val parts = decodedText.split('|', limit = 2)
            val endpoint = parseHttpEndpoint(parts[0].trim()) ?: return null
            val secret = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: endpoint.extractedSecret
            ParsedConnectionToken.RemoteEndpoint(
                rawToken = trimmed,
                endpointUrl = endpoint.cleanUrl,
                bearerToken = secret,
                maskedLabel = endpoint.hostLabel,
            )
        }
    }

    private fun parseDirectUrl(trimmed: String): ParsedConnectionToken.RemoteEndpoint? {
        val endpoint = parseHttpEndpoint(trimmed) ?: return null
        return ParsedConnectionToken.RemoteEndpoint(
            rawToken = trimmed,
            endpointUrl = endpoint.cleanUrl,
            bearerToken = endpoint.extractedSecret,
            maskedLabel = endpoint.hostLabel,
        )
    }

    private data class ValidatedEndpoint(
        val cleanUrl: String,
        val hostLabel: String,
        val extractedSecret: String?,
    )

    private fun parseHttpEndpoint(rawUrl: String): ValidatedEndpoint? {
        if (rawUrl.any { it.isWhitespace() }) return null
        val fragmentSplit = rawUrl.split('#', limit = 2)
        val withoutFragment = fragmentSplit[0]
        val fragment = fragmentSplit.getOrNull(1)

        val isHttps = withoutFragment.startsWith("https://", ignoreCase = true)
        val isHttp = withoutFragment.startsWith("http://", ignoreCase = true)
        if (!isHttps && !isHttp) return null

        val schemeLen = if (isHttps) "https://".length else "http://".length
        val remainder = withoutFragment.substring(schemeLen)
        val hostPort = remainder.substringBefore('/').substringBefore('?')
        val host = hostPort.substringBefore(':').lowercase()
        if (!isValidHost(host = host, allowCleartextLocal = isHttp)) return null

        val extractedSecret = extractFragmentSecret(fragment)
        return ValidatedEndpoint(
            cleanUrl = withoutFragment,
            hostLabel = host,
            extractedSecret = extractedSecret,
        )
    }

    private fun isValidHost(host: String, allowCleartextLocal: Boolean): Boolean {
        if (host.isBlank()) return false
        val isLocalDevHost = host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"
        if (allowCleartextLocal) {
            return isLocalDevHost
        }
        return isLocalDevHost || ('.' in host && !host.startsWith('.') && !host.endsWith('.'))
    }

    private fun extractFragmentSecret(fragment: String?): String? {
        if (fragment.isNullOrBlank()) return null
        for (pair in fragment.split('&')) {
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2) {
                val key = kv[0].trim().lowercase()
                val value = kv[1].trim()
                if ((key == "k" || key == "key" || key == "token") && value.isNotEmpty()) {
                    return value
                }
            }
        }
        return null
    }

    private fun maskTokenTail(token: String): String =
        if (token.length <= 12) token else "${token.take(8)}…${token.takeLast(4)}"
}

/**
 * 解析后的连接口令类型。
 */
sealed interface ParsedConnectionToken {
    val rawToken: String
    val maskedLabel: String

    /** 携带真实云端或本地开发投递端点的口令。 */
    data class RemoteEndpoint(
        override val rawToken: String,
        val endpointUrl: String,
        val bearerToken: String?,
        override val maskedLabel: String,
    ) : ParsedConnectionToken

    /** 离线 UI 预览口令（仅执行本地数据库按日聚合与预览，不发起外部网络投递）。 */
    data class LocalPreview(
        override val rawToken: String,
        override val maskedLabel: String,
    ) : ParsedConnectionToken
}
