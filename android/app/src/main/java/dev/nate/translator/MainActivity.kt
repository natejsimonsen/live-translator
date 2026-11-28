package dev.nate.translator

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        applyExtras(intent)

        val pad = (20 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }
        fun field(hint: String, value: String, secret: Boolean = false) = EditText(this).apply {
            this.hint = hint; setText(value); isSingleLine = true
            if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            col.addView(TextView(context).apply { text = hint })
            col.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        col.addView(TextView(this).apply { text = getString(R.string.app_name); textSize = 26f })
        status = TextView(this).apply { setPadding(0, pad / 2, 0, pad) }
        col.addView(status)
        val url = field("Mac server URL", prefs.serverUrl)
        val token = field("Token", prefs.token, secret = true)
        val contact = field("Only in chat with (name as shown in Messages; blank = any)", prefs.contact)
        val debug = Switch(this).apply { text = "Debug: log screen layout to logcat"; isChecked = prefs.debug }
        col.addView(debug)

        fun button(label: String, onClick: () -> Unit) = col.addView(
            Button(this).apply { text = label; setOnClickListener { onClick() } },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        button("Save") {
            prefs.serverUrl = url.text.toString(); prefs.token = token.text.toString()
            prefs.contact = contact.text.toString(); prefs.debug = debug.isChecked
            updateStatus("Saved.")
        }
        button("Test connection to Mac") {
            prefs.serverUrl = url.text.toString(); prefs.token = token.text.toString()
            updateStatus("Testing…")
            thread {
                val msg = try { "Mac OK: " + Api(prefs).health() } catch (e: Exception) { "Can't reach Mac: ${e.message}" }
                runOnUiThread { updateStatus(msg) }
            }
        }
        button("Open Accessibility settings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() { super.onResume(); updateStatus(null) }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); applyExtras(intent); recreate() }

    /** Lets setup run from the Mac: adb shell am start -n dev.nate.translator/.MainActivity --es token … */
    private fun applyExtras(i: Intent?) {
        i?.getStringExtra("url")?.let { prefs.serverUrl = it }
        i?.getStringExtra("token")?.let { prefs.token = it }
        i?.getStringExtra("contact")?.let { prefs.contact = it }
        if (i?.hasExtra("debug") == true) prefs.debug = i.getBooleanExtra("debug", false)
    }

    private fun updateStatus(extra: String?) {
        val am = getSystemService(AccessibilityManager::class.java)
        val on = am.getEnabledAccessibilityServiceList(-1).any { it.resolveInfo.serviceInfo.packageName == packageName }
        status.text = (if (on) "✅ Translator is ON — open the chat in Google Messages."
            else "⚠ Translator is OFF — turn on “Live Translator” in Accessibility settings.") +
            (extra?.let { "\n\n$it" } ?: "")
    }
}
