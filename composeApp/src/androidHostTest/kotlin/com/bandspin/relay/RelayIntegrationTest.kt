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
import com.bandspin.relay.model.StressPoint
import com.bandspin.relay.model.StressSummary
import com.bandspin.relay.state.StateApi
import com.bandspin.relay.state.StateCheckpoint
import com.bandspin.relay.state.StateDelivery
import com.bandspin.relay.state.StatePolicy
import com.bandspin.relay.state.StateReply
import com.bandspin.relay.token.ParsedConnectionToken
import com.bandspin.relay.transport.RelayTransport
import com.bandspin.relay.transport.RelayUploadResult
import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.MiDailyRow
import com.bettermifitness.sync.data.api.MiDailyStream
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.export.LocalDataCsvExporter
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.DailyMetrics
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.localstore.clearAccount
import com.bettermifitness.sync.data.localstore.databaseSizeBytes
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.data.localstore.exportRecords
import com.bettermifitness.sync.data.localstore.heartRateForReconciliation
import com.bettermifitness.sync.data.localstore.pendingCount
import com.bettermifitness.sync.data.localstore.recordCount
import com.bettermifitness.sync.data.localstore.retireRecords
import com.bettermifitness.sync.data.localstore.unretireRecords
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.data.repository.MiDailySync
import com.bettermifitness.sync.data.repository.SessionChangedDuringSyncException
import com.bettermifitness.sync.data.repository.SharedAuthRefresh
import com.bettermifitness.sync.data.repository.SyncRunState
import com.bettermifitness.sync.data.secrets.SecretStore
import com.bettermifitness.sync.sync.MetricKeys
import com.bettermifitness.sync.sync.SyncMethod
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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

    private data class Upload(val sequence: Long, val manual: Boolean, val batch: WearableSyncBatch)

    private class Fixture : SyncSessionPort, SyncPreferencesPort, RelayTransport, StateApi, SecretStore {
        val secrets = mutableMapOf<String, String>()
        override suspend fun put(key: String, value: String) { secrets[key] = value }
        override suspend fun get(key: String) = secrets[key]
        override suspend fun remove(key: String) { secrets.remove(key) }
        val uploads = mutableListOf<Upload>()
        var statusReads = 0
        var onStatus: suspend () -> StateReply = { StateReply.Success(server) }
        var server = StateCheckpoint(
            id = "st_fixture", generation = 1, metrics = setOf("activity"), lastSequence = 0, detailFrom = "2026-01-01",
            usedToday = 0, available = 16, nextQuotaAt = Instant.fromEpochSeconds(DAY), nextAutoAt = Instant.fromEpochSeconds(DAY),
            nextManualAt = Instant.fromEpochSeconds(DAY), policy = StatePolicy(true, 60, 300, 40, 90, 1),
        )
        var onExchange: suspend () -> StateReply = { StateReply.Success(server, WRITER) }
        var onUpload: suspend (Long) -> StateReply = { success(it) }
        fun success(sequence: Long): StateReply {
            server = server.copy(lastSequence = sequence, lastSyncAt = Instant.fromEpochSeconds(now))
            return StateReply.Success(server)
        }

        override suspend fun exchange(code: String): StateReply = onExchange()
        override suspend fun status(writer: String): StateReply {
            statusReads++
            assertEquals(WRITER, writer)
            return onStatus()
        }
        override suspend fun upload(writer: String, sequence: Long, manual: Boolean, batch: WearableSyncBatch): StateReply {
            assertEquals(WRITER, writer)
            uploads += Upload(sequence, manual, batch)
            return onUpload(sequence)
        }

        suspend fun connect() = assertNull(relay.configure("a", CODE))
        suspend fun account() = ledger.currentData().account("a")
        override var activeSessionGeneration = 1L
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
        val local = LocalHealthRecordStore(HealthRecordDatabase(driver), driver, ledger)
        fun coordinator() = BandSpinRelayCoordinator(
            local, this, this, ledger, this, StateDelivery(ledger, this, this) { now }, { now }, { 480 },
        )
        val relay by lazy { coordinator() }

        suspend fun BandSpinRelayCoordinator.afterSync(id: String) = afterSync(id, userInitiated = true)

        suspend fun insert(account: String, steps: Int, at: Long = DAY) {
            val records = CloudRecordMapper.steps(
                listOf(StepsRecord(at.toString(), steps, tzIn15Min = 32)), now, null, SyncMethod.MI_CLOUD,
            )
            local.upsert(account, records)
        }

        suspend fun dailyRows(
            at: Long = DAY,
            days: Int = 1,
            read: (MiDailyStream, Long, Long) -> List<MiDailyRow>?,
        ) = MiDailySync(local) { 480 }.sync(
            run = SyncRunState(
                SyncMethod.MI_CLOUD, "a", null, { error("network disabled") },
                SharedAuthRefresh { error("no credentials") }, { activeUserIdOrNull == "a" },
            ),
            from = Instant.fromEpochSeconds(at).toString(),
            to = Instant.fromEpochSeconds(at + days * 86400L - 1).toString(),
            enabled = enabledMetrics.value,
            sleepRows = emptyList(),
            fetch = { stream, start, end -> read(stream, start, end) },
        )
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
    fun staleNetworkCompletionCannotAcknowledgeAChangedSyncWindow() = exercise {
        insert("a", 334)
        ledger.saveConnectionToken("a", ENDPOINT_A)
        respond = {
            syncRangeDays.value = 30
            RelayUploadResult.Delivered(200, 0, 0)
        }
        relay.afterSync("a")
        assertTrue(ledger.currentData().account("a").delivered.isEmpty())
        assertEquals(setOf(DATE), ledger.currentData().account("a").pendingDates)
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

    @Test
    fun pairingBindsOnlyTheExchangedSecretAndSeparatesRemoteMetricsFromCopy() = exercise {
        enabledMetrics.value = MetricKeys.ALL
        insert("a", 123)
        val hr = CloudRecordMapper.heartRate(listOf(HeartRateSample(DAY, 71, 32)), now, null, SyncMethod.MI_CLOUD)
        local.upsert("a", hr)
        connect()
        assertEquals(listOf(WRITER), secrets.values.toList())
        assertTrue(account().rawConnectionToken.isEmpty())
        assertFalse(file.readBytes().decodeToString().contains(WRITER))
        assertFalse(file.readBytes().decodeToString().contains(CODE))
        relay.afterSync("a", userInitiated = false)
        val first = uploads.single()
        assertFalse(first.manual)
        assertEquals(1L, first.sequence)
        assertEquals(123, first.batch.days.single().summary.activity?.steps)
        assertNull(first.batch.days.single().summary.heart)
        assertEquals(71, relay.latestPacketForCopy("a")?.summary?.heart?.avgBpm)
        assertEquals(1L, account().state?.checkpoint?.lastSequence)
        coordinator().afterSync("a")
        assertEquals(1, uploads.size)
        assertEquals(0, statusReads)
        activeUserIdOrNull = "b"
        insert("b", 500)
        relay.afterSync("b")
        assertNull(ledger.currentData().account("b").state)
        assertEquals(1, uploads.size)
        activeUserIdOrNull = "a"
        val old = account()
        onExchange = { StateReply.Failure(401, "PAIR_EXPIRED") }
        assertEquals("连接口令已失效，请使用新口令", relay.configure("a", CODE))
        onExchange = { StateReply.Failure(409, "STATE_CHANGED") }
        assertEquals("连接状态已变化，请重试", relay.configure("a", CODE))
        assertEquals(old, account())
        assertNull(relay.configure("a", ""))
        assertTrue(secrets.isEmpty())
        assertNull(account().state)
        insert("a", 124)
        relay.afterSync("a")
        assertEquals(1, uploads.size)
    }

    @Test
    fun lostReceiptSurvivesRestartAndAChangeBackToTheOldValue() = exercise {
        insert("a", 100)
        connect()
        relay.afterSync("a")
        insert("a", 120)
        onUpload = { sequence ->
            success(sequence) // accepted by the server, response lost in transit
            StateReply.Failure(0, "UNCONFIRMED")
        }
        relay.afterSync("a")
        assertEquals(setOf(DATE), account().pendingDates)
        coordinator().afterSync("a")
        assertEquals(2, uploads.size)
        now += 60
        coordinator().afterSync("a")
        assertEquals(listOf(1L, 2L, 2L), uploads.map { it.sequence })
        assertEquals(uploads[1].batch.days, uploads[2].batch.days)
        now += 120
        insert("a", 100)
        onUpload = { success(it) }
        coordinator().afterSync("a")
        assertEquals(3L, uploads.last().sequence)
        assertEquals(100, uploads.last().batch.days.single().summary.activity?.steps)
        assertTrue(account().pendingDates.isEmpty())
        assertEquals(0, statusReads)
    }

    @Test
    fun aDayRemovedBeforeItsFirstUploadIsNotAWithdrawal() = exercise {
        server = server.copy(nextManualAt = Instant.fromEpochSeconds(now + 60))
        connect()
        insert("a", 123)
        relay.afterSync("a")
        assertEquals(setOf(DATE), account().pendingDates)
        local.replaceRange("a", MetricKeys.STEPS, DAY, DAY + 1, emptyList())
        now += 60
        coordinator().afterSync("a")
        assertTrue(uploads.isEmpty())
        assertTrue(account().pendingDates.isEmpty())
        assertTrue(assertNotNull(account().state).queuedMetrics.isEmpty())
    }

    @Test
    fun onlyAnObservedWithdrawalRemovesACloudDay() = exercise {
        insert("a", 123)
        connect()
        relay.afterSync("a")
        enabledMetrics.value = setOf(MetricKeys.SLEEP)
        relay.afterSync("a")
        assertEquals(1, uploads.size)
        enabledMetrics.value = setOf(MetricKeys.STEPS)
        local.replaceRange("a", MetricKeys.STEPS, DAY, DAY + 1, emptyList())
        relay.afterSync("a")
        assertEquals(listOf(DATE), uploads.last().batch.withdrawnDates)
        assertTrue(uploads.last().batch.days.isEmpty())
        assertTrue(account().delivered.isEmpty())
        coordinator().afterSync("a")
        assertEquals(2, uploads.size)
        // A retired row can only return through an authoritative replacement.
        val restored = CloudRecordMapper.steps(
            listOf(StepsRecord(DAY.toString(), 321, tzIn15Min = 32)), now, null, SyncMethod.MI_CLOUD,
        )
        local.replaceRange("a", MetricKeys.STEPS, DAY, DAY + 1, restored)
        assertEquals(321, relay.latestPacketForCopy("a")?.summary?.activity?.steps)
        relay.afterSync("a")
        assertEquals(3L, uploads.last().sequence)
        local.clearAccount("a")
        coordinator().afterSync("a")
        assertEquals(3, uploads.size)
        insert("a", 222)
        coordinator().afterSync("a")
        assertEquals(4L, uploads.last().sequence)
    }

    @Test
    fun cooldownQuotaAndRevocationSurviveRepeatedTapsAndRestart() = exercise {
        server = server.copy(
            available = 0,
            nextQuotaAt = Instant.fromEpochSeconds(now + 60),
            nextAutoAt = Instant.fromEpochSeconds(now + 3600),
            nextManualAt = Instant.fromEpochSeconds(now + 300),
        )
        connect()
        insert("a", 12)
        relay.afterSync("a")
        assertTrue(uploads.isEmpty())
        assertEquals(setOf(DATE), account().pendingDates)
        now += 120
        coordinator().afterSync("a")
        assertTrue(uploads.isEmpty())
        now += 180
        insert("a", 24)
        relay.afterSync("a", userInitiated = false)
        assertTrue(uploads.isEmpty())
        onUpload = { StateReply.Failure(429, "QUOTA", 600) }
        relay.afterSync("a")
        assertTrue(uploads.single().manual)
        assertEquals(24, uploads.single().batch.days.single().summary.activity?.steps)
        insert("a", 42)
        now += 599
        coordinator().afterSync("a")
        assertEquals(1, uploads.size)
        now++
        onUpload = { StateReply.Failure(403, "GATEWAY", 20) }
        relay.afterSync("a")
        assertEquals(2L, uploads.last().sequence)
        assertFalse(account().requiresReconnect)
        now += 20
        onUpload = { StateReply.Failure(401, "REVOKED") }
        relay.afterSync("a")
        assertTrue(account().requiresReconnect)
        assertTrue(secrets.isEmpty())
        now += 3600
        insert("a", 66)
        coordinator().afterSync("a")
        assertEquals(3, uploads.size)
        assertEquals(66, relay.latestPacketForCopy("a")?.summary?.activity?.steps)
    }

    @Test
    fun conflictRefreshesProgressAndRegeneratesOnlyPostResetDates() = exercise {
        insert("a", 25)
        insert("a", 12, DAY - 86_400)
        connect()
        onUpload = {
            if (uploads.size == 1) {
                server = server.copy(minDate = DATE, lastSequence = 9)
                StateReply.Failure(409, "BEFORE_RESET")
            } else success(it)
        }
        relay.afterSync("a")
        assertEquals(1, statusReads)
        assertEquals(2, uploads.first().batch.days.size)
        assertEquals(listOf(1L, 10L), uploads.map { it.sequence })
        assertEquals(DATE, uploads.last().batch.days.single().date)
        assertTrue(account().pendingDates.isEmpty())
        assertEquals(2, local.recordCount("a"))
        coordinator().afterSync("a")
        assertEquals(2, uploads.size)
    }

    @Test
    fun lateResponseCannotAcknowledgeAnotherGenerationOrSameAccountRelogin() = exercise {
        insert("a", 32)
        connect()
        onUpload = { StateReply.Success(server.copy(lastSequence = it, generation = 2)) }
        relay.afterSync("a")
        assertTrue(account().delivered.isEmpty())
        now += 60
        onUpload = {
            activeSessionGeneration++
            success(it)
        }
        relay.afterSync("a")
        assertTrue(account().delivered.isEmpty())
        assertEquals(setOf(DATE), account().pendingDates)
        onExchange = {
            activeSessionGeneration++
            StateReply.Success(server.copy(generation = 2), "unused")
        }
        assertNotNull(relay.configure("a", CODE))
        assertEquals(1L, account().state?.checkpoint?.generation)
        assertEquals(listOf(WRITER), secrets.values.toList())
    }

    @Test
    fun disconnectCancelsOnlyTheRelayChild() = exercise {
        insert("a", 27)
        connect()
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Boolean>()
        onUpload = {
            started.complete(Unit)
            CompletableDeferred<StateReply>().await()
        }
        val task = scope.launch {
            relay.afterSync("a")
            finished.complete(true)
        }
        started.await()
        assertNull(relay.configure("a", ""))
        task.join()
        assertTrue(finished.isCompleted)
        assertFalse(relay.isRelaying.value)
        assertTrue(secrets.isEmpty())
        assertNull(account().state)
    }

    @Test
    fun olderHistoryIsOptInAndCanResumeAcrossMonthsWithoutRepostingTheRollingWindow() = exercise {
        repeat(76) { insert("a", 100 + it, DAY - it * 86_400L) }
        connect()
        relay.afterSync("a")
        assertEquals(14, uploads.single().batch.days.size)
        val offer = assertNotNull(relay.historyOffer("a"))
        assertTrue(relay.queueHistory("a", account().revision, offer))
        assertFalse(relay.queueHistory("a", account().revision, offer))
        onUpload = { StateReply.Failure(503, "UNAVAILABLE", 30) }
        relay.afterSync("a")
        assertEquals(30, account().pendingDates.size)
        assertEquals(30, uploads.last().batch.days.size)
        now += 30
        onUpload = { success(it) }
        repeat(4) { coordinator().afterSync("a") }
        assertEquals(listOf(1L, 2L, 2L, 3L, 4L), uploads.map { it.sequence })
        val all = uploads.filterIndexed { i, _ -> i != 1 }.flatMap { it.batch.days }
        assertEquals(76, all.size)
        assertEquals(76, all.distinctBy { it.date }.size)
        assertTrue(uploads.all { it.batch.days.size <= 30 && it.batch.days.map { d -> d.date.take(7) }.distinct().size <= 3 })
        assertTrue(account().pendingDates.isEmpty())
        assertNull(relay.historyOffer("a"))
        assertNull(relay.historyOffer("b"))
    }

    @Test
    fun interruptedHistorySurvivesTemporarilyDisablingItsMetrics() = exercise {
        server = server.copy(metrics = setOf("activity", "heart"))
        insert("a", 400, DAY - 35 * 86_400L)
        connect()
        assertTrue(relay.queueHistory("a", account().revision, assertNotNull(relay.historyOffer("a"))))
        onUpload = { StateReply.Failure(503, "UNAVAILABLE", 30) }
        relay.afterSync("a")
        val pending = uploads.single().batch.days
        now += 30
        for (metric in listOf(MetricKeys.SLEEP, MetricKeys.HEART_RATE)) {
            enabledMetrics.value = setOf(metric)
            coordinator().afterSync("a")
            assertEquals(1, uploads.size)
            assertEquals(setOf(pending.single().date), account().pendingDates)
        }
        enabledMetrics.value = setOf(MetricKeys.STEPS)
        onUpload = { success(it) }
        coordinator().afterSync("a")
        assertEquals(pending, uploads.last().batch.days)
        assertEquals(listOf(1L, 1L), uploads.map { it.sequence })
        assertTrue(account().pendingDates.isEmpty())
    }

    @Test
    fun pausedStepsDoNotBlockEarlierHeartRateHistory() = exercise {
        server = server.copy(metrics = setOf("activity", "heart"), nextManualAt = Instant.fromEpochSeconds(now + 60))
        enabledMetrics.value = setOf(MetricKeys.STEPS, MetricKeys.HEART_RATE)
        repeat(30) { insert("a", 400, DAY - (14 + it) * 86_400L) }
        // One heart-rate day predates this page, the other leaves the rolling window at midnight.
        val heart = listOf(50, 13).map { HeartRateSample(DAY - it * 86_400L, 71, 32) }
        local.upsert("a", CloudRecordMapper.heartRate(heart, now, null, SyncMethod.MI_CLOUD))
        connect()
        assertTrue(relay.queueHistory("a", account().revision, assertNotNull(relay.historyOffer("a"))))
        relay.afterSync("a")
        assertTrue(uploads.isEmpty())
        assertEquals(31, account().pendingDates.size)
        now += 86_400
        enabledMetrics.value = setOf(MetricKeys.HEART_RATE)
        repeat(2) { coordinator().afterSync("a") }
        val sent = uploads.flatMap { it.batch.days }
        assertEquals(listOf(71, 71), sent.map { it.summary.heart?.avgBpm })
        assertTrue(sent.all { it.summary.activity == null })
        assertEquals(30, account().pendingDates.size)
        enabledMetrics.value = setOf(MetricKeys.STEPS, MetricKeys.HEART_RATE)
        coordinator().afterSync("a")
        assertEquals(30, uploads.last().batch.days.size)
        assertTrue(uploads.last().batch.days.all { it.summary.activity?.steps == 400 })
        assertTrue(uploads.all { it.batch.withdrawnDates.isEmpty() })
        assertTrue(account().pendingDates.isEmpty())
        assertTrue(assertNotNull(account().state).queuedMetrics.isEmpty())
    }

    @Test
    fun resetFloorSurvivesReconnectionAndExcludesPreResetBackfill() = exercise {
        server = server.copy(minDate = "2026-05-11")
        connect()
        insert("a", 5)
        insert("a", 3, DAY - 40 * 86_400L)
        relay.afterSync("a")
        assertTrue(uploads.isEmpty())
        assertNull(relay.historyOffer("a"))
        assertEquals(5, relay.latestPacketForCopy("a")?.summary?.activity?.steps)
        now += 86_400
        insert("a", 7, DAY + 86_400L)
        coordinator().afterSync("a")
        assertEquals("2026-05-11", uploads.single().batch.days.single().date)
        assertNull(relay.historyOffer("a"))
        assertEquals(3L, local.recordCount("a"))
    }

    @Test
    fun oneRejectedDayDoesNotBlockTheOthersOrLoop() = exercise {
        insert("a", 50)
        insert("a", 80, DAY - 86_400)
        connect()
        onUpload = { seq ->
            if (uploads.last().batch.days.any { it.summary.activity?.steps == 80 }) {
                StateReply.Failure(422, "INVALID_DAY")
            } else success(seq)
        }
        repeat(6) { coordinator().afterSync("a") }
        assertEquals(listOf(2, 1, 1), uploads.map { it.batch.days.size })
        assertEquals(setOf("2026-05-09"), account().pendingDates)
        assertEquals(setOf(DATE), account().delivered.keys)
        insert("a", 81, DAY - 86_400)
        coordinator().afterSync("a")
        assertEquals(4, uploads.size)
        assertTrue(account().pendingDates.isEmpty())
        assertNull(account().lastRelayError)
    }

    @Test
    fun invalidYesterdayIsIsolatedEvenWhenTodayChangesBetweenQuotaSlots() = exercise {
        insert("a", 80, DAY - 86_400)
        connect()
        onUpload = { seq ->
            if (uploads.last().batch.days.any { it.date == "2026-05-09" }) {
                StateReply.Failure(422, "INVALID_DAY")
            } else {
                server = server.copy(nextManualAt = Instant.fromEpochSeconds(now + 300))
                success(seq)
            }
        }
        repeat(5) {
            insert("a", 100 + it)
            coordinator().afterSync("a")
            now += 300
        }
        assertEquals(setOf("2026-05-09"), account().state?.rejected?.keys)
        assertEquals(setOf("2026-05-09"), account().pendingDates)
        assertEquals(104, uploads.last().batch.days.single().summary.activity?.steps)
        assertEquals(2, uploads.count { upload -> upload.batch.days.any { it.date == "2026-05-09" } })
    }

    @Test
    fun disabledCloudIsRefreshedOnlyWithOutstandingData() = exercise {
        server = server.copy(policy = server.policy.copy(enabled = false))
        connect()
        relay.afterSync("a")
        assertEquals(0, statusReads)
        insert("a", 120)
        relay.afterSync("a")
        assertEquals(1, statusReads)
        repeat(3) { coordinator().afterSync("a") }
        assertEquals(1, statusReads)
        assertTrue(uploads.isEmpty())
        server = server.copy(policy = server.policy.copy(enabled = true))
        now += 3600
        coordinator().afterSync("a")
        assertEquals(2, statusReads)
        assertEquals(1, uploads.size)
        assertTrue(account().pendingDates.isEmpty())
    }

    @Test
    fun suspendedAccountAndConflictingSequenceResumeWithCurrentData() = exercise {
        insert("a", 50)
        connect()
        onUpload = { StateReply.Failure(403, "ACCOUNT_SUSPENDED") }
        relay.afterSync("a")
        assertFalse(account().requiresReconnect)
        now += 3599
        insert("a", 55)
        relay.afterSync("a")
        assertEquals(1, uploads.size)
        now++
        server = server.copy(lastSequence = 8)
        onUpload = { if (it < 9) StateReply.Failure(409, "STALE_BATCH") else success(it) }
        coordinator().afterSync("a")
        assertEquals(1, statusReads)
        assertEquals(listOf(1L, 2L, 9L), uploads.map { it.sequence })
        assertEquals(55, uploads.last().batch.days.single().summary.activity?.steps)
        assertTrue(account().pendingDates.isEmpty())
    }

    @Test
    fun newMainSleepBypassesOrdinaryPacingButItsCorrectionsWait() = exercise {
        server = server.copy(
            metrics = setOf("sleep", "activity"),
            nextAutoAt = Instant.fromEpochSeconds(now + 3600),
        )
        enabledMetrics.value = setOf(MetricKeys.STEPS, MetricKeys.SLEEP, MetricKeys.HRV)
        insert("a", 42)
        connect()
        relay.afterSync("a", false)
        assertTrue(uploads.isEmpty())
        val sleep = SleepSession(
            startTime = DAY - 3600, endTime = DAY + 7 * 3600, tzIn15Min = 32, avgHrvMs = 54,
            stages = listOf(SleepStage(DAY - 3600, DAY + 7 * 3600, 2)),
        )
        val rows = CloudRecordMapper.sleep(listOf(sleep), now, null, SyncMethod.MI_CLOUD)
        local.upsert("a", rows)
        relay.afterSync("a", false)
        assertNotNull(uploads.single().batch.days.single().summary.sleep)
        assertNull(uploads.single().batch.days.single().summary.heart)
        insert("a", 43)
        coordinator().afterSync("a", false)
        assertEquals(1, uploads.size)
        assertEquals(setOf(DATE), account().pendingDates)
        now += 3600
        relay.afterSync("a", false)
        assertEquals(2, uploads.size)
    }

    @Test
    fun recoveryCombinesSmallSqlPagesAndKeepsRecentDataInTheFirstBatch() = exercise {
        repeat(41) { insert("a", 200 + it, DAY - it * 86_400L) }
        server = server.copy(nextManualAt = Instant.fromEpochSeconds(now + 300))
        connect()
        relay.afterSync("a")
        val offer = assertNotNull(relay.historyOffer("a"))
        assertTrue(relay.queueHistory("a", account().revision, offer))
        relay.afterSync("a")
        assertEquals(41, account().pendingDates.size)
        assertTrue(uploads.isEmpty())
        now += 300
        onUpload = { StateReply.Failure(503, "UNAVAILABLE", 30) }
        coordinator().afterSync("a")
        val first = uploads.single().batch.days
        assertEquals(30, first.size)
        assertEquals(DATE, first.last().date)
        now += 30
        onUpload = {
            server = server.copy(nextManualAt = Instant.fromEpochSeconds(now + 300))
            success(it)
        }
        coordinator().afterSync("a")
        assertEquals(first, uploads.last().batch.days)
        assertEquals(11, account().pendingDates.size)
        now += 300
        coordinator().afterSync("a")
        assertEquals(listOf(1L, 1L, 2L), uploads.map { it.sequence })
        assertEquals(11, uploads.last().batch.days.size)
        assertEquals(41, (first + uploads.last().batch.days).distinctBy { it.date }.size)
        assertTrue(account().pendingDates.isEmpty())
    }

    @Test
    fun aCorrectedHistoricalDayLeavesRejectionWithoutRefillingTheRest() = exercise {
        val older = DAY - 25 * 86_400L
        insert("a", 400, older)
        connect()
        assertTrue(relay.queueHistory("a", account().revision, assertNotNull(relay.historyOffer("a"))))
        onUpload = { StateReply.Failure(422, "INVALID_DAY") }
        relay.afterSync("a")
        val reads = driver.reads
        relay.afterSync("a")
        assertEquals(reads, driver.reads)
        assertEquals(1, uploads.size)
        insert("a", 401, older)
        onUpload = { success(it) }
        relay.afterSync("a")
        assertEquals(401, uploads.last().batch.days.single().summary.activity?.steps)
        assertEquals(2, uploads.size)
        assertTrue(account().pendingDates.isEmpty())
        assertNull(account().lastRelayError)
    }

    @Test
    fun upgradeUsesExistingWriterAndSequenceEvenIfOnlyNativeDailyFieldsChange() = exercise {
        val standard = setOf("heart", "oxygen", "activity", "sleep", "workouts")
        server = server.copy(metrics = standard)
        enabledMetrics.value = setOf(MetricKeys.STEPS, MetricKeys.ACTIVE_CALORIES, MetricKeys.SLEEP, MetricKeys.HEART_RATE)
        insert("a", 120)
        val sleep = listOf(-1 to 3, 4 to 8, 13 to 14).map { (start, end) ->
            val bed = DAY + start * 3600
            val wake = DAY + end * 3600
            SleepSession(bed, wake, stages = listOf(SleepStage(bed, wake, 2)), tzIn15Min = 32)
        }
        local.upsert("a", CloudRecordMapper.sleep(sleep, now, null, SyncMethod.MI_CLOUD))
        local.upsert("a", CloudRecordMapper.activeCalories(
            listOf(ActiveCaloriesSample(DAY, DAY + 3599, 215.0, 32)), now, null, SyncMethod.MI_CLOUD,
        ))
        connect()
        relay.afterSync("a")
        val first = uploads.single().batch.days.single()
        assertNull(first.summary.sleep?.score)
        assertNull(first.summary.activity?.stepsGoal)
        val original = account()
        val pendingBefore = local.pendingCount("a")
        // The upgrade reads an old persisted receipt without any capability metadata.
        ledger.updateIfCurrent("a", original.revision) {
            it.copy(state = it.state!!.copy(capabilitiesCheckedAt = 0))
        }
        onExchange = { error("must not re-pair") }
        server = server.copy(policy = server.policy.copy(metrics = standard + "stress"))
        val label = DAY + 28800
        val called = mutableListOf<MiDailyStream>()
        fun load(stream: MiDailyStream, start: Long, end: Long): List<MiDailyRow> {
            called += stream
            if (stream == MiDailyStream.STRESS_POINTS) {
                assertEquals(DAY - 1, start)
                assertEquals(DAY + 86399, end)
                return listOf(
                    miRow(DAY + 1, """{"stress":72,"grade":4}"""),
                    miRow(DAY + 2, """{"stress":10,"grade":1}"""),
                    miRow(DAY + 86398, """{"stress":91}"""),
                    miRow(DAY - 30, """{"stress":67}"""),
                    miRow(DAY + 60, """{"stress":0}"""),
                )
            }
            assertEquals(label - 86400, start)
            assertEquals(label, end)
            val value = when (stream) {
                MiDailyStream.SLEEP -> """{"sleep_score":86}"""
                MiDailyStream.GOALS -> """{"date_time":$label,"goal_items":[{"field":1,"target_value":7300},
                    {"field":2,"target_value":425,"achieved_value":215}],
                    "stand_goal":{"field":3,"achieved_value":0,"target_value":12}}"""
                MiDailyStream.CALORIES -> """{"calories":215}"""
                MiDailyStream.STAND -> """{"count":0}"""
                MiDailyStream.STRESS -> """{"avg_stress":43,"min_stress":8,"max_stress":96,
                    "stress_scale":{"relax":32,"mild":10,"moderate":3,"severe":0}}"""
            }
            return listOf(miRow(label, value))
        }
        dailyRows(read = ::load)
        assertEquals(MiDailyStream.entries.toSet(), called.toSet())
        assertEquals(pendingBefore, local.pendingCount("a"))
        coordinator().afterSync("a", userInitiated = false)
        val next = uploads.last().batch.days.single()
        assertEquals(listOf(1L, 2L), uploads.map { it.sequence })
        assertEquals(1, statusReads)
        assertEquals(original.revision, account().revision)
        assertEquals(original.state!!.checkpoint.generation, account().state!!.checkpoint.generation)
        assertEquals(standard, account().state!!.checkpoint.metrics)
        assertEquals(listOf(WRITER), secrets.values.toList())
        assertEquals(DATE, next.date)
        assertEquals(86, next.summary.sleep?.score)
        assertEquals(480, next.summary.sleep?.totalMin)
        assertEquals(1, next.summary.sleep?.napCount)
        assertEquals(7300, next.summary.activity?.stepsGoal)
        assertEquals(425, next.summary.activity?.activeKcalGoal)
        assertEquals(0, next.summary.activity?.standCount)
        assertEquals(12, next.summary.activity?.standGoal)
        assertEquals(StressSummary(43, 8, 96, 2, 32, 10, 3, 0), next.summary.stress)
        assertEquals(listOf(StressPoint(0, 10, 1), StressPoint(1439, 91)), next.series.stressPts)
        val csv = LocalDataCsvExporter.csvFiles(local.exportRecords("a"), now).associate { it.name to it.content }
        assertTrue(csv.getValue("valid_stand.csv").contains("$DATE,0,12,mi_cloud"))
        assertTrue(csv.getValue("sleep_score.csv").contains("$DATE,86,mi_cloud"))
        assertTrue(csv.getValue("stress_daily.csv").contains("$DATE,43,8,96,32,10,3,0,mi_cloud"))
        assertTrue(csv.getValue("stress.csv").contains(",10,1,mi_cloud"))
        assertTrue(csv.getValue("stress.csv").contains(",91,,mi_cloud"))
        assertTrue(local.exportRecords("b").isEmpty())
        val revision = local.contentRevision()
        dailyRows(read = ::load)
        assertEquals(revision, local.contentRevision())
        coordinator().afterSync("a")
        assertEquals(2, uploads.size)
        assertEquals(1, statusReads)
        enabledMetrics.value -= MetricKeys.HEART_RATE
        enabledMetrics.value -= MetricKeys.STEPS
        called.clear()
        dailyRows(read = ::load)
        assertTrue(MiDailyStream.STRESS !in called && MiDailyStream.STRESS_POINTS !in called)
        assertTrue(MiDailyStream.STAND !in called)
        coordinator().afterSync("a")
        val reduced = uploads.last().batch.days.single()
        assertNull(reduced.summary.stress)
        assertTrue(reduced.series.stressPts.isEmpty())
        assertNull(reduced.summary.activity?.stepsGoal)
        assertNull(reduced.summary.activity?.standCount)
        assertNull(reduced.summary.activity?.standGoal)
        assertEquals(425, reduced.summary.activity?.activeKcalGoal)
    }

    @Test
    fun capabilityProbeRespectsBackoffAndTheSequenceOfAnUnknownOutcome() = exercise {
        connect()
        insert("a", 35)
        onUpload = { seq ->
            success(seq)
            StateReply.Failure(0, "UNCONFIRMED")
        }
        relay.afterSync("a")
        val before = account()
        assertEquals(1L, before.state?.issued)
        ledger.updateIfCurrent("a", before.revision) {
            it.copy(state = it.state!!.copy(capabilitiesCheckedAt = 0))
        }
        now += 60
        onStatus = { StateReply.Failure(429, "QUOTA", 120) }
        coordinator().afterSync("a")
        assertEquals(1, statusReads)
        assertEquals(before.state?.attempt, account().state?.attempt)
        now += 119
        relay.afterSync("a")
        assertEquals(1, statusReads)
        assertEquals(1, uploads.size)
        now++
        server = server.copy(policy = server.policy.copy(metrics = setOf("stress")))
        onStatus = { StateReply.Success(server) }
        onUpload = { success(it) }
        relay.afterSync("a")
        assertEquals(2, statusReads)
        assertEquals(listOf(1L, 1L), uploads.map { it.sequence })
        assertEquals(before.revision, account().revision)
        assertFalse(account().requiresReconnect)
    }

    @Test
    fun serviceRollbackRebuildsOnlyWhenTheSameWriterConfirmsLegacyCapabilities() = exercise {
        server = server.copy(metrics = setOf("heart", "oxygen", "activity", "sleep", "workouts"),
            policy = server.policy.copy(metrics = setOf("stress")))
        enabledMetrics.value = setOf(MetricKeys.STEPS, MetricKeys.HEART_RATE)
        connect()
        insert("a", 50)
        dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.STRESS_POINTS) listOf(miRow(DAY + 2, """{"stress":57}""")) else emptyList()
        }
        val before = account()
        server = server.copy(policy = server.policy.copy(metrics = emptySet()))
        onUpload = { seq ->
            if (seq == 1L) StateReply.Failure(403, "METRIC_NOT_GRANTED") else success(seq)
        }
        relay.afterSync("a")
        assertEquals(1, statusReads)
        assertEquals(listOf(1L, 2L), uploads.map { it.sequence })
        assertEquals(57, uploads.first().batch.days.single().summary.stress?.avgScore)
        assertNull(uploads.last().batch.days.single().summary.stress)
        assertEquals(50, uploads.last().batch.days.single().summary.activity?.steps)
        assertEquals(before.revision, account().revision)
        assertEquals(WRITER, secrets.values.single())
        assertFalse(account().requiresReconnect)
        // A later v1 receipt may announce the restored service before the next daily probe.
        server = server.copy(policy = server.policy.copy(metrics = setOf("stress")))
        insert("a", 60)
        relay.afterSync("a")
        assertEquals(57, uploads.last().batch.days.single().summary.stress?.avgScore)
        assertEquals(1, statusReads)
    }

    @Test
    fun denseStressUsesTwoRangeReadsOnRepeatAndReconcilesBothEndsOfTheDay() = exercise {
        enabledMetrics.value = setOf(MetricKeys.HEART_RATE)
        server = server.copy(metrics = setOf("sleep", "heart", "oxygen", "activity", "workouts"),
            policy = server.policy.copy(metrics = setOf("stress")))
        connect()
        val points = List(1440) { index ->
            val time = if (index == 1439) DAY + 86399 else DAY + 60 * index
            miRow(time, """{"stress_value":${index % 100 + 1},"grade":${index % 4 + 1}}""")
        }
        suspend fun sync(rows: List<MiDailyRow>) = dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.STRESS_POINTS) rows else emptyList()
        }
        assertEquals(1440, sync(points))
        relay.afterSync("a")
        val day = uploads.single().batch.days.single()
        assertEquals(1440, day.summary.stress?.sampleCount)
        assertEquals((0..1439).toList(), day.series.stressPts.map { it.min })
        val bytes = day.canonicalContentJson().encodeToByteArray().size
        assertTrue(bytes < 128 * 1024)
        val before = driver.reads
        assertEquals(1440, sync(points))
        relay.afterSync("a")
        assertEquals(2, driver.reads - before)
        assertEquals(1, uploads.size)
        assertEquals(1440L, local.recordCount("a"))
        assertEquals(0L, local.pendingCount("a"))
        sync(points.subList(1, 1439))
        relay.afterSync("a")
        assertEquals(1438, uploads.last().batch.days.single().summary.stress?.sampleCount)
        sync(points)
        relay.afterSync("a")
        assertEquals(1440, uploads.last().batch.days.single().summary.stress?.sampleCount)
        assertEquals(1440L, local.recordCount("a"))
        assertEquals(0L, local.pendingCount("a"))
        println("Synthetic stress minutes=1440 canonicalBytes=$bytes repeatReads=2")
    }

    @Test
    fun switchingAccountsDuringTheReportRequestDoesNotStoreEitherAccountsData() = exercise {
        enabledMetrics.value = setOf(MetricKeys.STEPS)
        val time = DAY + 28800
        assertFailsWith<SessionChangedDuringSyncException> {
            dailyRows { stream, _, _ ->
                assertEquals(MiDailyStream.GOALS, stream)
                activeUserIdOrNull = "b"
                listOf(miRow(time, """{"date_time":$time,"stand_goal":{"field":3,"achieved_value":6}}"""))
            }
        }
        assertTrue(local.exportRecords("a").isEmpty())
        assertTrue(local.exportRecords("b").isEmpty())
        assertTrue(uploads.isEmpty())
    }

    @Test
    fun activityCountFollowsTheReportEvenWhenTheGoalStillSaysZero() = exercise {
        enabledMetrics.value = setOf(MetricKeys.STEPS)
        server = server.copy(policy = server.policy.copy(metrics = setOf("stress")))
        connect()
        val label = DAY + 28800
        val original = account()
        onExchange = { error("must not re-pair") }
        fun count(value: Int) = listOf(miRow(label, """{"count":$value}"""))
        suspend fun sync(report: List<MiDailyRow>?, achieved: Int = 0) {
            dailyRows { stream, _, _ ->
                when (stream) {
                    MiDailyStream.GOALS -> listOf(miRow(label,
                        """{"date_time":$label,"stand_goal":{"field":3,"achieved_value":$achieved,"target_value":12}}"""))
                    MiDailyStream.STAND -> report
                    else -> error("disabled source")
                }
            }
            relay.afterSync("a")
        }
        sync(emptyList())
        assertTrue(uploads.isEmpty(), "A target alone cannot create an activity reading")
        sync(count(0))
        assertEquals(0, uploads.single().batch.days.single().summary.activity?.standCount)
        sync(count(3))
        val updated = uploads.last().batch.days.single().summary.activity
        assertEquals(3, updated?.standCount)
        assertEquals(12, updated?.standGoal)
        assertEquals(original.revision, account().revision)
        sync(null)
        sync(count(25))
        sync(count(3))
        assertEquals(listOf(1L, 2L), uploads.map { it.sequence })
        assertEquals(3, relay.latestPacketForCopy("a")?.summary?.activity?.standCount)
        sync(count(0), achieved = 3)
        assertEquals(0, uploads.last().batch.days.single().summary.activity?.standCount)
        assertEquals(3, uploads.size)
    }

    @Test
    fun standaloneStandReportWorksWithoutStepSamplesAndDoesNotBorrowTheProfileTarget() = exercise {
        enabledMetrics.value = setOf(MetricKeys.STEPS)
        server = server.copy(policy = server.policy.copy(metrics = setOf("stress")))
        connect()
        val label = DAY + 28800
        dailyRows { stream, _, _ ->
            when (stream) {
                MiDailyStream.GOALS -> listOf(miRow(label, """{"date_time":$label,"goal_items":[{"field":4,"achieved_value":20}]}"""))
                MiDailyStream.STAND -> listOf(miRow(label, """{"count":6}"""))
                else -> error("disabled source")
            }
        }
        relay.afterSync("a")
        val day = uploads.single().batch.days.single()
        assertEquals(6, day.summary.activity?.standCount)
        assertNull(day.summary.activity?.standGoal)
        assertNull(day.summary.activity?.steps)
        assertTrue(day.series.steps1h.isEmpty())
        dailyRows { _, _, _ -> emptyList() }
        relay.afterSync("a")
        assertEquals(listOf(day.date), uploads.last().batch.withdrawnDates)
    }

    @Test
    fun conflictingDailyReportsProtectOnlyTheirOwnDate() = exercise {
        enabledMetrics.value = setOf(MetricKeys.STEPS, MetricKeys.HEART_RATE)
        server = server.copy(metrics = setOf("heart", "oxygen", "activity", "sleep", "workouts"),
            policy = server.policy.copy(metrics = setOf("stress")))
        connect()
        val label = DAY + 28800
        val first = label - 2 * 86400
        fun stand(day: Long, count: Int) = miRow(day, """{"count":$count}""")
        fun stress(day: Long, score: Int) = miRow(day, """{"avg_stress":$score}""")
        dailyRows(DAY - 2 * 86400, days = 3) { stream, _, _ ->
            when (stream) {
                MiDailyStream.STAND -> listOf(stand(first, 2), stand(first + 86400, 4))
                MiDailyStream.STRESS -> listOf(stress(first, 32), stress(first + 86400, 44))
                else -> emptyList()
            }
        }
        relay.afterSync("a")
        val prior = uploads.single().batch.days
        assertEquals(2, prior.size)
        dailyRows(DAY - 2 * 86400, days = 3) { stream, _, _ ->
            when (stream) {
                MiDailyStream.STAND -> listOf(stand(first, 5), stand(first, 6), stand(label, 0), stand(label, 0))
                MiDailyStream.STRESS -> listOf(stress(first, 51), stress(first, 52), stress(label, 37))
                else -> emptyList()
            }
        }
        relay.afterSync("a")
        assertEquals(2, uploads.size)
        val update = uploads.last().batch
        assertEquals(listOf(prior.last().date), update.withdrawnDates)
        val fresh = update.days.single()
        assertEquals(DATE, fresh.date)
        assertEquals(0, fresh.summary.activity?.standCount)
        assertEquals(37, fresh.summary.stress?.avgScore)
        assertEquals(listOf(2.0, 0.0), local.recordsInRange("a", DailyMetrics.STAND, first, label).map { it.value })
    }

    @Test
    fun aGoalAloneDoesNotOfferEmptyHistoryOrHideTheGoalWhenStepsArrive() = exercise {
        server = server.copy(policy = server.policy.copy(metrics = setOf("stress")))
        connect()
        val old = DAY - 40 * 86400L
        val label = old + 28800
        val measured = dailyRows(old) { stream, _, _ ->
            if (stream == MiDailyStream.GOALS) listOf(
                miRow(label, """{"date_time":$label,"goal_items":[{"field":1,"target_value":6700}]}"""),
            ) else emptyList()
        }
        assertNull(relay.historyOffer("a"))
        assertEquals(0, measured)
        insert("a", 260, old)
        val history = assertNotNull(relay.historyOffer("a"))
        assertTrue(relay.queueHistory("a", account().revision, history))
        relay.afterSync("a")
        val day = uploads.single().batch.days.single()
        assertEquals(260, day.summary.activity?.steps)
        assertEquals(6700, day.summary.activity?.stepsGoal)
    }

    @Test
    fun aTemporaryGoalOutageDoesNotEraseTheSameDaysConfirmedStandTarget() = exercise {
        val label = DAY + 28800
        dailyRows { stream, _, _ ->
            when (stream) {
                MiDailyStream.GOALS -> listOf(miRow(label, """{"date_time":$label,"stand_goal":{"field":3,"target_value":12}}"""))
                MiDailyStream.STAND -> listOf(miRow(label, """{"count":0}"""))
                else -> null
            }
        }
        assertEquals(12, relay.latestPacketForCopy("a")?.summary?.activity?.standGoal)
        dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.STAND) listOf(miRow(label, """{"count":3}""")) else null
        }
        val updated = relay.latestPacketForCopy("a")?.summary?.activity
        assertEquals(3, updated?.standCount)
        assertEquals(12, updated?.standGoal)
        dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.GOALS) listOf(miRow(label, """{"date_time":${label - 86400}}""")) else emptyList()
        }
        assertEquals(updated, relay.latestPacketForCopy("a")?.summary?.activity)
        dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.STAND) listOf(miRow(label, """{"count":3}""")) else emptyList()
        }
        assertNull(relay.latestPacketForCopy("a")?.summary?.activity?.standGoal)
        assertTrue(uploads.isEmpty())
    }

    @Test
    fun aPausedLegacyReceiptCanLearnOfResumeWithOnlyNewDailyData() = exercise {
        server = server.copy(policy = server.policy.copy(enabled = false))
        connect()
        val original = account()
        ledger.updateIfCurrent("a", original.revision) { it.copy(state = it.state!!.copy(capabilitiesCheckedAt = 0)) }
        server = server.copy(policy = server.policy.copy(enabled = true, metrics = setOf("stress")))
        val label = DAY + 28800
        dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.STAND) listOf(miRow(label, """{"count":4}""")) else emptyList()
        }
        relay.afterSync("a")
        assertEquals(1, statusReads)
        assertEquals(4, uploads.single().batch.days.single().summary.activity?.standCount)
        assertEquals(original.revision, account().revision)
    }

    @Test
    fun legacyServerAndCustomAuthorizationsNeverReceiveStressOrLoseAnExistingWriter() = exercise {
        enabledMetrics.value = setOf(MetricKeys.HEART_RATE, MetricKeys.STEPS)
        insert("a", 225)
        server = server.copy(metrics = setOf("heart", "oxygen", "sleep", "activity", "workouts"))
        connect()
        dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.STRESS_POINTS) listOf(miRow(DAY + 360, """{"stress":83}""")) else null
        }
        relay.afterSync("a")
        assertNull(uploads.single().batch.days.single().summary.stress)
        assertEquals(83, relay.latestPacketForCopy("a")?.summary?.stress?.avgScore)
        now += 86400
        coordinator().afterSync("a")
        assertEquals(1, statusReads)
        assertEquals(1, uploads.size)
        server = server.copy(policy = server.policy.copy(metrics = setOf("stress")))
        now += 86400
        coordinator().afterSync("a")
        assertEquals(2, statusReads)
        assertEquals(83, uploads.last().batch.days.single().summary.stress?.avgScore)
        server = server.copy(metrics = setOf("activity", "heart"), generation = 2, lastSequence = 0)
        connect()
        relay.afterSync("a")
        assertNull(uploads.last().batch.days.single().summary.stress)
        assertFalse(account().requiresReconnect)
        assertNull(relay.configure("a", ENDPOINT_A))
        relay.afterSync("a")
        assertNull(requests.single().second.days.single().summary.stress)
    }

    @Test
    fun invalidStressReadingsDoNotWithdrawConfirmedDataOrBlockOtherDays() = exercise {
        enabledMetrics.value = setOf(MetricKeys.HEART_RATE)
        server = server.copy(metrics = setOf("heart", "oxygen", "sleep", "activity", "workouts"),
            policy = server.policy.copy(metrics = setOf("stress")))
        connect()
        val yesterday = DAY - 86400
        suspend fun sync(report: String, sample: String, includeYesterday: Boolean) {
            dailyRows(yesterday, days = 2) { stream, _, _ ->
                if (stream == MiDailyStream.STRESS) listOf(miRow(DAY + 28800, report))
                else buildList {
                    add(miRow(DAY + 120, sample))
                    if (includeYesterday) add(miRow(yesterday + 120, """{"stress":35}"""))
                    add(miRow(yesterday - 5, """{"bpm":80}""")) // Outside the requested range.
                }
            }
            relay.afterSync("a")
        }
        sync("""{"avg_stress":48}""", """{"stress":49}""", true)
        val days = uploads.single().batch.days
        assertEquals(2, days.size)
        sync("""{"avg_stress":null}""", """{"stress":0}""", false)
        val update = uploads.last().batch
        assertEquals(listOf(days.first().date), update.withdrawnDates)
        assertTrue(update.days.isEmpty())
        assertEquals(days.last(), relay.latestPacketForCopy("a"))
        sync("""{"avg_stress":51}""", """{"stress":52}""", false)
        assertEquals(51, uploads.last().batch.days.single().summary.stress?.avgScore)
        assertEquals(52, uploads.last().batch.days.single().series.stressPts.single().score)
    }

    @Test
    fun incompleteNativeStreamsPreserveHistoryAndCompleteDeletionWithdrawsOnlyRealDays() = exercise {
        server = server.copy(metrics = setOf("heart", "oxygen", "sleep", "activity", "workouts"),
            policy = server.policy.copy(metrics = setOf("stress")))
        enabledMetrics.value = setOf(MetricKeys.HEART_RATE)
        connect()
        val old = DAY - 40 * 86400L
        dailyRows(old) { stream, _, _ ->
            if (stream == MiDailyStream.STRESS_POINTS) listOf(
                miRow(old + 2, """{"stress":1}"""), miRow(old + 90, """{"stress":100,"grade":4}"""),
            ) else emptyList()
        }
        assertEquals(0L, local.pendingCount("a"))
        assertEquals(0L, local.recordCount("b"))
        val history = assertNotNull(relay.historyOffer("a"))
        assertTrue(relay.queueHistory("a", account().revision, history))
        relay.afterSync("a")
        val archived = uploads.single().batch.days.single()
        assertEquals(StressSummary(51, 1, 100, 2), archived.summary.stress)
        assertNull(archived.summary.heart)
        dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.STRESS_POINTS) listOf(miRow(DAY + 20, """{"stress":82}""")) else null
        }
        relay.afterSync("a")
        val expected = uploads.size
        dailyRows { _, _, _ -> null }
        coordinator().afterSync("a")
        assertEquals(expected, uploads.size)
        dailyRows { stream, _, _ ->
            if (stream == MiDailyStream.STRESS_POINTS) listOf(miRow(DAY + 20, """{"bpm":81}""")) else null
        }
        coordinator().afterSync("a")
        assertEquals(expected, uploads.size)
        dailyRows { _, _, _ -> emptyList() }
        coordinator().afterSync("a")
        assertEquals(listOf(DATE), uploads.last().batch.withdrawnDates)
        assertEquals(0L, local.pendingCount("a"))
        assertTrue(local.retirePending("a", setOf(DailyMetrics.STRESS)).isEmpty())
        assertNull(relay.latestPacketForCopy("a"))
    }

    private fun miRow(time: Long, value: String) = MiDailyRow(time, Json.parseToJsonElement(value).jsonObject)

    private companion object {
        const val DAY = 1_778_342_400L
        const val DATE = "2026-05-10"
        const val CODE = "stp_0123456789abcdef0123456789abcdef"
        const val WRITER = "stw_test_only_never_written_to_plain_preferences"
        const val ENDPOINT_A = "https://a.example.org/ingest"
        const val ENDPOINT_B = "https://b.example.org/ingest"
    }
}
