package com.nuanke.focus

import android.app.Application
import com.nuanke.focus.data.AppStore

open class NuankeApplication : Application() {
    internal var guardAlarm: ((Long) -> Unit)? = null
    open val store: AppStore by lazy { AppStore(applicationContext) }
    val diary: com.nuanke.focus.diary.DiaryRepository by lazy { com.nuanke.focus.diary.DiaryRepository(applicationContext) }

    override fun onCreate() {
        super.onCreate()
        StartupCrashGuard.install(this)
        com.nuanke.focus.diary.DailyBackup.catchUp(this)
    }
}
