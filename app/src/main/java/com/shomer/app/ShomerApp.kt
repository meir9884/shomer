package com.shomer.app

import android.app.Application

class ShomerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.add(this, "app process started")
        EarlyStore.prepare(this)
        BootReceiver.registerScreenOn(this)
        RecoverReceiver.schedule(this)
        ReviveJob.ensure(this)
        KeeperService.ensure(this)
    }
}
