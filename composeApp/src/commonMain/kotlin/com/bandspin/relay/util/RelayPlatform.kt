package com.bandspin.relay.util

/**
 * 跨平台辅助方法：获取当前设备本地时区相对 UTC 的偏移分钟数（例如东八区为 `480`），以及可选的 Gzip 压缩能力。
 */
expect fun currentDeviceTzOffsetMinutes(): Int

/**
 * 将 UTF-8 JSON 字节流压缩为 Gzip；若当前目标平台不启用流式 Gzip，返回 `null` 自动退化为明文 JSON 投递。
 */
expect fun gzipCompressOrNull(bytes: ByteArray): ByteArray?
