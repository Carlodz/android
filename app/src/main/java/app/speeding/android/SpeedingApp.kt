package app.speeding.android

import android.app.Application

class SpeedingApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        JobManager.app = this
        Relay.load()
        Engine.init(this)
    }
}
