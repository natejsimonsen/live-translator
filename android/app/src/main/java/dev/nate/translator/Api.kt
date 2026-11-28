package dev.nate.translator

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("translator", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("url", "http://100.117.42.14:8787")!!
        set(v) = sp.edit().putString("url", v.trim().trimEnd('/')).apply()
    var token: String
        get() = sp.getString("token", "")!!
        set(v) = sp.edit().putString("token", v.trim()).apply()
    /** Only translate in the chat whose title contains this (blank = any chat). */
    var contact: String
        get() = sp.getString("contact", "")!!
        set(v) = sp.edit().putString("contact", v.trim()).apply()
    var debug: Boolean
        get() = sp.getBoolean("debug", false)
        set(v) = sp.edit().putBoolean("debug", v).apply()
}

class Api(private val prefs: Prefs) {
    /**
     * Blocking; call off the main thread. [english]: already known (a reply you typed),
     * so the Mac only records it as context instead of running the model.
     */
    fun translate(chat: String, text: String, fromMe: Boolean, direction: String, english: String? = null): String {
        val body = JSONObject()
            .put("chat", chat).put("text", text)
            .put("from_me", fromMe).put("direction", direction)
        if (english != null) body.put("english", english)
        val json = request("/translate", body.toString())
        return json.getString("translation")
    }

    fun health(): String = request("/health", null).toString()

    private fun request(path: String, body: String?): JSONObject {
        val conn = URL(prefs.serverUrl + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("X-Token", prefs.token)
        if (body != null) {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) error("HTTP $code $text")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
