package app.speeding.android

import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The link to SPEEDING for Windows. The PC shows a QR code (pair id + secret key). After scanning it, links are sent through the
 * SPEEDING website (relay) to the PC, which downloads them; the progress comes back the same way.
 */
object Relay {
    class Sent(val rid: String, val name: String, val url: String, val t: Long) {
        @Volatile var seen = false
        @Volatile var st: JSONObject? = null
    }

    private class Res(val code: Int, val json: JSONObject?)

    private val sent = ArrayList<Sent>()
    private const val DAY = 24 * 3600 * 1000L
    private val ID = Regex("^[a-z0-9]{10,32}$")
    private val KEY = Regex("^[a-f0-9]{32,128}$")
    private val SITE = Regex("^https://[A-Za-z0-9.\\-]+(:\\d+)?$")

    @Volatile var pcOnline = false
    @Volatile var pcName = ""
    @Volatile var waiting = 0
    @Volatile var err = ""
    @Volatile private var running = false
    private var thread: Thread? = null

    fun load() {
        pcName = Store.pcName
        try {
            val a = JSONArray(Store.sent)
            synchronized(sent) {
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    val s = Sent(o.getString("rid"), o.getString("name"), o.getString("url"), o.getLong("t"))
                    s.seen = o.optBoolean("seen")
                    sent.add(s)
                }
            }
        } catch (e: Exception) {
            // nothing saved yet
        }
    }

    private fun save() {
        val a = JSONArray()
        synchronized(sent) {
            for (s in sent) {
                a.put(JSONObject().put("rid", s.rid).put("name", s.name).put("url", s.url).put("t", s.t).put("seen", s.seen))
            }
        }
        Store.sent = a.toString()
    }

    private fun http(method: String, path: String, body: JSONObject?, ms: Int): Res {
        val c = URL(Store.site + "/api/relay/" + Store.pcId + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = ms
            c.readTimeout = ms
            c.setRequestProperty("x-key", Store.pcKey)
            c.setRequestProperty("content-type", "application/json")
            c.setRequestProperty("accept", "application/json")
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                null
            }
            return Res(code, json)
        } finally {
            c.disconnect()
        }
    }

    private fun hello(ms: Int): Res = http("POST", "/hello", JSONObject().put("role", "phone"), ms)

    /** the text of the QR code: speeding://pair?id=...&k=...&s=https://... ; returns "" when linked, else an error word for the screen */
    fun link(text: String): String {
        val u = try {
            Uri.parse(text.trim())
        } catch (e: Exception) {
            return "badqr"
        }
        if (u.scheme != "speeding" || u.host != "pair") return "badqr"
        val id = u.getQueryParameter("id") ?: ""
        val k = u.getQueryParameter("k") ?: ""
        val s = u.getQueryParameter("s") ?: Store.DEFAULT_SITE
        if (!ID.matches(id) || !KEY.matches(k) || !SITE.matches(s)) return "badqr"
        Store.pcId = id
        Store.pcKey = k
        Store.site = s
        return try {
            val r = hello(45000)
            if (r.code != 200) {
                Store.clearPair()
                if (r.code == 401 || r.code == 400) "badqr" else "server"
            } else {
                Store.pcName = r.json?.optString("pcName") ?: ""
                pcName = Store.pcName
                pcOnline = r.json?.optBoolean("pcOnline") ?: false
                synchronized(sent) { sent.clear() }
                save()
                err = ""
                start()
                ""
            }
        } catch (e: Exception) {
            Store.clearPair()
            "network"
        }
    }

    fun unlink() {
        Store.clearPair()
        synchronized(sent) { sent.clear() }
        pcName = ""
        pcOnline = false
        err = ""
        stop()
    }

    /** send a link to the PC; returns "" when it was accepted, else an error word */
    fun send(url: String, mode: String, title: String): String {
        if (!Store.linked) return "notlinked"
        val body = JSONObject().put("type", "add").put("url", url).put("mode", mode).put("title", title).put("from", Build.MODEL ?: "Android")
        return try {
            var r = http("POST", "/cmd", body, 45000)
            if (r.code == 404) {
                hello(45000)
                r = http("POST", "/cmd", body, 45000)
            }
            val j = r.json
            if (r.code == 200 && j != null && j.optBoolean("ok")) {
                val s = Sent(j.optString("rid"), if (title.isNotEmpty()) title else url, url, System.currentTimeMillis())
                synchronized(sent) { sent.add(s) }
                save()
                start()
                ""
            } else if (r.code == 401) "unlinked" else if (r.code == 400) "badlink" else "server"
        } catch (e: Exception) {
            "network"
        }
    }

    /** pause / resume / remove a download that runs on the PC */
    fun act(rid: String, type: String) {
        if (!Store.linked) return
        try {
            http("POST", "/cmd", JSONObject().put("type", type).put("rid", rid), 30000)
        } catch (e: Exception) {
            Toasts.push("network")
            return
        }
        if (type == "remove") {
            synchronized(sent) { sent.removeAll { it.rid == rid } }
            save()
        }
    }

    fun start() {
        if (running || !Store.linked) return
        running = true
        val t = Thread {
            while (running && Store.linked) {
                poll()
                try {
                    Thread.sleep(2000)
                } catch (e: InterruptedException) {
                    break
                }
            }
            running = false
        }
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running = false
        thread?.interrupt()
    }

    private fun poll() {
        try {
            val r = http("GET", "/state", null, 20000)
            if (r.code == 404) {          // the website restarted and forgot the pair: say hello again
                hello(20000)
                return
            }
            if (r.code == 401) {
                err = "unlinked"
                return
            }
            val j = r.json
            if (r.code != 200 || j == null) {
                err = "server"
                return
            }
            err = ""
            pcOnline = j.optBoolean("pcOnline")
            val n = j.optString("pcName", "")
            if (n.isNotEmpty()) pcName = n
            waiting = j.optInt("waiting")
            val arr = j.optJSONArray("jobs") ?: JSONArray()
            val map = HashMap<String, JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                map[o.optString("rid")] = o
            }
            var changed = false
            synchronized(sent) {
                val iter = sent.iterator()
                while (iter.hasNext()) {
                    val s = iter.next()
                    val o = map[s.rid]
                    if (o != null) {
                        if (!s.seen) {
                            s.seen = true
                            changed = true
                        }
                        s.st = o
                    } else if (s.seen || System.currentTimeMillis() - s.t > DAY) {
                        iter.remove()      // it was removed on the PC (or it never arrived)
                        changed = true
                    }
                }
            }
            if (changed) save()
        } catch (e: Exception) {
            err = "network"
        }
    }

    fun snapshot(): JSONArray {
        val a = JSONArray()
        synchronized(sent) {
            for (s in sent) {
                val st = s.st
                val o = JSONObject()
                o.put("rid", s.rid)
                o.put("t", s.t)
                o.put("name", if (st != null && st.optString("name").isNotEmpty()) st.optString("name") else s.name)
                o.put("state", st?.optString("state") ?: "sent")
                o.put("pct", st?.optDouble("pct", 0.0) ?: 0.0)
                o.put("got", st?.optLong("got", 0L) ?: 0L)
                o.put("size", st?.optLong("size", 0L) ?: 0L)
                o.put("speed", st?.optLong("speed", 0L) ?: 0L)
                o.put("msg", st?.optString("msg") ?: "")
                o.put("xs", st?.optString("xs") ?: "")
                o.put("xp", st?.optDouble("xp", 0.0) ?: 0.0)
                a.put(o)
            }
        }
        return a
    }
}
