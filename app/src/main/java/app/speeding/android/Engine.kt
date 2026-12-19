package app.speeding.android

import android.app.Application
import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL

/** The video engine: yt-dlp (with Python) and FFmpeg, bundled inside the app. */
object Engine {
    @Volatile var ready = false
    @Volatile var failed = false
    @Volatile var msg = "starting"
    @Volatile var version = ""
    @Volatile var updating = false

    fun init(app: Application) {
        Thread {
            try {
                YoutubeDL.init(app)
                FFmpeg.init(app)
                version = YoutubeDL.version(app) ?: ""
                ready = true
                msg = ""
                JobManager.pump()
            } catch (e: Throwable) {
                failed = true
                msg = e.message ?: e.javaClass.simpleName
                return@Thread
            }
            // sites change all the time: look for a newer yt-dlp at most twice a day
            if (System.currentTimeMillis() - Store.lastEngineCheck > 12 * 3600 * 1000L) {
                update(app)
            }
        }.start()
    }

    /** returns "updated", "uptodate" or "updatefail" */
    fun update(ctx: Context): String {
        if (!ready || updating) return "updatefail"
        updating = true
        return try {
            val r = YoutubeDL.updateYoutubeDL(ctx)
            Store.lastEngineCheck = System.currentTimeMillis()
            version = YoutubeDL.version(ctx) ?: version
            if (r == YoutubeDL.UpdateStatus.DONE) "updated" else "uptodate"
        } catch (e: Throwable) {
            "updatefail"
        } finally {
            updating = false
        }
    }
}
