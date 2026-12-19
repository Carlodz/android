package app.speeding.android

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.media.MediaScannerConnection
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

class Job(val id: String, val url: String, val mode: String) {
    val t = System.currentTimeMillis()
    @Volatile var name: String = url
    /** run | done | fail | paused */
    @Volatile var state = "run"
    /** a thread is working on it right now (state "run" without this = waiting for a free slot) */
    @Volatile var active = false
    @Volatile var pct = 0.0
    @Volatile var got = 0L
    @Volatile var size = 0L
    @Volatile var speed = 0L
    @Volatile var eta = -1L
    @Volatile var msg = ""
    @Volatile var out = ""
    @Volatile var saved = ""
    @Volatile var removed = false
    // video and audio come as two streams: the second one starts from zero again
    @Volatile var base = 0L
    @Volatile var lastDl = 0L
    @Volatile var lastTot = 0L
}

/**
 * Downloads on the phone. Same engine and the same options as SPEEDING for Windows (yt-dlp + FFmpeg),
 * the same "mode" words: auto | audio | q720 ... optionally followed by .mp4 / .mkv / .mp3 ...
 */
object JobManager {
    lateinit var app: Application
    private val jobs = ArrayList<Job>()
    private val pool = Executors.newCachedThreadPool()

    private val MODE = Regex("^(auto|audio|all|q\\d{3,4})(?:\\.([a-z0-9]{3,4}))?$")
    private val VID = listOf("mp4", "mkv", "webm", "mov", "avi")
    private val AUD = listOf("mp3", "m4a", "opus", "wav", "flac", "aac")
    private val URLRE = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)

    fun parseMode(m: String): Pair<String, String?> {
        val x = MODE.find(m) ?: return Pair("auto", null)
        return Pair(x.groupValues[1], x.groupValues[2].ifEmpty { null })
    }

    fun list(): List<Job> = synchronized(jobs) { ArrayList(jobs) }
    fun find(id: String): Job? = synchronized(jobs) { jobs.firstOrNull { it.id == id } }
    fun activeCount(): Int = synchronized(jobs) { jobs.count { it.active } }
    fun waitingCount(): Int = synchronized(jobs) { jobs.count { it.state == "run" && !it.active } }

    fun add(url: String, mode: String): Boolean {
        val u = url.trim()
        if (!URLRE.matches(u)) return false
        synchronized(jobs) {
            if (jobs.any { it.url == u && it.state == "run" }) return false
            jobs.add(Job(UUID.randomUUID().toString(), u, mode))
        }
        pump()
        return true
    }

    fun pause(id: String) {
        val j = find(id) ?: return
        if (j.state != "run") return
        j.state = "paused"
        if (j.active) YoutubeDL.destroyProcessById(j.id)
    }

    fun resume(id: String) {
        val j = find(id) ?: return
        if (j.state != "paused" && j.state != "fail") return
        j.state = "run"
        j.msg = ""
        pump()
    }

    fun remove(id: String) {
        val j = find(id) ?: return
        j.removed = true
        if (j.state == "run") j.state = "paused"
        if (j.active) YoutubeDL.destroyProcessById(j.id) else dir(j).deleteRecursively()
        synchronized(jobs) { jobs.remove(j) }
    }

    fun pump() {
        if (!Engine.ready) return
        val start = ArrayList<Job>()
        synchronized(jobs) {
            var running = jobs.count { it.active }
            for (j in jobs) {
                if (running >= Store.jobs) break
                if (j.state == "run" && !j.active) {
                    j.active = true
                    running++
                    start.add(j)
                }
            }
        }
        for (j in start) {
            startService()
            pool.execute { runJob(j) }
        }
    }

    private fun startService() {
        try {
            ContextCompat.startForegroundService(app, android.content.Intent(app, DownloadService::class.java))
        } catch (e: Throwable) {
            // the system may refuse while the app is in the background: the download still runs while the process lives
        }
    }

    private fun dir(j: Job) = File(app.getExternalFilesDir(null) ?: app.filesDir, "dl/" + j.id)

    private fun request(j: Job, d: File): YoutubeDLRequest {
        val (base, ext) = parseMode(j.mode)
        val r = YoutubeDLRequest(j.url)
        val h = Regex("^q(\\d+)$").find(base)?.groupValues?.get(1)
        val sel = if (h != null) "bv*[height<=$h]+ba/b[height<=$h]/bv*+ba/b" else "bv*+ba/b"
        if (base == "audio") {
            r.addOption("-x")
            r.addOption("--audio-format", if (ext != null && AUD.contains(ext)) ext else "mp3")
            r.addOption("--audio-quality", "0")
        } else {
            val c = if (ext != null && VID.contains(ext)) ext else "mp4"
            // mp4/mov: H.264 + AAC (plays everywhere) | webm: VP9 + Opus | mkv: the best available, no re-encoding | avi: converted at the end
            val sort = when (c) {
                "webm" -> "res,fps,vcodec:vp9,acodec:opus"
                "mkv" -> "res,fps"
                else -> "res,fps,vcodec:h264,acodec:aac"
            }
            r.addOption("-f", sel)
            r.addOption("-S", sort)
            if (c == "avi") r.addOption("--recode-video", "avi") else r.addOption("--merge-output-format", c)
            if (c == "mp4" || c == "mov") r.addOption("--postprocessor-args", "Merger+ffmpeg_o:-c:a aac -b:a 192k")
        }
        r.addOption("-N", Store.threads.toString())
        if (Store.limit > 0) r.addOption("--limit-rate", (Store.limit * 1048576L).toString())
        r.addOption("--newline")
        r.addOption(if (base == "all") "--yes-playlist" else "--no-playlist")
        r.addOption("--windows-filenames")
        r.addOption("--no-mtime")
        r.addOption("--retries", "10")
        r.addOption("--fragment-retries", "10")
        r.addOption(
            "--progress-template",
            "P|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s|%(progress.fragment_index)s|%(progress.fragment_count)s"
        )
        r.addOption("--print", "before_dl:T|%(title)s")
        r.addOption("--print", "after_move:F|%(filepath)s")
        r.addOption("--no-quiet")
        r.addOption("--progress")
        r.addOption("-o", File(d, "%(title).150s.%(ext)s").absolutePath)
        return r
    }

    private fun runJob(j: Job) {
        try {
            j.msg = ""
            val d = dir(j)
            d.mkdirs()
            YoutubeDL.execute(request(j, d), j.id, false) { _, _, line -> onLine(j, line) }
            if (j.state != "run") return
            j.msg = "saving"
            j.pct = 100.0
            val f = pick(j, d) ?: throw IOException("The download finished but no file was produced")
            j.saved = save(f)
            d.deleteRecursively()
            j.msg = ""
            j.state = "done"
            Notifier.done(j)
        } catch (e: YoutubeDL.CanceledException) {
            if (j.state == "run") j.state = "paused"
        } catch (e: InterruptedException) {
            if (j.state == "run") j.state = "paused"
        } catch (e: Throwable) {
            if (j.state == "run") {
                j.state = "fail"
                j.msg = clean(e.message)
            }
        } finally {
            j.active = false
            j.speed = 0
            j.eta = -1
            if (j.removed) dir(j).deleteRecursively()
            pump()
        }
    }

    private fun clean(m: String?): String {
        val s = (m ?: "").trim()
        val line = s.lines().lastOrNull { it.contains("ERROR") } ?: s.lines().lastOrNull { it.isNotBlank() } ?: "Download failed"
        return line.substringAfter("ERROR:").trim().take(220)
    }

    private fun onLine(j: Job, line: String) {
        if (j.state != "run") return
        when {
            line.startsWith("P|") -> progress(j, line)
            line.startsWith("T|") -> {
                val t = line.substring(2).trim()
                if (t.isNotEmpty() && t != "NA") j.name = t
            }
            line.startsWith("F|") -> j.out = line.substring(2).trim()
            line.startsWith("[Merger]") || line.startsWith("[ExtractAudio]") || line.startsWith("[VideoConvertor]") || line.startsWith("[Fixup") -> {
                j.msg = "processing"
                j.speed = 0
                j.eta = -1
            }
        }
    }

    private fun progress(j: Job, line: String) {
        val p = line.split("|")
        fun d(i: Int): Double? = p.getOrNull(i)?.trim()?.toDoubleOrNull()
        val dl = d(1) ?: return
        val tot = d(2) ?: d(3) ?: 0.0
        if (dl + 1 < j.lastDl * 0.5) j.base += if (j.lastTot > 0) j.lastTot else j.lastDl
        j.lastDl = dl.toLong()
        j.lastTot = tot.toLong()
        j.got = j.base + dl.toLong()
        j.size = if (tot > 0) j.base + tot.toLong() else 0L
        val fi = d(6)
        val fc = d(7)
        val pc = when {
            j.size > 0 -> j.got * 100.0 / j.size
            fi != null && fc != null && fc > 0 -> fi * 100.0 / fc
            else -> j.pct
        }
        j.pct = if (pc > 99.9) 99.9 else pc
        j.speed = (d(4) ?: 0.0).toLong()
        j.eta = (d(5) ?: -1.0).toLong()
        j.msg = ""
    }

    private fun pick(j: Job, d: File): File? {
        if (j.out.isNotEmpty()) {
            val f = File(j.out)
            if (f.exists()) return f
        }
        return d.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".json") }
            ?.maxByOrNull { it.lastModified() }
    }

    /** moves the finished file to  Downloads/Speeding  where the Files app and the gallery see it */
    private fun save(f: File): String {
        val ext = f.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues()
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime)
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Speeding")
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1)
            val cr = app.contentResolver
            val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IOException("Could not create the file in Downloads")
            val out = cr.openOutputStream(uri) ?: throw IOException("Could not write to Downloads")
            out.use { o -> f.inputStream().use { i -> i.copyTo(o, 1 shl 20) } }
            val done = ContentValues()
            done.put(MediaStore.MediaColumns.IS_PENDING, 0)
            cr.update(uri, done, null, null)
            f.delete()
            return uri.toString()
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Speeding")
        dir.mkdirs()
        var target = File(dir, f.name)
        var n = 1
        while (target.exists()) {
            target = File(dir, f.nameWithoutExtension + " (" + n + ")." + f.extension)
            n++
        }
        f.copyTo(target)
        f.delete()
        MediaScannerConnection.scanFile(app, arrayOf(target.absolutePath), null, null)
        return Uri.fromFile(target).toString()
    }

    fun json(j: Job): JSONObject {
        val o = JSONObject()
        o.put("id", j.id)
        o.put("t", j.t)
        o.put("name", j.name)
        o.put("state", j.state)
        o.put("wait", j.state == "run" && !j.active)
        o.put("pct", j.pct)
        o.put("got", j.got)
        o.put("size", j.size)
        o.put("speed", j.speed)
        o.put("eta", j.eta)
        o.put("msg", j.msg)
        o.put("saved", j.saved.isNotEmpty())
        return o
    }
}
