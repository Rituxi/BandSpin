package com.bandspin.relay.state

import com.bandspin.relay.model.DailyPacket
import com.bandspin.relay.model.WearableSyncBatch
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.util.LocalCalendarMath
import kotlinx.serialization.Serializable

/** The database supplies the payload. Fingerprints bind an issued sequence to its exact business content. */
@Serializable
data class StateProgress(
    val checkpoint: StateCheckpoint,
    val issued: Long = checkpoint.lastSequence,
    val attempt: Map<String, String> = emptyMap(),
    // A day waiting for its first quota slot cannot authorize a cloud withdrawal.
    val queuedMetrics: Map<String, Set<String>> = emptyMap(),
    val sentMetrics: Map<String, Set<String>> = emptyMap(),
    val events: Map<String, Set<Long>> = emptyMap(),
    val retryAt: Long = 0,
    val failures: Int = 0,
    val refreshRequired: Boolean = false,
    val batchLimit: Int = MAX_DAYS,
    val splitDates: Set<String> = emptySet(),
    val rejected: Map<String, String> = emptyMap(),
    val history: StateHistory? = null,
    val capabilitiesCheckedAt: Long = 0,
) {
    internal val secretName: String get() = "bandspin_state_${checkpoint.id}_${checkpoint.generation}"

    // Finish isolating a rejected batch across cooldowns. A changing current day
    // must not keep getting mixed back into a half that has yet to be tested.
    internal fun nextBatch(changes: List<DayChange>, now: Long): List<DayChange> {
        if (splitDates.isNotEmpty()) {
            val (split, other) = changes.partition { it.date in splitDates }
            val urgent = other.filter { it.priority(now, events[it.date].orEmpty()) }
            if (urgent.isNotEmpty()) return urgent.firstBatch(MAX_DAYS)
            if (split.isNotEmpty()) return split.firstBatch(batchLimit)
        }
        return changes.firstBatch(MAX_DAYS)
    }

    internal fun ready(now: Long, manual: Boolean, changes: List<DayChange>): Boolean {
        if (now < retryAt || !checkpoint.policy.enabled) return false
        if (checkpoint.available == 0 && now < checkpoint.nextQuotaAt.epochSeconds) return false
        val next = if (manual) checkpoint.nextManualAt.epochSeconds else checkpoint.nextAutoAt.epochSeconds - 60
        return now >= next || changes.any { it.priority(now, events[it.date].orEmpty()) }
    }

    internal fun refreshed(next: StateCheckpoint) = copy(
        checkpoint = next,
        issued = maxOf(issued, next.lastSequence),
        attempt = emptyMap(),
        refreshRequired = !next.policy.enabled,
        failures = 0,
        retryAt = 0,
    )

    internal fun trimmed(keep: (String) -> Boolean) = copy(
        sentMetrics = sentMetrics.filterKeys(keep),
        events = events.filterKeys(keep),
        rejected = rejected.filterKeys(keep),
    )

    companion object {
        const val MAX_DAYS = 30
    }
}

/** Half-open range of older local days the user explicitly chose to send, newest first. */
@Serializable
data class StateHistory(val from: Long, val before: Long) {
    val active get() = from < before
    val firstDate get() = LocalCalendarMath.formatEpochDay(from)
    val lastDate get() = LocalCalendarMath.formatEpochDay(before - 1)
}

internal class DayChange(val date: String, val packet: DailyPacket?) {
    val hash: String = packet?.contentSha256().orEmpty()
    fun hasDailyReports(): Boolean {
        val summary = packet?.summary ?: return false
        return summary.stress != null || summary.sleep?.score != null || summary.activity?.stepsGoal != null ||
            summary.activity?.activeKcalGoal != null || summary.activity?.standCount != null
    }
    val size: Int by lazy {
        packet?.let { WearableSyncSchema.json.encodeToString(DailyPacket.serializer(), it).encodeToByteArray().size }
            ?: date.length + 2
    }

    // A main sleep is one event per wake day. Revisions to the same sleep or workout are ordinary changes.
    fun events(): Set<Long> = buildSet {
        val summary = packet?.summary ?: return@buildSet
        if (summary.sleep?.wakeTimeSec != null) add(SLEEP)
        summary.workouts.forEach { add(it.startSec) }
    }

    fun priority(now: Long, previous: Set<Long>): Boolean {
        val summary = packet?.summary ?: return false
        val today = LocalCalendarMath.epochSecondsToEpochDay(now, 8 * 3600)
        val day = LocalCalendarMath.parseIsoDateToEpochDay(date) ?: return false
        if (day !in (today - 1)..today) return false
        fun recent(end: Long) = end > now - 48 * 3600 && end <= now
        val sleep = summary.sleep
        if (sleep?.wakeTimeSec != null && sleep.totalMin > 0 && SLEEP !in previous && recent(sleep.wakeTimeSec)) {
            return true
        }
        return summary.workouts.any { it.startSec !in previous && it.endSec > it.startSec && recent(it.endSec) }
    }

    companion object {
        private const val SLEEP = -1L
        const val DAY_BYTES = 128 * 1024
    }
}

internal fun List<DayChange>.batch(now: Long) = WearableSyncBatch(
    sentAt = now,
    days = mapNotNull { it.packet }.sortedBy { it.date },
    withdrawnDates = filter { it.packet == null }.map { it.date }.sorted(),
)

// Leave ample space for the envelope, array separators and both field names.
private fun List<DayChange>.firstBatch(limit: Int): List<DayChange> {
    val months = mutableSetOf<String>()
    var bytes = 1024
    return take(limit).takeWhile {
        months.add(it.date.take(7))
        bytes += it.size + 1
        months.size <= 3 && bytes <= 1536 * 1024
    }
}
