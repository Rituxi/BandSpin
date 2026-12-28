package com.bandspin.di

import android.content.Context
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
import com.bandspin.relay.util.currentDeviceTzOffsetMinutes
import com.bettermifitness.sync.data.localstore.HealthDestinationWriter
import com.bettermifitness.sync.data.localstore.LocalEraseListener
import com.bettermifitness.sync.data.repository.MiDailySync
import com.bettermifitness.sync.di.androidAppContext
import com.bettermifitness.sync.di.initKoin
import com.bettermifitness.sync.di.provideAndroidContext
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthStore
import com.bettermifitness.sync.health.HealthWeightReader
import com.bettermifitness.sync.sync.SyncCompletionListener
import okio.Path.Companion.toPath
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.dsl.module

fun initBandSpinKoin() {
    initKoin(extraModules = listOf(bandSpinModule()))
}

internal fun ensureBandSpinKoin(context: Context) {
    if (GlobalContext.getOrNull() == null) {
        provideAndroidContext(context)
        initBandSpinKoin()
    }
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
    single { MiDailySync(get(), ::currentDeviceTzOffsetMinutes) }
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

    single { OptionalHealthStore(delegate = get(), ledgerStore = get()) }
    single<HealthWeightReader> { get<OptionalHealthStore>() }
    single<HealthAvailability> { get<OptionalHealthStore>() }
    single<HealthPermissionRequester> { get<OptionalHealthStore>() }
    single {
        // 切换界面只影响授权提示。外部写入和删除始终使用系统实际授权。
        val health = get<HealthStore>()
        HealthDestinationWriter(
            store = get(),
            healthWriter = health,
            deleter = health,
            canWrite = health::hasWritePermissions,
        )
    }
}
