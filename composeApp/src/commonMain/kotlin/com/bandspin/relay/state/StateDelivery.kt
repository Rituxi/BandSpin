package com.bandspin.relay.state

import com.bandspin.relay.ledger.AccountRelay
import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bettermifitness.sync.data.secrets.SecretStore
import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class StateDelivery(
    private val ledger: DeliveryLedgerStore,
    private val secrets: SecretStore,
    private val api: StateApi,
    private val now: () -> Long = { Clock.System.now().epochSeconds },
) {
    /** Returns a safe, local explanation on failure. A failed exchange never replaces a working destination. */
    internal suspend fun configure(accountId: String, input: String, current: () -> Boolean): String? {
        val old = ledger.currentData().account(accountId)
        if (!current()) return SESSION_CHANGED
        if (!ConnectionTokenCodec.isPairingCode(input)) {
            ledger.saveConnectionToken(accountId, input)
        } else {
            val reply = api.exchange(input)
            if (reply is StateReply.Failure) return reply.pairingMessage()
            reply as StateReply.Success
            if (!current()) return SESSION_CHANGED
            val progress = StateProgress(reply.checkpoint, capabilitiesCheckedAt = now())
            val accepted = withContext(NonCancellable) {
                secrets.put(progress.secretName, requireNotNull(reply.writer))
                val saved = current() && ledger.updateIfCurrent(accountId, old.revision) {
                    AccountRelay(
                        tokenOnboardingCompleted = true,
                        revision = it.revision + 1,
                        lastAggregatedDays = it.lastAggregatedDays,
                        state = progress,
                    )
                }
                if (!saved) secrets.remove(progress.secretName)
                saved
            }
            if (!accepted) return SESSION_CHANGED
        }
        old.state?.let { secrets.remove(it.secretName) }
        return null
    }

    /** Old installations have a persisted v1 receipt. Learn new capabilities without re-pairing. */
    internal suspend fun checkCapabilities(
        id: String,
        account: AccountRelay,
        enabled: Set<String>,
        current: suspend () -> Boolean,
    ): AccountRelay {
        val progress = account.state ?: return account
        val checkpoint = progress.checkpoint
        if (account.requiresReconnect || now() < progress.retryAt) return account
        if (checkpoint.policy.supportsDailyReports || now() - progress.capabilitiesCheckedAt < 86_400L) return account
        if (checkpoint.dailyMetrics(checkpoint.allowedMetrics(enabled)).isEmpty()) return account
        refresh(id, account, progress, current, probe = true)
        return ledger.currentData().account(id)
    }

    /** True requests one fresh SQLite scan after a successful conflict recovery. */
    internal suspend fun deliver(
        id: String,
        account: AccountRelay,
        changes: List<DayChange>,
        metrics: Set<String>,
        manual: Boolean,
        allowRecovery: Boolean,
        current: suspend () -> Boolean,
    ): Boolean {
        var progress = requireNotNull(account.state)
        if (changes.isEmpty() || account.requiresReconnect || now() < progress.retryAt) return false
        if (progress.refreshRequired || !progress.checkpoint.policy.enabled) {
            return refresh(id, account, progress, current)
        }
        // A history backlog must not push a new sleep or workout out of the next batch.
        var remaining = changes.sortedByDescending { it.date }
        while (remaining.isNotEmpty()) {
            val batch = progress.nextBatch(remaining, now())
            if (!progress.ready(now(), manual, batch) || !current()) break
            val writer = secrets.get(progress.secretName)
            if (writer == null) {
                stop(id, account, "请重新连接")
                break
            }
            val hashes = batch.associate { it.date to it.hash }
            val sequence = if (hashes == progress.attempt) progress.issued else progress.issued + 1
            progress = progress.copy(
                issued = sequence,
                attempt = hashes,
                queuedMetrics = progress.queuedMetrics - hashes.keys,
                sentMetrics = progress.sentMetrics + hashes.keys.associateWith { metrics },
            )
            // Drop the old confirmation BEFORE sending. If B is accepted but its reply is lost,
            // a later return to A must still be delivered, even after a process restart.
            val prepared = ledger.updateIfCurrent(id, account.revision) {
                it.copy(state = progress, delivered = it.delivered - hashes.keys)
            }
            if (!prepared || !current()) break
            val reply = api.upload(writer, sequence, manual, batch.batch(now()))
            if (!current()) break
            if (reply is StateReply.Failure) {
                if (reply.status == 409 && reply.code in CONFLICTS && allowRecovery && reply.retryAfter == null) {
                    return refresh(id, account, progress, current)
                }
                // A rolled-back v1 service rejects unknown fields or groups. Confirm this with
                // the same writer before rebuilding once, without masking a real permission error.
                if (allowRecovery && reply.code in DAILY_REJECTIONS && batch.any { it.hasDailyReports() }) {
                    return refresh(id, account, progress, current, rejection = reply)
                }
                fail(id, account, progress, reply)
                break
            }
            val next = (reply as StateReply.Success).checkpoint
            if (!progress.checkpoint.sameConnection(next) || next.lastSequence != sequence) {
                fail(id, account, progress, StateReply.Failure(0, "UNCONFIRMED"))
                break
            }
            val events = batch.associate { it.date to it.events() }.filterValues { it.isNotEmpty() }
            val removed = batch.filter { it.packet == null }.map { it.date }.toSet()
            progress = progress.refreshed(next).copy(
                capabilitiesCheckedAt = now(),
                events = progress.events - hashes.keys + events,
                sentMetrics = progress.sentMetrics - removed,
                splitDates = progress.splitDates - hashes.keys,
                batchLimit = if (hashes.keys.any { it in progress.splitDates }) StateProgress.MAX_DAYS else progress.batchLimit,
            )
            val acknowledged = ledger.updateIfCurrent(id, account.revision) {
                it.copy(
                    state = progress,
                    delivered = it.delivered + (hashes - removed),
                    pendingDates = it.pendingDates - hashes.keys,
                    lastRelayError = if (progress.rejected.isEmpty()) null else INVALID_DAY,
                )
            }
            if (!acknowledged) break
            if (next.policy.supportsDailyReports != account.state.checkpoint.policy.supportsDailyReports) return allowRecovery
            remaining = remaining.filterNot { it.date in hashes }
        }
        return false
    }

    private suspend fun refresh(
        id: String,
        account: AccountRelay,
        progress: StateProgress,
        current: suspend () -> Boolean,
        probe: Boolean = false,
        rejection: StateReply.Failure? = null,
    ): Boolean {
        val writer = secrets.get(progress.secretName)
        if (writer == null) {
            stop(id, account, "请重新连接")
            return false
        }
        if (!current()) return false
        val reply = api.status(writer)
        if (!current()) return false
        if (reply is StateReply.Failure) {
            fail(id, account, progress.copy(refreshRequired = !probe || progress.refreshRequired), reply)
            return false
        }
        val next = (reply as StateReply.Success).checkpoint
        if (!progress.checkpoint.sameConnection(next)) {
            stop(id, account, "连接已更换，请重新连接")
            return false
        }
        if (rejection != null && next.policy.supportsDailyReports) {
            fail(id, account, progress, rejection)
            return false
        }
        val updated = ledger.updateIfCurrent(id, account.revision) {
            val checkpoint = progress.refreshed(next).copy(
                capabilitiesCheckedAt = now(),
                // A capability probe does not acknowledge an outstanding batch.
                attempt = if (probe && next.lastSequence <= progress.issued) progress.attempt else emptyMap(),
            )
            it.copy(
                state = if (next.policy.enabled) checkpoint else checkpoint.copy(retryAt = now() + 3600),
                lastRelayError = if (next.policy.enabled) null else "云端已暂停上传",
            )
        }
        return updated && next.policy.enabled
    }

    private suspend fun stop(id: String, account: AccountRelay, message: String) {
        val updated = ledger.updateIfCurrent(id, account.revision) {
            it.copy(requiresReconnect = true, lastRelayError = message)
        }
        if (updated) account.state?.let { secrets.remove(it.secretName) }
    }

    private suspend fun fail(id: String, account: AccountRelay, progress: StateProgress, error: StateReply.Failure) {
        val status = error.status
        val code = error.code
        when {
            status == 401 || code == "ACCOUNT_CLOSED" -> stop(id, account, "连接已失效，请重新连接")
            code == "METRIC_NOT_GRANTED" -> stop(id, account, "授权范围已变化，请重新连接")
            status == 400 || status == 415 -> stop(id, account, "同步协议不兼容，请更新应用")
            status == 413 || status == 422 -> {
                // Isolate a server-rejected date without blocking other days or retrying it unchanged.
                val attempt = progress.attempt
                val next = if (attempt.size > 1) {
                    progress.copy(
                        splitDates = progress.splitDates + attempt.keys,
                        batchLimit = attempt.size / 2,
                        attempt = emptyMap(),
                    )
                } else {
                    progress.copy(
                        rejected = progress.rejected + attempt,
                        splitDates = progress.splitDates - attempt.keys,
                        attempt = emptyMap(),
                        batchLimit = StateProgress.MAX_DAYS,
                    )
                }
                ledger.updateIfCurrent(id, account.revision) { it.copy(state = next, lastRelayError = INVALID_DAY) }
            }
            else -> {
                val pause = code == "ACCOUNT_SUSPENDED" || code == "ACCOUNT_INACTIVE" || code == "PAUSED"
                val delay = error.retryAfter ?: if (pause) 3600L else backoff(progress.failures)
                val next = progress.copy(
                    retryAt = now() + delay,
                    failures = (progress.failures + 1).coerceAtMost(8),
                    refreshRequired = progress.refreshRequired || status == 409 || code == "PAUSED",
                )
                val message = when {
                    pause -> "云端已暂停，稍后补传"
                    status == 429 -> "等待云端开放同步"
                    else -> "云端待重试"
                }
                ledger.updateIfCurrent(id, account.revision) { it.copy(state = next, lastRelayError = message) }
            }
        }
    }

    private fun backoff(failures: Int): Long {
        val seconds = minOf(3600L, 30L shl failures)
        return seconds + Random.nextLong(seconds / 4)
    }

    private fun StateReply.Failure.pairingMessage(): String = when {
        status == 401 -> "连接口令已失效，请使用新口令"
        status == 409 -> "连接状态已变化，请重试"
        code == "GATEWAY" || status == 503 -> "服务暂不可用，请稍后重试"
        status == 403 -> "当前账号暂时无法连接"
        status == 429 -> "连接过于频繁，请稍后再试"
        else -> "连接未成功，请检查网络并使用新口令重试"
    }

    internal companion object {
        const val INVALID_DAY = "部分日期无法上传"
        const val SESSION_CHANGED = "账号已切换，请重新连接"
        val CONFLICTS = setOf("STALE_BATCH", "SEQUENCE_CONFLICT", "BEFORE_RESET", "STATE_CHANGED")
        private val DAILY_REJECTIONS = setOf("INVALID_DAY", "METRIC_NOT_GRANTED")
    }
}
