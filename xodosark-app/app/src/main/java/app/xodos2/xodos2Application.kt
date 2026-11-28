package app.xodos2

import androidx.appcompat.app.AppCompatDelegate
import com.termux.x11.LorieApp

class xodos2Application : LorieApp() {
    override fun onCreate() {
        // Force dark mode on every API level, including Android 7.
        // Call BEFORE super.onCreate() so it applies to the first activity.
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)

        super.onCreate()
        X11Runtime.initInMainProcess(this)
    }
}