package com.bandspin.di

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.bandspin.platform.OptionalHealthStore
import com.bandspin.relay.BandSpinRelayCoordinator
import com.bandspin.relay.ledger.DataStoreRelayLedgerBackend
import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bandspin.relay.ledger.RelayLedgerBackend
import com.bandspin.relay.transport.KtorRelayUploader
import com.bandspin.relay.transport.RelayTransport
import com.bettermifitness.sync.di.androidAppContext
import com.bettermifitness.sync.di.initKoin
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthRecordDeleter
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.health.HealthStore
import com.bettermifitness.sync.health.HealthWeightReader
import okio.Path.Companion.toPath
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.mp.KoinPlatform

/**
 * 启动共享 Koin 容器并挂载 BandSpin 模块与后台增量中转监听（无需上层 Application 直接依赖 Koin 类型）。
 */
fun initBandSpinKoin() {
    initKoin(extraModules = listOf(bandSpinModule()))
    val koin = KoinPlatform.getKoin()
    koin.get<BandSpinRelayCoordinator>().startObserving(koin.get())
}

/**
 * BandSpin 专属 Koin 注入模块（作为 `extraModules` 挂载，零侵入覆盖 HealthStore 并注入增量中转引擎）。
 */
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
    single<RelayTransport> { KtorRelayUploader() }

    single {
        BandSpinRelayCoordinator(
            localStore = get(),
            session = get(),
            syncPreferences = get(),
            ledgerStore = get(),
            transport = get(),
        )
    }

    // 用免 Google Health Connect 阻断的 OptionalHealthStore 覆盖上游六个 ISP 端口绑定
    single { OptionalHealthStore(delegate = get(), ledgerStore = get()) }
    single<HealthStore> { get<OptionalHealthStore>() }
    single<HealthSampleWriter> { get<OptionalHealthStore>() }
    single<HealthWeightReader> { get<OptionalHealthStore>() }
    single<HealthAvailability> { get<OptionalHealthStore>() }
    single<HealthPermissionRequester> { get<OptionalHealthStore>() }
    single<HealthRecordDeleter> { get<OptionalHealthStore>() }
}
