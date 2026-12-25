package com.bandspin.relay

import com.bandspin.relay.aggregator.DailyPacketAggregator
import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bandspin.relay.model.DailyPacket
import com.bandspin.relay.model.WearableSyncBatch
import com.bandspin.relay.token.ParsedConnectionToken
import com.bandspin.relay.transport.RelayTransport
import com.bandspin.relay.transport.RelayUploadResult
import com.bandspin.relay.util.LocalCalendarMath
import com.bandspin.relay.util.currentDeviceTzOffsetMinutes
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.sync.SyncCoordinator
import com.bettermifitness.sync.sync.SyncOutcome
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 单次增量聚合与投递摘要。
 */
data class RelayFlushReport(
    val aggregatedDays: Int = 0,
    val changedDays: Int = 0,
    val deliveredDays: Int = 0,
    val skippedNoToken: Boolean = false,
    val errorMessage: String? = null,
    val latestPackets: List<DailyPacket> = emptyList(),
)

/**
 * BandSpin 穿戴数据增量中转总协调器。
 *
 * 工作流：
 * 1. 监听上游 [SyncCoordinator.completedOutcomes]（并在后台 Worker 结束前同步等待），
 *    每当小米云端数据落入本地 `health_records.db`，立即只读聚合最近窗口的 [DailyPacket]。
 * 2. 计算每一天数据包的确定性 SHA-256 指纹，对比 [DeliveryLedgerStore] 过滤出真正新增或发生变更的日期。
 * 3. 若用户尚未配置真实云端地址（如点击了「稍后配置」或使用 `sync_` 预览口令），
 *    依然完成全部本地聚合与预览快照缓存，绝不报错阻塞 UI；
 *    一旦配置了 `bs1_` 或 `https://` 端点，即刻分批（每批最多 30 天）Gzip 投递并落盘已送达指纹。
 */
