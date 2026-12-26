package com.bandspin.di

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.bandspin.platform.OptionalHealthStore
import com.bandspin.relay.BandSpinRelayCoordinator
import com.bandspin.relay.ledger.DataStoreRelayLedgerBackend
import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bandspin.relay.ledger.RelayLedgerBackend
import com.bandspin.relay.state.KtorStateApi
import com.bandspin.relay.state.StateApi
import com.bandspin.relay.state.StateDelivery
import com.bandspin.relay.transport.KtorRelayUploader
import com.bandspin.relay.transport.RelayTransport
import com.bettermifitness.sync.data.localstore.HealthDestinationWriter
import com.bettermifitness.sync.data.localstore.LocalEraseListener
import com.bettermifitness.sync.di.androidAppContext
import com.bettermifitness.sync.di.initKoin
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthWeightReader
import com.bettermifitness.sync.sync.SyncCompletionListener
import okio.Path.Companion.toPath
import org.koin.core.module.Module
import org.koin.dsl.module

fun initBandSpinKoin() {
    initKoin(extraModules = listOf(bandSpinModule()))
}

fun bandSpinModule(): Module = module {
    single<RelayLedgerBackend> {
        val context = androidAppContext()
        val store = PreferenceDataStoreFactory.createWithPath(
            produceFile = {
                context.filesDir
                    .resolve("bandspin_relay_prefs.preferences_pb")
                    .absolutePath
                    .toPath()
            },
        )
        DataStoreRelayLedgerBackend(store)
    }

    single { DeliveryLedgerStore(backend = get()) }
    single<LocalEraseListener> { get<DeliveryLedgerStore>() }
    single<RelayTransport> { KtorRelayUploader() }
    single<StateApi> { KtorStateApi() }
    single { StateDelivery(get(), get(), get()) }

    single {
        BandSpinRelayCoordinator(
            localStore = get(),
            session = get(),
            syncPreferences = get(),
            ledgerStore = get(),
            transport = get(),
            stateDelivery = get(),
        )
    }

    single<SyncCompletionListener> { get<BandSpinRelayCoordinator>() }

    // 保留上游写入器和删除器，仅让本机同步门控可选。
    single { OptionalHealthStore(delegate = get(), ledgerStore = get()) }
    single<HealthWeightReader> { get<OptionalHealthStore>() }
    single<HealthAvailability> { get<OptionalHealthStore>() }
    single<HealthPermissionRequester> { get<OptionalHealthStore>() }
    single {
        val optional = get<OptionalHealthStore>()
        HealthDestinationWriter(
            store = get(),
            healthWriter = get(),
            deleter = get(),
            canWrite = optional::canWriteToHealth,
        )
    }
}
