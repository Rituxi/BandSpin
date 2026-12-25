package com.bandspin.relay

import com.bandspin.relay.aggregator.DailyPacketAggregator
import com.bandspin.relay.ledger.AccountRelay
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
import com.bettermifitness.sync.sync.SyncCompletionListener
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The foreground, tile and worker use the same completion hook, including manual WorkManager runs. */
class BandSpinRelayCoordinator(
    private val localStore: LocalHealthRecordStore,
    private val session: SyncSessionPort,
    private val syncPreferences: SyncPreferencesPort,
    private val ledgerStore: DeliveryLedgerStore,
    private val transport: RelayTransport,
    private val clockEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
    private val tzOffsetMinutesProvider: () -> Int = ::currentDeviceTzOffsetMinutes,
) : SyncCompletionListener {
    private val flushMutex = Mutex()
    private val busy = MutableStateFlow(false)
    val isRelaying: StateFlow<Boolean> = busy

    // Only remember the inputs of the last completed scan, never the packet or credentials.
    private data class ScanKey(
        val accountId: String,
        val connectionRevision: Long,
        val contentRevision: Long,
        val window: Window,
    )
    private var lastScan: ScanKey? = null

    override suspend fun afterSync(accountId: String) = withContext(Dispatchers.IO) {
        flushMutex.withLock { relayAfterSync(accountId) }
    }

    private suspend fun relayAfterSync(accountId: String) {
        if (accountId.isBlank() || session.activeUserIdOrNull != accountId) return
        try {
            val account = ledgerStore.currentData().account(accountId)
            try {
                val key = ScanKey(accountId, account.revision, localStore.contentRevision(), window())
                if (key == lastScan && account.pendingDates.isEmpty() && account.lastRelayError == null) return
                busy.value = true
                flush(key, account)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ledgerStore.updateIfCurrent(accountId, account.revision) {
                    it.copy(lastRelayError = "本机数据整理失败")
                }
            } finally {
                busy.value = false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A failed preferences read/write must not change the source sync outcome.
        }
    }

    /** An explicit copy is local-only and never reuses another session's packets. */
    suspend fun latestPacketForCopy(accountId: String): DailyPacket? = withContext(Dispatchers.IO) {
        if (session.activeUserIdOrNull != accountId) return@withContext null
        val window = window()
        var end = window.today
        while (end >= window.first) {
            val start = maxOf(window.first, end - PAGE_DAYS + 1)
            val latest = read(accountId, window, start, end).lastOrNull()
            if (session.activeUserIdOrNull != accountId) return@withContext null
            if (latest != null) return@withContext latest
            end = start - 1
        }
        null
    }

    private suspend fun flush(key: ScanKey, account: AccountRelay) {
        val accountId = key.accountId
        val window = key.window
        val endpoint = account.parsedToken as? ParsedConnectionToken.RemoteEndpoint
        val changed = mutableListOf<Pair<DailyPacket, String>>()
        var aggregated = 0
        var start = window.first
        while (start <= window.today) {
            if (session.activeUserIdOrNull != accountId) return
            val end = minOf(start + PAGE_DAYS - 1, window.today)
            val packets = read(accountId, window, start, end)
            aggregated += packets.size
            if (endpoint != null) {
                for (packet in packets) {
                    val hash = packet.contentSha256()
                    if (account.delivered[packet.date] != hash) changed += packet to hash
                }
            }
            start = end + 1
        }

        // Failed dates survive beyond the rolling window. Rebuild one older page from SQLite
        // per pass, without retaining a second copy of the source measurements.
        val firstDate = LocalCalendarMath.formatEpochDay(window.first)
        val pending = account.pendingDates.filterTo(mutableSetOf()) { it < firstDate }
        val oldest = pending.minOrNull()?.let(LocalCalendarMath::parseIsoDateToEpochDay)
        if (endpoint != null && oldest != null) {
            val end = minOf(oldest + PAGE_DAYS - 1, window.first - 1)
            val page = pending.filter { it <= LocalCalendarMath.formatEpochDay(end) }.toSet()
            pending.removeAll(page)
            for (packet in read(accountId, window, oldest, end)) {
                if (packet.date in page) changed += packet to packet.contentSha256()
            }
        }
        pending += changed.map { it.first.date }
        val keepFrom = LocalCalendarMath.formatEpochDay(window.today - MAX_WINDOW_DAYS + 1)
        if (session.activeUserIdOrNull != accountId || localStore.contentRevision() != key.contentRevision) return
        val current = ledgerStore.updateIfCurrent(accountId, account.revision) {
            it.copy(
                lastAggregatedDays = aggregated,
                pendingDates = pending,
                delivered = it.delivered.filterKeys { date -> date >= keepFrom },
                lastRelayError = if (pending.isEmpty()) null else it.lastRelayError,
            )
        }
        if (!current) return
        lastScan = key
        if (endpoint == null) return

        for (chunk in changed.chunked(MAX_DAYS_PER_BATCH)) {
            if (ledgerStore.currentData().account(accountId).revision != account.revision ||
                syncPreferences.enabledMetrics.first() != window.metrics ||
                session.activeUserIdOrNull != accountId
            ) return
            val batch = WearableSyncBatch(sentAt = clockEpochSeconds(), days = chunk.map { it.first })
            val result = transport.uploadBatch(endpoint, batch)
            if (session.activeUserIdOrNull != accountId) return
            val accepted = ledgerStore.updateIfCurrent(accountId, account.revision) { state ->
                when (result) {
                    is RelayUploadResult.Delivered -> {
                        val hashes = chunk.associate { (packet, hash) -> packet.date to hash }
                        state.copy(
                            delivered = state.delivered + hashes.filterKeys { it >= keepFrom },
                            pendingDates = state.pendingDates - hashes.keys,
                            lastRelayError = null,
                        )
                    }
                    is RelayUploadResult.Failed -> state.copy(lastRelayError = result.message)
                }
            }
            if (!accepted || result is RelayUploadResult.Failed) return
        }
    }

    private data class Window(val first: Long, val today: Long, val offset: Int, val metrics: Set<String>)

    private suspend fun window(): Window {
        val offset = tzOffsetMinutesProvider()
        val today = LocalCalendarMath.epochSecondsToEpochDay(clockEpochSeconds(), offset * 60)
        val days = syncPreferences.syncRangeDays.first().coerceIn(DEFAULT_WINDOW_DAYS, MAX_WINDOW_DAYS)
        return Window(today - days + 1, today, offset, syncPreferences.enabledMetrics.first())
    }

    private suspend fun read(accountId: String, window: Window, start: Long, end: Long): List<DailyPacket> =
        DailyPacketAggregator.aggregateFromStore(
            store = localStore,
            accountId = accountId,
            fromDateInclusive = LocalCalendarMath.formatEpochDay(start),
            toDateInclusive = LocalCalendarMath.formatEpochDay(end),
            fallbackTzOffsetMin = window.offset,
            enabledMetrics = window.metrics,
        )

    private companion object {
        const val DEFAULT_WINDOW_DAYS = 14
        const val MAX_WINDOW_DAYS = 30
        const val PAGE_DAYS = 7
        const val MAX_DAYS_PER_BATCH = 30
    }
}
