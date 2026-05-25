package com.aruka.aramata

import android.app.Application
import com.aruka.aramata.preference.LocaleManager
import com.aruka.aramata.service.TestTelemetryManager

class AramataApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LocaleManager.initialize(this)
        TestTelemetryManager.uploadPendingSessionsAsync(this)
    }
}
