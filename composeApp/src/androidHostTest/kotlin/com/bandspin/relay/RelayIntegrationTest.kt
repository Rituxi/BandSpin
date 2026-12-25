package com.bandspin.relay

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.bandspin.relay.ledger.DataStoreRelayLedgerBackend
import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bandspin.relay.model.WearableSyncBatch
import com.bandspin.relay.token.ParsedConnectionToken
import com.bandspin.relay.transport.RelayTransport
import com.bandspin.relay.transport.RelayUploadResult
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.localstore.clearAccount
import com.bettermifitness.sync.data.localstore.databaseSizeBytes
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.data.localstore.heartRateForReconciliation
import com.bettermifitness.sync.data.localstore.recordCount
import com.bettermifitness.sync.data.localstore.retireRecords
import com.bettermifitness.sync.data.localstore.unretireRecords
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.sync.MetricKeys
import com.bettermifitness.sync.sync.SyncMethod
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath

class RelayIntegrationTest {
    private class CountingDriver(private val db: SqlDriver) : SqlDriver by db {
        var reads = 0
            private set

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            reads++
            return db.executeQuery(identifier, sql, mapper, parameters, binders)
        }
    }

    private class Fixture : SyncSessionPort, SyncPreferencesPort, RelayTransport {
        override var activeUserIdOrNull: String? = "a"
        override suspend fun ensureActive() = activeUserIdOrNull != null
        override val autoSync = flowOf(true)
        override val enabledMetrics = MutableStateFlow(setOf(MetricKeys.STEPS))
        override val syncRangeDays = MutableStateFlow(7)
        override suspend fun updateLastSync(timestamp: String) = Unit
        override suspend fun updateLastBackgroundSync(timestamp: String) = Unit
        override suspend fun updateLastSyncOutcome(status: String, message: String?) = Unit
        override suspend fun updateLastBackgroundSyncOutcome(status: String, message: String?) = Unit

        val requests = mutableListOf<Pair<String, WearableSyncBatch>>()
        var respond: suspend () -> RelayUploadResult = { RelayUploadResult.Delivered(204, 0, 0) }
        override suspend fun uploadBatch(
            endpoint: ParsedConnectionToken.RemoteEndpoint,
            batch: WearableSyncBatch,
        ): RelayUploadResult {
            requests += endpoint.endpointUrl to batch
            return respond()
        }

        var now = DAY + 43_200
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val dir = Files.createTempDirectory("bandspin-test-").toFile()
        val file = dir.resolve("relay.preferences_pb")
        // File.renameTo cannot replace an existing file on the Windows host. Use the
        // AndroidX Okio storage with the same preferences serializer for atomic replacement.
        val prefs = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.absolutePath.toPath() },
            scope = scope,
        )
        val ledger by lazy { DeliveryLedgerStore(DataStoreRelayLedgerBackend(prefs), scope) }
        val driver = CountingDriver(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
            .also { HealthRecordDatabase.Schema.create(it) }
        val local = LocalHealthRecordStore(HealthRecordDatabase(driver), driver)
        val relay by lazy { BandSpinRelayCoordinator(local, this, this, ledger, this, { now }, { 480 }) }

        suspend fun insert(account: String, steps: Int, at: Long = DAY) {
            val records = CloudRecordMapper.steps(
                listOf(StepsRecord(at.toString(), steps, tzIn15Min = 32)), now, null, SyncMethod.MI_CLOUD,
            )
            local.upsert(account, records)
        }
    }

    private fun exercise(test: suspend Fixture.() -> Unit) = runBlocking {
        val fixture = Fixture()
        try {
            fixture.test()
        } finally {
            fixture.job.cancelAndJoin()
            fixture.driver.close()
            fixture.file.delete()
            fixture.dir.delete()
        }
    }

    @Test
    fun denseLocalHistoryUsesOneStoreAndRepeatedSyncAddsNoRows() = exercise {
        val id = "1000000000"
        activeUserIdOrNull = id
        enabledMetrics.value = MetricKeys.ALL
        val baseline = local.databaseSizeBytes()
        val source = SyncMethod.MI_CLOUD
        val days = 14
        now = DAY + days * 86_400 - 1
        repeat(days) { index ->
            val day = DAY + index * 86_400L
            val run = "test-run-${day + 86_400}"
            val records = CloudRecordMapper.heartRate(
                List(1440) { HeartRateSample(day + it * 60, 60 + it % 40, 32) }, now, run, source,
            ) + CloudRecordMapper.spo2(
                List(96) { SpO2Sample(day + it * 900, 94 + it % 6, 32) }, now, run, source,
            ) + CloudRecordMapper.steps(
                List(96) { StepsRecord((day + it * 900).toString(), 10 + it, tzIn15Min = 32) }, now, run, source,
            ) + CloudRecordMapper.sleep(
                listOf(
                    SleepSession(
                        day - 3600, day + 7 * 3600, tzIn15Min = 32,
                        stages = List(48) {
                            val start = day - 3600 + it * 600
                            SleepStage(start, start + 600, 2 + it % 4)
                        },
                    ),
                ), now, run, source,
            )
            assertEquals(1633, local.upsert(id, records).inserted)
            if (index == days - 1) {
                relay.afterSync(id)
                assertTrue(driver.reads > 0)
                assertEquals(1633, local.upsert(id, records).duplicatesSkipped)
            }
        }
        val bytes = local.databaseSizeBytes() - baseline
        val count = local.recordCount(id)
        assertEquals(days * 1633L, count)
        val before = driver.reads
        relay.afterSync(id)
        assertEquals(0, driver.reads - before, "Unchanged records should not trigger another 14-day scan")
        assertEquals(days, ledger.currentData().account(id).lastAggregatedDays)
        assertEquals(count, local.recordCount(id))
        assertEquals(1440, relay.latestPacketForCopy(id)?.summary?.heart?.sampleCount)
        val lastDay = DAY + (days - 1) * 86_400L
        assertTrue(local.heartRateForReconciliation(id, lastDay, lastDay + 86_400, includeActive = false).isEmpty())
        val window = local.heartRateForReconciliation(id, lastDay, lastDay + 3600, includeActive = true)
        assertEquals(60, window.size)
        assertEquals(lastDay, window.first().timestampSeconds)
        assertEquals(lastDay + 3540, window.last().timestampSeconds)
        assertTrue(requests.isEmpty())
        println("Synthetic SQLite days=$days rows=$count bytes=$bytes")
    }

    @Test
    fun laterSleepReportWithShiftedStartDoesNotDoubleCountTheSameNight() = exercise {
        enabledMetrics.value = setOf(MetricKeys.SLEEP, MetricKeys.HRV)
        val start = DAY - 3600L
        val end = DAY + 7 * 3600L
        val early = SleepSession(
            DAY, end, stages = listOf(SleepStage(DAY, end, 3)), avgHrvMs = 55,
        )
        val complete = SleepSession(
            start, end, stages = listOf(SleepStage(start, DAY, 2), SleepStage(DAY, end, 3)),
        )
        for (session in listOf(early, complete)) {
            val rows = CloudRecordMapper.sleep(listOf(session), now++, null, SyncMethod.MI_CLOUD)
            assertEquals(1, local.upsert("a", rows).inserted)
        }
        val packet = assertNotNull(relay.latestPacketForCopy("a"))
        val sleep = assertNotNull(packet.summary.sleep)
        assertEquals(480, sleep.totalMin)
        assertEquals(480, sleep.inBedMin)
        assertEquals(60, sleep.deepMin)
        assertEquals(420, sleep.lightMin)
        assertEquals(55, packet.summary.heart?.hrvAvgMs)
        assertEquals(2, packet.series.sleepStages.size)
        assertEquals(2L, local.recordCount("a"))
    }

    @Test
    fun localOnlyUpgradePreservesSkipAndTileWithoutDelivering() = exercise {
        prefs.edit {
            it[booleanPreferencesKey("bandspin_onboarding_done")] = true
            it[booleanPreferencesKey("bandspin_tile_added")] = true
        }
        insert("a", 123)
        relay.afterSync("a")
        assertTrue(ledger.currentData().tileAdded)
        assertTrue(ledger.currentData().account("a").tokenOnboardingCompleted)
        assertEquals(1, ledger.currentData().account("a").lastAggregatedDays)
        assertEquals(123, relay.latestPacketForCopy("a")?.summary?.activity?.steps)
        ledger.saveConnectionToken("a", "sync_preview")
        relay.afterSync("a")
        assertTrue(requests.isEmpty())
        assertTrue(ledger.currentData().account("a").pendingDates.isEmpty())
    }

    @Test
    fun unchangedRecordsStillReachANewEndpointAndRetryAfterFailure() = exercise {
        insert("a", 321)
        relay.afterSync("a")
        assertEquals(1, ledger.currentData().account("a").lastAggregatedDays)
        assertTrue(requests.isEmpty())

        ledger.saveConnectionToken("a", ENDPOINT_A)
        respond = { RelayUploadResult.Failed("HTTP 503", retryable = true) }
        relay.afterSync("a")
        assertEquals(1, ledger.currentData().account("a").pendingDates.size)
        respond = { RelayUploadResult.Delivered(204, 0, 0) }
        relay.afterSync("a")
        assertTrue(ledger.currentData().account("a").pendingDates.isEmpty())
        val before = driver.reads
        relay.afterSync("a")
        assertEquals(before, driver.reads)
        assertEquals(2, requests.size)
    }

    @Test
    fun localScanTracksDateRangeMetricsRetirementsAndErase() = exercise {
        suspend fun checkDays(expected: Int) {
            relay.afterSync("a")
            assertEquals(expected, ledger.currentData().account("a").lastAggregatedDays)
        }
        val rows = CloudRecordMapper.heartRate(
            listOf(HeartRateSample(DAY, 74, 32)), now, null, SyncMethod.MI_CLOUD,
        )
        val fingerprints = rows.map { it.fingerprint }
        val flag = CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR
        enabledMetrics.value = setOf(MetricKeys.HEART_RATE)
        local.upsert("a", rows)
        checkDays(1)
        local.retireRecords("a", fingerprints, flag)
        checkDays(0)
        local.unretireRecords("a", fingerprints, flag)
        checkDays(1)
        local.replaceRange("a", MetricKeys.HEART_RATE, DAY, DAY + 1, emptyList())
        checkDays(0)
        local.replaceRange("a", MetricKeys.HEART_RATE, DAY, DAY + 1, rows)
        checkDays(1)
        enabledMetrics.value = setOf(MetricKeys.STEPS)
        checkDays(0)
        enabledMetrics.value = setOf(MetricKeys.HEART_RATE)
        now += 14 * 86_400L
        checkDays(0)
        syncRangeDays.value = 30
        checkDays(1)
        now += 16 * 86_400L
        checkDays(0)
        insert("a", 321, now)
        enabledMetrics.value = setOf(MetricKeys.STEPS)
        checkDays(1)
        local.clearAccount("a")
        checkDays(0)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun legacyEndpointIsNeverAssumedToBelongToTheCurrentAccount() = exercise {
        val oldKey = stringPreferencesKey("bandspin_connection_token")
        prefs.edit {
            it[oldKey] = ENDPOINT_A
            it[booleanPreferencesKey("bandspin_onboarding_done")] = true
        }
        insert("a", 301)
        relay.afterSync("a")
        val settings = ledger.currentData().account("a")
        assertFalse(settings.tokenOnboardingCompleted)
        assertNull(settings.parsedToken)
        assertNull(prefs.data.first()[oldKey])
        assertTrue(requests.isEmpty())
    }

    @Test
    fun copySwitchReLoginAndIntradayCorrectionStayIsolated() = exercise {
        insert("a", 100)
        insert("b", 900)
        ledger.saveConnectionToken("a", ENDPOINT_A)
        assertEquals(100, relay.latestPacketForCopy("a")?.summary?.activity?.steps)
        assertTrue(requests.isEmpty())
        relay.afterSync("a")
        relay.afterSync("a")
        assertEquals(1, requests.size)
        activeUserIdOrNull = "b"
        relay.afterSync("a")
        relay.afterSync("b")
        assertNull(relay.latestPacketForCopy("a"))
        assertEquals(900, relay.latestPacketForCopy("b")?.summary?.activity?.steps)
        assertEquals(1, requests.size)
        ledger.saveConnectionToken("b", ENDPOINT_B)
        relay.afterSync("b")
        activeUserIdOrNull = "a"
        relay.afterSync("a")
        insert("a", 157)
        relay.afterSync("a")
        assertEquals(listOf(ENDPOINT_A, ENDPOINT_B, ENDPOINT_A), requests.map { it.first })
        assertEquals(listOf(100, 900, 157), requests.map { it.second.days.single().summary.activity?.steps })
        ledger.saveConnectionToken("a", "")
        insert("a", 190)
        relay.afterSync("a")
        assertEquals(3, requests.size)
        assertEquals(ENDPOINT_B, ledger.currentData().account("b").rawConnectionToken)
    }

    @Test
    fun staleNetworkCompletionCannotAcknowledgeAChangedDestinationOrAccount() = exercise {
        insert("a", 333)
        ledger.saveConnectionToken("a", ENDPOINT_A)
        respond = {
            ledger.saveConnectionToken("a", ENDPOINT_B)
            RelayUploadResult.Delivered(200, 0, 0)
        }
        relay.afterSync("a")
        assertTrue(ledger.currentData().account("a").delivered.isEmpty())
        respond = {
            activeUserIdOrNull = null
            RelayUploadResult.Delivered(200, 0, 0)
        }
        relay.afterSync("a")
        assertTrue(ledger.currentData().account("a").delivered.isEmpty())
        assertEquals(listOf(ENDPOINT_A, ENDPOINT_B), requests.map { it.first })
    }

    @Test
    fun outageBeyondWindowRebuildsOnlyPendingDaysFromTheDatabase() = exercise {
        insert("a", 111)
        ledger.saveConnectionToken("a", ENDPOINT_A)
        respond = { RelayUploadResult.Failed("HTTP 503", retryable = true) }
        relay.afterSync("a")
        assertEquals(setOf("2026-05-10"), ledger.currentData().account("a").pendingDates)
        now += 45 * 86_400L
        insert("a", 222)
        insert("a", 444, DAY + 45 * 86_400L)
        respond = { RelayUploadResult.Delivered(204, 0, 0) }
        relay.afterSync("a")
        assertEquals(listOf(222, 444), requests.last().second.days.mapNotNull { it.summary.activity?.steps }.sorted())
        assertTrue(ledger.currentData().account("a").pendingDates.isEmpty())
        assertNull(ledger.currentData().account("a").lastRelayError)
        relay.afterSync("a")
        assertEquals(2, requests.size)
    }

    private companion object {
        const val DAY = 1_778_342_400L
        const val ENDPOINT_A = "https://a.example.org/ingest"
        const val ENDPOINT_B = "https://b.example.org/ingest"
    }
}
