package com.bettermifitness.sync.data.localstore

import com.bettermifitness.sync.sync.MetricKeys
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer

/** Companion records live in the existing account store. They have no Health Connect destination. */
internal object DailyMetrics {
    const val SLEEP_SCORE = "sleep_score"
    const val STEPS_GOAL = "steps_goal"
    const val STAND = "valid_stand"
    const val KCAL_GOAL = "active_kcal_goal"
    const val STRESS = "stress"
    const val STRESS_REPORT = "stress_daily"

    // These enrich an existing day. They cannot create a packet or establish a history range.
    val requiresMeasurement = setOf(SLEEP_SCORE, STEPS_GOAL, KCAL_GOAL)

    fun forEnabled(enabled: Set<String>, stress: Boolean = true) = buildSet {
        if (MetricKeys.SLEEP in enabled) add(SLEEP_SCORE)
        if (MetricKeys.STEPS in enabled) {
            add(STEPS_GOAL)
            add(STAND)
        }
        if (MetricKeys.ACTIVE_CALORIES in enabled) add(KCAL_GOAL)
        if (stress && MetricKeys.HEART_RATE in enabled) {
            add(STRESS_REPORT)
            add(STRESS)
        }
    }

    @Serializable
    data class StressReport(
        val min: Int? = null,
        val max: Int? = null,
        val relax: Int? = null,
        val mild: Int? = null,
        val moderate: Int? = null,
        val severe: Int? = null,
    )

    fun report(record: LocalHealthRecord) = runCatching {
        RecordPayloads.decodePayload(StressReport.serializer(), record.payloadJson)
    }.getOrNull()

    fun optionalInt(record: LocalHealthRecord, range: IntRange): Int? = if (record.payloadJson.isEmpty()) null else runCatching {
        RecordPayloads.decodePayload(Int.serializer(), record.payloadJson).takeIf { it in range }
    }.getOrNull()
}

/**
 * Read the indexed window once. Calendar reports can confirm removal independently per
 * day. A null set covers the entire window, used for a complete stream of timed samples.
 */
internal suspend fun LocalHealthRecordStore.storeDailyPoints(
    accountId: String,
    metric: String,
    fromSeconds: Long,
    toSeconds: Long,
    records: List<LocalHealthRecord>,
    confirmedDates: Set<Long>?,
    preservePayloadDates: Set<Long> = emptySet(),
): UpsertResult = mutex.withLock {
    var inserted = 0
    var corrected = 0
    var retired = false
    queries.transaction {
        val previous = queries.getRecordsByMetricRange(accountId, metric, fromSeconds, toSeconds)
            .executeAsList().associateByTo(mutableMapOf()) { it.timestampSeconds }
        for (incoming in records) {
            val old = previous.remove(incoming.timestampSeconds)
            val record = if (old != null && incoming.payloadJson.isEmpty() && incoming.timestampSeconds in preservePayloadDates) {
                incoming.copy(payloadJson = old.payloadJson)
            } else incoming
            if (old?.toLocalHealthRecord()?.hasSameContentAs(record) == true) continue
            // Restoring a retired point is a visible correction even if the value is unchanged.
            if (insertOrUpdateDailyPoint(accountId, record)) inserted++ else corrected++
        }
        for (old in previous.values) {
            if (confirmedDates != null && old.timestampSeconds !in confirmedDates) continue
            queries.setDestinationState(DestinationState.RETIRED.name, accountId, old.fingerprint, RecordDestination.HEALTH.name)
            retired = true
        }
    }
    if (inserted > 0 || corrected > 0 || retired) markContentChanged()
    UpsertResult(inserted, records.size - inserted - corrected, corrected)
}
