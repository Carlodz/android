package app.speeding.android

import android.Manifest
import android.app.DownloadManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    @Volatile private var shared = ""

    private val scanner = registerForActivityResult(ScanContract()) { r ->
        val text = r.contents
        if (text != null) linkAsync(text)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        setContentView(web)

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false

        // the screens are plain web pages inside the app (assets/www), served from a private https address
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return loader.shouldInterceptRequest(request.url)
            }
        }
        web.addJavascriptInterface(Native(), "Native")
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })
        addOnNewIntentListener { i -> handleIntent(i) }
        askPermissions()
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        Relay.start()
    }

    override fun onStop() {
        Relay.stop()
        super.onStop()
    }

    private fun askPermissions() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 7)
    }

    /** a link shared from another app, or a speeding://pair... link opened from the camera */
    private fun handleIntent(i: Intent?) {
        if (i == null) return
        if (i.action == Intent.ACTION_SEND) {
            val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            val m = Regex("https?://\\S+").find(text)
            if (m != null) shared = m.value
        } else if (i.action == Intent.ACTION_VIEW) {
            val d = i.dataString ?: ""
            if (d.startsWith("speeding://")) linkAsync(d)
        }
    }

    private fun linkAsync(text: String) {
        Thread {
            val e = Relay.link(text)
            Toasts.push(if (e.isEmpty()) "linked" else e)
        }.start()
    }

    private fun openSaved(id: String) {
        val j = JobManager.find(id) ?: return
        try {
            val u = Uri.parse(j.saved)
            val type = contentResolver.getType(u) ?: "*/*"
            val v = Intent(Intent.ACTION_VIEW)
            v.setDataAndType(u, type)
            v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(v)
        } catch (e: Exception) {
            try {
                startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e2: Exception) {
                Toasts.push("noopen")
            }
        }
    }

    /** what the page can ask the app to do (the page asks for the whole picture every second) */
    inner class Native {
        @JavascriptInterface
        fun state(): String {
            val o = JSONObject()
            o.put("engine", JSONObject().put("ready", Engine.ready).put("failed", Engine.failed).put("msg", Engine.msg).put("version", Engine.version).put("updating", Engine.updating))
            val a = JSONArray()
            for (j in JobManager.list()) a.put(JobManager.json(j))
            o.put("jobs", a)
            o.put("pc", JSONObject().put("linked", Store.linked).put("name", Relay.pcName).put("online", Relay.pcOnline).put("waiting", Relay.waiting).put("err", Relay.err))
            o.put("remote", Relay.snapshot())
            o.put("settings", JSONObject().put("threads", Store.threads).put("limit", Store.limit).put("jobs", Store.jobs).put("lang", Store.lang))
            val t = JSONArray()
            while (true) {
                val x = Toasts.q.poll() ?: break
                t.put(x)
            }
            o.put("speed", SpeedTest.json())
            o.put("toasts", t)
            o.put("shared", shared)
            shared = ""
            return o.toString()
        }

        /** download here, on the phone */
        @JavascriptInterface
        fun add(url: String, mode: String): Boolean = JobManager.add(url, mode)

        /** send to the PC (the answer comes back as a message on the next refresh) */
        @JavascriptInterface
        fun sendPc(url: String, mode: String) {
            Thread {
                val u = url.trim()
                if (!Regex("^(https?://|magnet:\\?)\\S+$", RegexOption.IGNORE_CASE).matches(u)) {
                    Toasts.push("badlink")
                    return@Thread
                }
                val e = Relay.send(u, mode, "")
                Toasts.push(if (e.isEmpty()) "sent" else e)
            }.start()
        }

        @JavascriptInterface
        fun act(id: String, a: String) {
            when (a) {
                "pause" -> JobManager.pause(id)
                "resume" -> JobManager.resume(id)
                "remove" -> JobManager.remove(id)
                "open" -> openSaved(id)
            }
        }

        @JavascriptInterface
        fun remoteAct(rid: String, a: String) {
            Thread { Relay.act(rid, a) }.start()
        }

        @JavascriptInterface
        fun scan() {
            runOnUiThread {
                val o = ScanOptions()
                o.setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                o.setBeepEnabled(false)
                o.setPrompt("")
                scanner.launch(o)
            }
        }

        @JavascriptInterface
        fun unlink() {
            Relay.unlink()
        }

        @JavascriptInterface
        fun setSettings(json: String) {
            try {
                val o = JSONObject(json)
                if (o.has("threads")) Store.threads = o.getInt("threads")
                if (o.has("limit")) Store.limit = o.getInt("limit")
                if (o.has("jobs")) Store.jobs = o.getInt("jobs")
                if (o.has("lang")) Store.lang = o.getString("lang")
                JobManager.pump()
            } catch (e: Exception) {
                // ignore a malformed message
            }
        }

        @JavascriptInterface
        fun paste(): String {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
            } catch (e: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun systemLang(): String = resources.configuration.locales[0].language

        @JavascriptInterface
        fun speedStart() = SpeedTest.start()

        @JavascriptInterface
        fun speedStop() = SpeedTest.stop()

        @JavascriptInterface
        fun updateEngine() {
            Thread { Toasts.push(Engine.update(this@MainActivity)) }.start()
        }
    }
}
