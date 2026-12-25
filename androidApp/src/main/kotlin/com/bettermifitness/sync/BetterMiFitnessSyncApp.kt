package com.bettermifitness.sync

import android.app.Application
import com.bandspin.di.initBandSpinKoin
import com.bettermifitness.sync.di.provideAndroidContext
import com.bettermifitness.sync.sync.HistorySyncWork

class BetterMiFitnessSyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        provideAndroidContext(this)
        AutoSyncPlatform.init(this)
        initBandSpinKoin()
        AutoSyncSchedule.restore()
        AndroidForegroundAutoSync.register()
        HistorySyncWork.observe(this)
    }
}