class BandSpinRelayCoordinator(
    private val localStore: LocalHealthRecordStore,
    private val session: SyncSessionPort,
    private val syncPreferences: SyncPreferencesPort,
    private val ledgerStore: DeliveryLedgerStore,
    private val transport: RelayTransport,
    private val clockEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
    private val tzOffsetMinutesProvider: () -> Int = ::currentDeviceTzOffsetMinutes,
) {
    private val flushMutex = Mutex()
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _isRelaying = MutableStateFlow(false)
    val isRelaying: StateFlow<Boolean> = _isRelaying

    private val _lastReport = MutableStateFlow<RelayFlushReport?>(null)
    val lastReport: StateFlow<RelayFlushReport?> = _lastReport

    private var observerStarted = false

    /**
     * 启动应用生命周期内的自动监听：任何前台/自动同步成功后自动触发增量聚合与投递。
     */
    fun startObserving(syncCoordinator: SyncCoordinator) {
        if (observerStarted) return
        observerStarted = true
        observerScope.launch {
            syncCoordinator.completedOutcomes.collect { completed ->
                if (shouldFlushForOutcome(completed.outcome)) {
                    runCatching {
                        flushPendingDays()
                    }
                }
            }
        }
    }

    /**
     * 供后台 `MiSyncWorker` 在返回 `Result.success()` 前同步等待调用，防止进程挂起中断上传。
     */
    suspend fun flushAfterSync(outcome: SyncOutcome, windowDaysOverride: Int = 0): RelayFlushReport? {
        if (!shouldFlushForOutcome(outcome)) return null
        return flushPendingDays(windowDaysOverride = windowDaysOverride)
    }

    /**
     * 立即对当前登录的小米账号执行一次增量按日聚合与云端投递。
     * 始终切换至后台 I/O 调度器执行 SQLite 查询、SHA-256 摘要与 Gzip 压缩，确保前台 120Hz 液态玻璃动画零掉帧。
     */
    suspend fun flushPendingDays(windowDaysOverride: Int = 0): RelayFlushReport =
        withContext(Dispatchers.IO) {
            flushPendingDaysInternal(windowDaysOverride)
        }

    private suspend fun flushPendingDaysInternal(windowDaysOverride: Int): RelayFlushReport = flushMutex.withLock {
        val accountId = session.activeUserIdOrNull
        if (accountId.isNullOrBlank()) {
            return@withLock RelayFlushReport(skippedNoToken = true)
        }

        _isRelaying.value = true
        try {
            val nowSec = clockEpochSeconds()
            val tzOffsetMin = tzOffsetMinutesProvider()
            val tzOffsetSec = tzOffsetMin * LocalCalendarMath.SECONDS_PER_MINUTE
            val configuredRange = runCatching { syncPreferences.syncRangeDays.first() }.getOrDefault(DEFAULT_WINDOW_DAYS)
            val lookbackDays = maxOf(windowDaysOverride, configuredRange, DEFAULT_WINDOW_DAYS)

            val todayEpochDay = LocalCalendarMath.epochSecondsToEpochDay(nowSec, tzOffsetSec)
            val fromDate = LocalCalendarMath.formatEpochDay(todayEpochDay - (lookbackDays - 1).toLong())
            val toDate = LocalCalendarMath.formatEpochDay(todayEpochDay)

            val packets = DailyPacketAggregator.aggregateFromStore(
                store = localStore,
                accountId = accountId,
                fromDateInclusive = fromDate,
                toDateInclusive = toDate,
                fallbackTzOffsetMin = tzOffsetMin,
            )

            val deliveredMap = ledgerStore.deliveredHashesForAccount(accountId)
            val changedPairs = packets.mapNotNull { packet ->
                val hash = packet.contentSha256()
                if (deliveredMap[packet.date] == hash) null else (packet to hash)
            }

            ledgerStore.recordLocalAggregation(
                aggregatedDays = packets.size,
                pendingDays = changedPairs.size,
                epochSec = nowSec,
            )

            val settings = ledgerStore.currentSettings()
            val endpoint = settings.parsedToken as? ParsedConnectionToken.RemoteEndpoint
            if (endpoint == null) {
                val previewReport = RelayFlushReport(
                    aggregatedDays = packets.size,
                    changedDays = changedPairs.size,
                    deliveredDays = 0,
                    skippedNoToken = true,
                    latestPackets = packets,
                )
                _lastReport.value = previewReport
                return@withLock previewReport
            }

            if (changedPairs.isEmpty()) {
                ledgerStore.clearRelayErrorIfUpToDate(epochSec = nowSec)
                val upToDateReport = RelayFlushReport(
                    aggregatedDays = packets.size,
                    changedDays = 0,
                    deliveredDays = 0,
                    latestPackets = packets,
                )
                _lastReport.value = upToDateReport
                return@withLock upToDateReport
            }

            var deliveredTotal = 0
            var remaining = changedPairs.size
            for (chunk in changedPairs.chunked(MAX_DAYS_PER_BATCH)) {
                val batch = WearableSyncBatch(
                    sentAt = clockEpochSeconds(),
                    days = chunk.map { it.first },
                )
                when (val uploadResult = transport.uploadBatch(endpoint, batch)) {
                    is RelayUploadResult.Delivered -> {
                        deliveredTotal += chunk.size
                        remaining -= chunk.size
                        ledgerStore.recordDeliveredBatch(
                            accountId = accountId,
                            deliveredDateHashes = chunk.associate { (pkt, hash) -> pkt.date to hash },
                            cumulativeDeliveredInRun = deliveredTotal,
                            remainingPendingDays = remaining,
                            epochSec = clockEpochSeconds(),
                        )
                    }
                    is RelayUploadResult.Failed -> {
                        ledgerStore.recordRelayFailure(
                            errorMessage = uploadResult.message,
                            pendingDays = remaining,
                            epochSec = clockEpochSeconds(),
                        )
                        val failedReport = RelayFlushReport(
                            aggregatedDays = packets.size,
                            changedDays = changedPairs.size,
                            deliveredDays = deliveredTotal,
                            errorMessage = uploadResult.message,
                            latestPackets = packets,
                        )
                        _lastReport.value = failedReport
                        return@withLock failedReport
                    }
                }
            }

            val successReport = RelayFlushReport(
                aggregatedDays = packets.size,
                changedDays = changedPairs.size,
                deliveredDays = deliveredTotal,
                latestPackets = packets,
            )
            _lastReport.value = successReport
            return@withLock successReport
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "本地健康数据聚合失败"
            ledgerStore.recordRelayFailure(
                errorMessage = msg,
                pendingDays = 0,
                epochSec = clockEpochSeconds(),
            )
            val errReport = RelayFlushReport(errorMessage = msg)
            _lastReport.value = errReport
            return@withLock errReport
        } finally {
            _isRelaying.value = false
        }
    }

    private fun shouldFlushForOutcome(outcome: SyncOutcome): Boolean =
        outcome is SyncOutcome.Success || outcome is SyncOutcome.PartialSuccess

    companion object {
        const val DEFAULT_WINDOW_DAYS: Int = 14
        const val MAX_DAYS_PER_BATCH: Int = 30
    }
}
