package com.bandspin.relay

import com.bandspin.relay.aggregator.DailyPacketAggregator
import com.bandspin.relay.ledger.AccountRelay
import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bandspin.relay.model.DailyPacket
import com.bandspin.relay.state.DayChange
import com.bandspin.relay.state.StateDelivery
import com.bandspin.relay.state.StateHistory
import com.bandspin.relay.state.StateProgress
import com.bandspin.relay.state.batch
import com.bandspin.relay.token.ParsedConnectionToken
import com.bandspin.relay.transport.RelayTransport
import com.bandspin.relay.transport.RelayUploadResult
import com.bandspin.relay.util.LocalCalendarMath
import com.bandspin.relay.util.currentDeviceTzOffsetMinutes
import com.bettermifitness.sync.data.localstore.DailyMetrics
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.localstore.firstVisibleRecords
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.data.time.resolveOffsetSecondsFromMiUnits
import com.bettermifitness.sync.sync.SyncCompletionListener
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The foreground, tile and worker share one queue. Local sync and relay outcomes stay independent. */
class BandSpinRelayCoordinator(
    private val localStore: LocalHealthRecordStore,
    private val session: SyncSessionPort,
    private val syncPreferences: SyncPreferencesPort,
    private val ledgerStore: DeliveryLedgerStore,
    private val transport: RelayTransport,
    private val stateDelivery: StateDelivery,
    private val clockEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
    private val tzOffsetMinutesProvider: () -> Int = ::currentDeviceTzOffsetMinutes,
) : SyncCompletionListener {
    private val flushMutex = Mutex()
    private val editing = Mutex()
    private val active = MutableStateFlow<Job?>(null)
    private val busy = MutableStateFlow(false)
    val isRelaying: StateFlow<Boolean> = busy

    private data class ScanKey(
        val accountId: String,
        val generation: Long,
        val connectionRevision: Long,
        val contentRevision: Long,
        val window: Window,
    )
    private var lastScan: ScanKey? = null

    fun cancelActive() {
        active.value?.cancel()
    }

    suspend fun historyOffer(id: String): StateHistory? = withContext(Dispatchers.IO) {
        val account = ledgerStore.currentData().account(id)
        val progress = account.state ?: return@withContext null
        if (session.activeUserIdOrNull != id || account.requiresReconnect || progress.history?.active == true) {
            return@withContext null
        }
        val window = window()
        val metrics = progress.checkpoint.allowedMetrics(window.metrics) - DailyMetrics.requiresMeasurement
        val before = minOf(window.first, progress.history?.from ?: window.first)
        val floor = progress.checkpoint.minDate?.let(LocalCalendarMath::parseIsoDateToEpochDay) ?: 0L
        if (before <= floor) return@withContext null
        val first = localStore.firstVisibleRecords(id, metrics, floor * 86_400L - 14 * 3600).minOfOrNull {
            val offset = resolveOffsetSecondsFromMiUnits(it.timezoneQuarterHours?.toInt(), window.offset * 60)
            LocalCalendarMath.epochSecondsToEpochDay(it.timestampSeconds, offset)
        } ?: return@withContext null
        StateHistory(maxOf(first, floor), before).takeIf { it.active }
    }

    suspend fun queueHistory(id: String, revision: Long, range: StateHistory): Boolean = flushMutex.withLock {
        if (historyOffer(id) != range || session.activeUserIdOrNull != id) return@withLock false
        ledgerStore.updateIfCurrent(id, revision) { it.copy(state = it.state?.copy(history = range)) }
    }

    suspend fun configure(accountId: String, input: String): String? = withContext(Dispatchers.IO) {
        val generation = session.activeSessionGeneration
        if (!editing.tryLock()) return@withContext "正在连接，请稍候"
        try {
            cancelActive()
            flushMutex.withLock {
                stateDelivery.configure(accountId, input.trim()) { sameSession(accountId, generation) }
            }
        } finally {
            editing.unlock()
        }
    }

    override suspend fun afterSync(accountId: String, userInitiated: Boolean) = withContext(Dispatchers.IO) {
        val generation = session.activeSessionGeneration
        flushMutex.withLock {
            if (editing.isLocked || !sameSession(accountId, generation)) return@withLock
            // Cancel only the relay child when the user disconnects, not the Xiaomi sync or worker.
            val task = launch(start = CoroutineStart.LAZY) { relayAfterSync(accountId, generation, userInitiated) }
            active.value = task
            try {
                task.join()
            } finally {
                active.value = null
                busy.value = false
            }
        }
    }

    private suspend fun relayAfterSync(accountId: String, generation: Long, manual: Boolean) {
        try {
            val account = ledgerStore.currentData().account(accountId)
            try {
                val key = ScanKey(accountId, generation, account.revision, localStore.contentRevision(), window())
                val checked = stateDelivery.checkCapabilities(accountId, account, key.window.metrics) { current(key) }
                if (checked.revision != account.revision || !sameSession(accountId, generation)) return
                if (checked.state?.checkpoint?.policy?.metrics != account.state?.checkpoint?.policy?.metrics) lastScan = null
                if (key == lastScan && !needsRetry(checked)) return
                busy.value = true
                if (flush(key, checked, manual, allowRecovery = true) && current(key)) {
                    flush(key, ledgerStore.currentData().account(accountId), manual, allowRecovery = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ledgerStore.updateIfCurrent(accountId, account.revision) {
                    it.copy(lastRelayError = "本机数据整理失败")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Preferences failures must not change the Xiaomi sync outcome.
        }
    }

    private fun needsRetry(account: AccountRelay): Boolean {
        if (account.requiresReconnect || (account.state?.retryAt ?: 0) > clockEpochSeconds()) return false
        if (account.lastRelayError == StateDelivery.INVALID_DAY && account.state?.history?.active != true) {
            return account.pendingDates.any { it !in account.state?.rejected.orEmpty() }
        }
        return account.pendingDates.isNotEmpty() || account.lastRelayError != null || account.state?.history?.active == true
    }

    private fun sameSession(id: String, generation: Long) =
        id.isNotBlank() && session.activeUserIdOrNull == id && session.activeSessionGeneration == generation

    private suspend fun current(key: ScanKey): Boolean =
        localStore.contentRevision() == key.contentRevision &&
            window() == key.window &&
            syncPreferences.enabledMetrics.first() == key.window.metrics &&
            ledgerStore.currentData().account(key.accountId).revision == key.connectionRevision &&
            sameSession(key.accountId, key.generation)

    /** An explicit copy is local-only and never reuses another session's packets. */
    suspend fun latestPacketForCopy(accountId: String): DailyPacket? = withContext(Dispatchers.IO) {
        val generation = session.activeSessionGeneration
        if (!sameSession(accountId, generation)) return@withContext null
        val window = window()
        var end = window.today
        while (end >= window.first) {
            val start = maxOf(window.first, end - PAGE_DAYS + 1)
            val preview = window.copy(metrics = window.metrics + DailyMetrics.forEnabled(window.metrics))
            val latest = read(accountId, preview, start, end).lastOrNull()
            if (!sameSession(accountId, generation) || window() != window ||
                syncPreferences.enabledMetrics.first() != window.metrics
            ) {
                return@withContext null
            }
            if (latest != null) return@withContext latest
            end = start - 1
        }
        null
    }

    private suspend fun flush(key: ScanKey, account: AccountRelay, manual: Boolean, allowRecovery: Boolean): Boolean {
        val id = key.accountId
        val progress = account.state
        val checkpoint = progress?.checkpoint
        val metrics = checkpoint?.allowedMetrics(key.window.metrics) ?: key.window.metrics
        if (checkpoint != null && metrics.isEmpty()) return false
        val window = key.window.copy(metrics = metrics)
        val floor = checkpoint?.minDate?.let(LocalCalendarMath::parseIsoDateToEpochDay) ?: Long.MIN_VALUE
        val start = maxOf(window.first, floor)
        val pending = account.pendingDates.filterTo(mutableSetOf()) { it >= checkpoint?.minDate.orEmpty() }
        val changes = mutableListOf<DayChange>()
        val rejected = progress?.rejected.orEmpty().toMutableMap()
        var aggregated = 0
        val history = progress?.history
        val firstDate = LocalCalendarMath.formatEpochDay(start)
        val sentMetrics = progress?.sentMetrics.orEmpty()
        val queuedMetrics = progress?.queuedMetrics.orEmpty()
        val paused = (sentMetrics + queuedMetrics).filterValues { !metrics.containsAll(it) }.keys
        val deferred = rejected.keys + paused
        val hasOlderPending = pending.any { it < firstDate && it !in deferred }
        val backfill = if (history?.active == true && !hasOlderPending) {
            val before = minOf(start, history.before)
            maxOf(history.from, floor, before - StateProgress.MAX_DAYS) until before
        } else null
        val pages = pages(start, window.today, pending, progress, backfill, deferred)
        val send = account.isRemoteEndpointConfigured && !account.requiresReconnect
        for (page in pages) {
            if (!sameSession(id, key.generation)) return false
            val packets = read(id, window, page.first, page.last).associateBy { it.date }
            if (page.first >= start) aggregated += packets.size
            if (!send) continue
            for (day in page) {
                val date = LocalCalendarMath.formatEpochDay(day)
                if (day < start && date !in pending && (backfill == null || day !in backfill)) continue
                val packet = packets[date]
                // A disabled metric can hide a pending day. Keep it queued until we can check for a withdrawal.
                if (packet == null && date in paused) continue
                pending.remove(date)
                if (packet == null && date !in sentMetrics) continue
                val change = DayChange(date, packet)
                if (packet != null && account.delivered[date] == change.hash) continue
                pending += date
                if (progress != null && (rejected[date] == change.hash || change.size > DayChange.DAY_BYTES)) {
                    rejected[date] = change.hash
                    continue
                }
                rejected.remove(date)
                changes += change
            }
        }
        if (!current(key)) return false
        val keepFrom = LocalCalendarMath.formatEpochDay(window.today - MAX_WINDOW_DAYS + 1)
        fun keep(date: String) = date in pending || (date >= keepFrom && date >= checkpoint?.minDate.orEmpty())
        val next = account.copy(
            lastAggregatedDays = aggregated,
            pendingDates = pending,
            delivered = account.delivered.filterKeys(::keep),
            state = progress?.copy(
                queuedMetrics = (pending - sentMetrics.keys).associateWith { queuedMetrics[it] ?: metrics },
                rejected = rejected.filterKeys { it in pending },
                splitDates = progress.splitDates.intersect(pending),
                history = if (backfill != null) {
                    history?.copy(from = maxOf(history.from, floor), before = backfill.first)
                } else history,
            )?.trimmed(::keep),
            lastRelayError = when {
                account.requiresReconnect -> account.lastRelayError
                pending.isEmpty() -> null
                rejected.isNotEmpty() -> StateDelivery.INVALID_DAY
                else -> account.lastRelayError
            },
        )
        if (!ledgerStore.updateIfCurrent(id, account.revision) { next }) return false
        lastScan = key
        if (changes.isEmpty()) return false
        if (progress != null) {
            return stateDelivery.deliver(id, next, changes, metrics, manual, allowRecovery) { current(key) }
        }
        val endpoint = account.parsedToken as? ParsedConnectionToken.RemoteEndpoint ?: return false
        sendCustom(key, endpoint, changes)
        return false
    }

    // Rebuild outstanding requests even when their dates have left the rolling window.
    // State accepts 30 changed days in one quota slot. Read them in small SQLite pages, skipping gaps.
    private fun pages(
        first: Long,
        today: Long,
        pending: Set<String>,
        progress: StateProgress?,
        backfill: LongRange?,
        deferred: Set<String>,
    ): List<LongRange> {
        val firstDate = LocalCalendarMath.formatEpochDay(first)
        val older = pending.filter { it < firstDate }.sorted()
        val pages = mutableListOf<LongRange>()
        if (older.isNotEmpty()) {
            val dates = if (progress == null) {
                val earliest = LocalCalendarMath.parseIsoDateToEpochDay(older.first()) ?: first
                older.takeWhile { it < LocalCalendarMath.formatEpochDay(earliest + PAGE_DAYS) }
            } else {
                // Recheck deferred days without letting them consume the entire page.
                val eligible = older.filterNot { it in deferred }.take(StateProgress.MAX_DAYS)
                older.filter { it in eligible || it in progress.attempt || it in deferred || it in progress.splitDates }
            }
            for (day in dates.mapNotNull(LocalCalendarMath::parseIsoDateToEpochDay)) {
                val last = pages.lastOrNull()
                if (last != null && day < last.first + PAGE_DAYS) {
                    pages[pages.lastIndex] = last.first..day
                } else {
                    pages += day..day
                }
            }
        }
        for (start in first..today step PAGE_DAYS) pages += start..minOf(start + PAGE_DAYS - 1, today)
        if (backfill != null) {
            for (start in backfill step PAGE_DAYS) pages += start..minOf(start + PAGE_DAYS - 1, backfill.last)
        }
        return pages
    }

    private suspend fun sendCustom(key: ScanKey, endpoint: ParsedConnectionToken.RemoteEndpoint, changes: List<DayChange>) {
        for (chunk in changes.chunked(MAX_WINDOW_DAYS)) {
            val hashes = chunk.associate { it.date to it.hash }
            val ready = ledgerStore.updateIfCurrent(key.accountId, key.connectionRevision) {
                it.copy(delivered = it.delivered - hashes.keys)
            }
            if (!ready || !current(key)) return
            val result = transport.uploadBatch(endpoint, chunk.batch(clockEpochSeconds()))
            if (!current(key)) return
            val accepted = ledgerStore.updateIfCurrent(key.accountId, key.connectionRevision) {
                when (result) {
                    is RelayUploadResult.Delivered -> it.copy(
                        delivered = it.delivered + hashes,
                        pendingDates = it.pendingDates - hashes.keys,
                        lastRelayError = null,
                    )
                    is RelayUploadResult.Failed -> it.copy(lastRelayError = result.message, requiresReconnect = !result.retryable)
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
        const val PAGE_DAYS = 7L
    }
}
