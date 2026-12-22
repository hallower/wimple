package kr.blogspot.charlie0301.wimple

import android.app.Application

class WimpleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before any screen is made, or the first one would be drawn twice.
        ThemeMode.apply(ThemeMode.current(this))
        FloatingActionButtonController.replaceFormerDefault(this)
    }
}
