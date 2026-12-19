package app.speeding.android

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentLinkedQueue

/** Messages for the screen: the page picks them up on its next refresh and shows them translated. */
object Toasts {
    val q = ConcurrentLinkedQueue<String>()
    fun push(key: String) {
        q.add(key)
    }
}

/** Settings and the link to the PC, kept on the phone. */
object Store {
    const val DEFAULT_SITE = "https://speeding-carlo.onrender.com"
    private lateinit var sp: SharedPreferences

    fun init(c: Context) {
        sp = c.getSharedPreferences("speeding", Context.MODE_PRIVATE)
    }

    var threads: Int
        get() = sp.getInt("threads", 8)
        set(v) = sp.edit().putInt("threads", v.coerceIn(1, 16)).apply()

    /** speed limit in MB/s, 0 = none */
    var limit: Int
        get() = sp.getInt("limit", 0)
        set(v) = sp.edit().putInt("limit", v.coerceIn(0, 100)).apply()

    /** downloads at the same time */
    var jobs: Int
        get() = sp.getInt("jobs", 2)
        set(v) = sp.edit().putInt("jobs", v.coerceIn(1, 4)).apply()

    /** "" = follow the phone's language */
    var lang: String
        get() = sp.getString("lang", "") ?: ""
        set(v) = sp.edit().putString("lang", v).apply()

    var lastEngineCheck: Long
        get() = sp.getLong("engchk", 0L)
        set(v) = sp.edit().putLong("engchk", v).apply()

    // ---- link to the PC ----
    var pcId: String
        get() = sp.getString("pcid", "") ?: ""
        set(v) = sp.edit().putString("pcid", v).apply()
    var pcKey: String
        get() = sp.getString("pckey", "") ?: ""
        set(v) = sp.edit().putString("pckey", v).apply()
    var site: String
        get() = sp.getString("site", DEFAULT_SITE) ?: DEFAULT_SITE
        set(v) = sp.edit().putString("site", v).apply()
    var pcName: String
        get() = sp.getString("pcname", "") ?: ""
        set(v) = sp.edit().putString("pcname", v).apply()
    var sent: String
        get() = sp.getString("sent", "[]") ?: "[]"
        set(v) = sp.edit().putString("sent", v).apply()

    val linked: Boolean get() = pcId.isNotEmpty() && pcKey.isNotEmpty()

    fun clearPair() {
        sp.edit().remove("pcid").remove("pckey").remove("pcname").putString("sent", "[]").apply()
    }
}
