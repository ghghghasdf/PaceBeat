package com.pacebeat.app

import android.app.Application
import com.pacebeat.app.domain.log.DiagnosticLog

class PaceBeatApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.installCrashHandler(this)
        container = AppContainer(this)
    }
}
