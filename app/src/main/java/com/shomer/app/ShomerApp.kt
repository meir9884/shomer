package com.shomer.app

import android.app.Application

class ShomerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        BootReceiver.registerScreenOn(this)
        RecoverReceiver.schedule(this)
        KeeperService.ensure(this)
    }
}
