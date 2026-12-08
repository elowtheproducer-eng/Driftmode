package com.driftmode

import android.app.Application
import com.driftmode.latency.NativeCore
import com.driftmode.settings.DriftSettings

class DriftModeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DriftSettings.init(this)
        NativeCore.initCore()
    }
}
