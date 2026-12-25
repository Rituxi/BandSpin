package com.bandspin.platform

import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.health.HealthStore
import com.bettermifitness.sync.health.HealthWriter
import kotlinx.coroutines.CancellationException

/** Local sync is available without Health Connect. The legacy UI keeps its own permission flow. */
class OptionalHealthStore(
    private val delegate: HealthWriter,
    private val ledgerStore: DeliveryLedgerStore,
) : HealthStore by delegate {
    private suspend fun legacyMode() = (ledgerStore.snapshot.value ?: ledgerStore.currentData()).useLegacyUi

    override suspend fun isAvailable(): Boolean = !legacyMode() || delegate.isAvailable()

    override suspend fun requestPermissions() {
        if (legacyMode()) delegate.requestPermissions()
    }

    suspend fun canWriteToHealth(): Boolean = legacyMode() || delegate.hasWritePermissions()

    override suspend fun readLatestWeight(): WeightMeasurement? {
        if (legacyMode()) return delegate.readLatestWeight()
        return try {
            if (delegate.hasWeightReadPermissions()) delegate.readLatestWeight() else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}
