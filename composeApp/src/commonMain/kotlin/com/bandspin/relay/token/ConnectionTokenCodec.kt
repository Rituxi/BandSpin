package com.bandspin.relay.token

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import io.ktor.http.Url
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** State 配对、用户指定的接收端和本机预览使用互不通用的口令。 */
object ConnectionTokenCodec {

    const val STATE_HOST = "state.luro.928889.xyz"
    const val STATE_EXCHANGE = "https://$STATE_HOST/v1/pairing/exchange"
    const val STATE_RELAY = "https://$STATE_HOST/v1/relay"
    private val pairingCode = Regex("stp_[A-Za-z0-9_-]{32}")
    private val writerKey = Regex("stw_[A-Za-z0-9_-]{43}")

    fun isPairingCode(input: String) = pairingCode.matches(input.trim())

    fun isValidInput(input: String) = isPairingCode(input) || isValid(input)

    fun destinationHost(input: String): String? =
        if (isPairingCode(input)) STATE_HOST else (parse(input) as? ParsedConnectionToken.RemoteEndpoint)?.maskedLabel

    // Only the authenticated exchange can supply a State writer. Never accept it as a custom URL.
    internal fun stateWriter(connectionToken: String): String? {
        if (!connectionToken.startsWith(BS1_PREFIX) || connectionToken.length > 4096) return null
        val payload = runCatching {
            val data = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                .decode(connectionToken.removePrefix(BS1_PREFIX)).decodeToString()
            tokenJson.decodeFromString(Bs1Payload.serializer(), data)
        }.getOrNull() ?: return null
        return payload.key?.takeIf { payload.url == STATE_RELAY && writerKey.matches(it) }
    }

    const val BS1_PREFIX: String = "bs1_"
    const val PREVIEW_PREFIX: String = "sync_"
    private const val MIN_PREVIEW_SUFFIX_LEN: Int = 6
    private val hostPattern = Regex("""[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+""")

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
        require(validSecret(effectiveKey)) { "Invalid bearer key" }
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
            trimmed.isEmpty() || trimmed.length > 4096 -> null
            trimmed.startsWith(BS1_PREFIX, ignoreCase = true) -> parseBs1(trimmed)
            trimmed.startsWith("https://", ignoreCase = true) -> parseDirectUrl(trimmed)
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
        // Ordinary URLs on the clipboard must never become one-tap upload targets.
        return isPairingCode(candidate) ||
            ((candidate.startsWith(BS1_PREFIX, ignoreCase = true) || previewTokenRegex.matches(candidate)) &&
                isValid(candidate))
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
            if (!validSecret(secret)) return null
            ParsedConnectionToken.RemoteEndpoint(
                rawToken = trimmed,
                endpointUrl = endpoint.cleanUrl,
                bearerToken = secret,
                maskedLabel = endpoint.hostLabel,
            )
        } else {
            val parts = decodedText.split('|', limit = 2)
            val endpoint = parseHttpEndpoint(parts[0].trim()) ?: return null
            val secret = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: endpoint.extractedSecret
            if (!validSecret(secret)) return null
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
        if (!rawUrl.startsWith("https://", ignoreCase = true) ||
            rawUrl.getOrNull(8) in listOf(null, '/', '?', '#') ||
            rawUrl.any { it.isWhitespace() || it.isISOControl() || it == '\\' }
        ) return null
        val fragmentSplit = rawUrl.split('#', limit = 2)
        val withoutFragment = fragmentSplit[0]
        val fragment = fragmentSplit.getOrNull(1)

        val parsed = runCatching { Url(withoutFragment) }.getOrNull() ?: return null
        if (parsed.user != null || parsed.password != null || parsed.port !in 1..65535) return null

        // Use Ktor's parsed host instead of splitting the authority ourselves.
        // This rejects user-info tricks such as https://trusted.example@evil.example.
        val host = parsed.host.lowercase()
        // Keep legacy custom bearer values that merely start with these prefixes.
        // Reject only actual State credentials so an existing receiver secret such
        // as `stw_custom` keeps working while pairing and writer tokens cannot be
        // routed through the generic HTTPS path.
        if (host == STATE_HOST || pairingCode.containsMatchIn(rawUrl) || writerKey.containsMatchIn(rawUrl)) return null
        if (!hostPattern.matches(host) || host == "sts-hlth.io.mi.com" || host == "account.xiaomi.com") return null

        val extractedSecret = extractFragmentSecret(fragment)
        if (!validSecret(extractedSecret)) return null
        return ValidatedEndpoint(
            cleanUrl = withoutFragment,
            hostLabel = if (parsed.port == 443) host else "$host:${parsed.port}",
            extractedSecret = extractedSecret,
        )
    }

    private fun validSecret(value: String?): Boolean = value == null ||
        (!pairingCode.matches(value) && !writerKey.matches(value) && value.all { it.code in 33..126 })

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
