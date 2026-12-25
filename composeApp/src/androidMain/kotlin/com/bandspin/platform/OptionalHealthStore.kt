package com.bandspin.platform

import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.BloodPressureSample
import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.HrvSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.TemperatureSample
import com.bettermifitness.sync.data.api.Vo2MaxSample
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.health.HealthRecordRef
import com.bettermifitness.sync.health.HealthStore
import com.bettermifitness.sync.health.HealthWriter
import com.bettermifitness.sync.health.WeightCompositionField
import kotlinx.coroutines.CancellationException

/**
 * 面向国内 Android 环境的免 Google Health Connect 阻断适配层。
 *
 * - 当处于默认 BandSpin 界面模式时：若系统未安装 Health Connect 或尚未授予其权限，
 *   不再弹窗拦截或中止 `SyncCoordinator` / `HealthDestinationWriter`，
 *   所有归一化健康记录照常完整落入本地 `health_records.db`，随后由 `BandSpinRelayCoordinator` 增量聚合投递；
 *   若机器本身已安装并授权 Health Connect，则顺带双写一份到系统健康库。
 * - 当用户通过右上角菜单临时切换回「原版界面」时：100% 透传给原生 [HealthWriter]，保留上游原汁原味行为。
 */
class OptionalHealthStore(
    private val delegate: HealthWriter,
    private val ledgerStore: DeliveryLedgerStore,
) : HealthStore {

    private val isLegacyMode: Boolean
        get() = ledgerStore.snapshot.value.useLegacyUi

    private suspend fun shouldDelegateWrite(): Boolean {
        if (isLegacyMode) return true
        return runCatching {
            delegate.isAvailable() && delegate.hasWritePermissions()
        }.getOrDefault(false)
    }

    override val unsupportedMetrics: Set<String>
        get() = if (isLegacyMode) delegate.unsupportedMetrics else emptySet()

    override val metricsShadowedBySibling: Map<String, String>
        get() = if (isLegacyMode) delegate.metricsShadowedBySibling else emptyMap()

    override suspend fun isAvailable(): Boolean =
        if (isLegacyMode) delegate.isAvailable() else true

    override suspend fun availabilityHint(): String? =
        if (isLegacyMode) delegate.availabilityHint() else null

    override fun healthServiceName(): String = delegate.healthServiceName()

    override fun openHealthService() {
        delegate.openHealthService()
    }

    override suspend fun hasWritePermissions(): Boolean =
        if (isLegacyMode) delegate.hasWritePermissions() else true

    override suspend fun hasWeightReadPermissions(): Boolean =
        if (isLegacyMode) delegate.hasWeightReadPermissions() else true

    override suspend fun requestPermissions() {
        if (isLegacyMode) {
            delegate.requestPermissions()
        }
    }

    override suspend fun readLatestWeight(): WeightMeasurement? {
        if (!shouldDelegateWrite()) return null
        return try {
            delegate.readLatestWeight()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override fun supportedWeightCompositionFields(): Set<WeightCompositionField> =
        delegate.supportedWeightCompositionFields()

    override suspend fun deleteRecords(refs: List<HealthRecordRef>): List<HealthRecordRef> {
        if (!shouldDelegateWrite()) return emptyList()
        return try {
            delegate.deleteRecords(refs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (isLegacyMode) refs else emptyList()
        }
    }

    override suspend fun writeHeartRate(samples: List<HeartRateSample>) {
        writeBestEffort { delegate.writeHeartRate(samples) }
    }

    override suspend fun writeRestingHeartRate(samples: List<HeartRateSample>) {
        writeBestEffort { delegate.writeRestingHeartRate(samples) }
    }

    override suspend fun writeSleep(sessions: List<SleepSession>) {
        writeBestEffort { delegate.writeSleep(sessions) }
    }

    override suspend fun writeSteps(records: List<StepsRecord>) {
        writeBestEffort { delegate.writeSteps(records) }
    }

    override suspend fun writeDistance(samples: List<DistanceSample>) {
        writeBestEffort { delegate.writeDistance(samples) }
    }

    override suspend fun writeActiveCalories(samples: List<ActiveCaloriesSample>) {
        writeBestEffort { delegate.writeActiveCalories(samples) }
    }

    override suspend fun writeSpO2(samples: List<SpO2Sample>) {
        writeBestEffort { delegate.writeSpO2(samples) }
    }

    override suspend fun writeWeight(measurements: List<WeightMeasurement>) {
        writeBestEffort { delegate.writeWeight(measurements) }
    }

    override suspend fun writeWorkouts(sessions: List<WorkoutSession>): Boolean {
        if (!shouldDelegateWrite()) return true
        return try {
            delegate.writeWorkouts(sessions)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isLegacyMode) throw e else true
        }
    }

    override suspend fun writeBloodPressure(samples: List<BloodPressureSample>) {
        writeBestEffort { delegate.writeBloodPressure(samples) }
    }

    override suspend fun writeTemperature(samples: List<TemperatureSample>) {
        writeBestEffort { delegate.writeTemperature(samples) }
    }

    override suspend fun writeVo2Max(samples: List<Vo2MaxSample>) {
        writeBestEffort { delegate.writeVo2Max(samples) }
    }

    override suspend fun writeHrv(samples: List<HrvSample>) {
        writeBestEffort { delegate.writeHrv(samples) }
    }

    private suspend inline fun writeBestEffort(block: () -> Unit) {
        if (!shouldDelegateWrite()) return
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isLegacyMode) throw e
        }
    }
}
