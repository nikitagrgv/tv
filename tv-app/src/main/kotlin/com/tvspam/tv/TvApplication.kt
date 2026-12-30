package com.tvspam.tv

import android.app.Application

class TvApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        PairingState.init(this)
    }
}
