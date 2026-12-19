package app.speeding.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Internet speed test (same idea as SPEEDING for Windows): latency / jitter / loss, then parallel download and upload on Cloudflare's public test servers. */
object SpeedTest {
    private const val BASE = "https://speed.cloudflare.com"

    /** idle | ping | down | up | done | error | stopped */
    @Volatile var phase = "idle"
    @Volatile var cur = 0.0
    @Volatile var down = 0.0
    @Volatile var up = 0.0
    @Volatile var ping = 0.0
    @Volatile var jitter = 0.0
    @Volatile var loss = 0.0
    @Volatile var msg = ""
    private val dh = ArrayList<Double>()
    private val uh = ArrayList<Double>()
    @Volatile private var token = 0
    @Volatile private var running = false
    private val conns = CopyOnWriteArrayList<HttpURLConnection>()

    private fun alive(my: Int) = token == my

    fun start() {
        if (running) return
        running = true
        val my = ++token
        phase = "ping"; cur = 0.0; down = 0.0; up = 0.0; ping = 0.0; jitter = 0.0; loss = 0.0; msg = ""
        synchronized(dh) { dh.clear() }
        synchronized(uh) { uh.clear() }
        Thread {
            try {
                run(my)
            } catch (e: Throwable) {
                if (alive(my)) {
                    phase = "error"
                    msg = e.message ?: "error"
                }
            } finally {
                running = false
            }
        }.start()
    }

    fun stop() {
        if (!running) return
        token++
        phase = "stopped"
        cur = 0.0
        closeAll()
    }

    private fun closeAll() {
        for (c in conns) {
            try {
                c.disconnect()
            } catch (e: Exception) {
            }
        }
        conns.clear()
    }

    private fun run(my: Int) {
        val n = 14
        val rtts = ArrayList<Double>()
        var lost = 0
        for (i in 0 until n) {
            if (!alive(my)) return
            val t0 = System.nanoTime()
            try {
                val c = URL(BASE + "/__down?bytes=0&r=" + Math.random()).openConnection() as HttpURLConnection
                c.connectTimeout = 2500
                c.readTimeout = 2500
                try {
                    c.inputStream.readBytes()
                } finally {
                    c.disconnect()
                }
                if (i > 0) rtts.add((System.nanoTime() - t0) / 1e6)
            } catch (e: Exception) {
                lost++
            }
        }
        if (!alive(my)) return
        if (lost == n) throw IOException("noconn")
        ping = if (rtts.isEmpty()) 0.0 else rtts.sum() / rtts.size
        var j = 0.0
        for (i in 1 until rtts.size) j += Math.abs(rtts[i] - rtts[i - 1])
        jitter = if (rtts.size > 1) j / (rtts.size - 1) else 0.0
        loss = lost * 100.0 / n

        phase = "down"
        down = sampler(my, 12, 16, dh) { add, stop -> downWorker(25000000, add, stop) }
        if (down < 0.5 && alive(my)) {            // some networks reset many parallel streams: retry gently
            synchronized(dh) { dh.clear() }
            down = maxOf(down, sampler(my, 8, 4, dh) { add, stop -> downWorker(10000000, add, stop) })
        }
        if (!alive(my)) return
        phase = "up"
        val body = ByteArray(1 shl 19) { 97 }
        up = sampler(my, 10, 10, uh) { add, stop -> upWorker(body, add, stop) }
        if (!alive(my)) return
        cur = 0.0
        phase = "done"
    }

    private fun downWorker(bytes: Int, add: (Int) -> Unit, stop: AtomicBoolean) {
        val c = URL(BASE + "/__down?bytes=" + bytes + "&r=" + Math.random()).openConnection() as HttpURLConnection
        conns.add(c)
        c.connectTimeout = 8000
        c.readTimeout = 8000
        try {
            if (c.responseCode != 200) throw IOException("HTTP " + c.responseCode)
            val ins = c.inputStream
            val buf = ByteArray(65536)
            while (!stop.get()) {
                val r = ins.read(buf)
                if (r < 0) break
                add(r)
            }
        } finally {
            conns.remove(c)
            c.disconnect()
        }
    }

    private fun upWorker(body: ByteArray, add: (Int) -> Unit, stop: AtomicBoolean) {
        val c = URL(BASE + "/__up").openConnection() as HttpURLConnection
        conns.add(c)
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setFixedLengthStreamingMode(body.size)
        c.setRequestProperty("Content-Type", "application/octet-stream")
        try {
            c.outputStream.use { it.write(body) }
            if (c.responseCode != 200) throw IOException("HTTP " + c.responseCode)
            c.inputStream.readBytes()
            if (!stop.get()) add(body.size)
        } finally {
            conns.remove(c)
            c.disconnect()
        }
    }

    /** runs [workers] parallel workers for [secs] seconds, 4 samples per second, the first 1.5 s are not counted */
    private fun sampler(my: Int, secs: Int, workers: Int, hist: ArrayList<Double>, work: (add: (Int) -> Unit, stop: AtomicBoolean) -> Unit): Double {
        val bytes = AtomicLong(0)
        val lastT = AtomicLong(System.nanoTime())
        val stopF = AtomicBoolean(false)
        val add: (Int) -> Unit = { n ->
            bytes.addAndGet(n.toLong())
            lastT.set(System.nanoTime())
        }
        val threads = ArrayList<Thread>()
        for (w in 0 until workers) {
            val t = Thread {
                while (!stopF.get() && alive(my)) {
                    try {
                        work(add, stopF)
                    } catch (e: Exception) {
                        if (stopF.get() || !alive(my)) break
                        try {
                            Thread.sleep(150)
                        } catch (e2: InterruptedException) {
                            break
                        }
                    }
                }
            }
            t.isDaemon = true
            t.start()
            threads.add(t)
        }
        val t0 = System.nanoTime()
        var haveWarm = false
        var warmT = t0
        var warmB = 0L
        val samples = ArrayDeque<LongArray>()
        samples.addLast(longArrayOf(t0, 0L))
        try {
            while (System.nanoTime() - t0 < secs * 1_000_000_000L && alive(my)) {
                Thread.sleep(250)
                val t = System.nanoTime()
                val b = bytes.get()
                samples.addLast(longArrayOf(t, b))
                while (samples.size > 2 && t - samples.first()[0] > 1_200_000_000L) samples.removeFirst()
                val a = samples.first()
                val m = maxOf(0.0, (b - a[1]) / ((t - a[0]) / 1e9) * 8 / 1e6)
                if (!haveWarm && t - t0 > 1_500_000_000L) {
                    haveWarm = true
                    warmT = t
                    warmB = b
                }
                cur = m
                synchronized(hist) { hist.add(m) }
            }
        } finally {
            stopF.set(true)
            closeAll()
            for (t in threads) {
                try {
                    t.join(1500)
                } catch (e: InterruptedException) {
                }
            }
        }
        val dt = (lastT.get() - warmT) / 1e9
        return if (dt > 0) (bytes.get() - (if (haveWarm) warmB else 0L)) / dt * 8 / 1e6 else 0.0
    }

    fun json(): JSONObject {
        val o = JSONObject()
        o.put("phase", phase).put("cur", cur).put("down", down).put("up", up).put("ping", ping).put("jitter", jitter).put("loss", loss).put("msg", msg)
        val d = JSONArray()
        synchronized(dh) { for (x in dh) d.put(x) }
        val u = JSONArray()
        synchronized(uh) { for (x in uh) u.put(x) }
        o.put("dh", d).put("uh", u)
        return o
    }
}
