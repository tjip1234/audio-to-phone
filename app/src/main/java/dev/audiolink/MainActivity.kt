package dev.audiolink

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView

/**
 * Minimal test UI. Pick a role once; after that the app auto-starts on open
 * (receiver: open app -> audio plays, no taps).
 */
class MainActivity : Activity() {
    private companion object { const val REQ_SONG = 2 }
    private lateinit var prefs: SharedPreferences
    private lateinit var rxBtn: RadioButton
    private lateinit var txBtn: RadioButton
    private lateinit var srcGroup: RadioGroup
    private lateinit var srcButtons: Map<String, RadioButton>
    private lateinit var srcLabel: TextView
    private lateinit var songBtn: Button
    private lateinit var transportButtons: Map<String, RadioButton>
    private lateinit var bufferLabel: TextView
    private lateinit var bufferEdit: EditText
    private lateinit var startBtn: Button
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        buildUi()
        val hasAware = packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
        val hasDirect = packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        transportButtons.getValue("aware").isEnabled = hasAware
        transportButtons.getValue("direct").isEnabled = hasDirect
        if (!hasAware && !hasDirect) {
            statusView.text = "This phone supports neither Wi-Fi Aware nor Wi-Fi Direct."
            startBtn.isEnabled = false
            return
        }
        if (!hasAware) {
            transportButtons.getValue("aware").text = "Wi-Fi Aware (not supported on this phone)"
            if (transport == "aware") transportButtons.getValue("auto").isChecked = true
        }
        if (prefs.getBoolean("autostart", false) && !Hub.running) startLink()
    }

    override fun onResume() {
        super.onResume()
        Hub.uiListener = { render() }
        render()
    }

    override fun onPause() {
        Hub.uiListener = null
        super.onPause()
    }

    private val isTx get() = txBtn.isChecked
    private val source get() = srcButtons.entries.first { it.value.isChecked }.key
    private val transport get() = transportButtons.entries.first { it.value.isChecked }.key

    private fun neededPermissions(): List<String> {
        val p = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            p += Manifest.permission.NEARBY_WIFI_DEVICES
            p += Manifest.permission.POST_NOTIFICATIONS
        } else {
            p += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (isTx && source == "mic") p += Manifest.permission.RECORD_AUDIO
        // Receiver: lets it trigger Wi-Fi scans so Wi-Fi Direct joins work while on home Wi-Fi.
        if (!isTx && Build.VERSION.SDK_INT >= 33) p += Manifest.permission.ACCESS_FINE_LOCATION
        return p.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun startLink() {
        saveConfig()
        if (isTx && source == "song" && prefs.getString("songUri", null) == null) { pickSong(); return }
        val missing = neededPermissions()
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1) else launch()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        val essential = neededPermissions() - Manifest.permission.POST_NOTIFICATIONS -
            (if (Build.VERSION.SDK_INT >= 33) Manifest.permission.ACCESS_FINE_LOCATION else "")
        if (essential.isEmpty()) launch()
        else statusView.text = "Missing permission: ${essential.joinToString { it.substringAfterLast('.') }}"
    }

    private fun launch() {
        if (Build.VERSION.SDK_INT < 33 &&
            !getSystemService(LocationManager::class.java).isLocationEnabled) {
            statusView.text = "Turn Location ON: Android ${Build.VERSION.RELEASE} needs it for Wi-Fi Aware."
        }
        prefs.edit().putBoolean("autostart", true).apply()
        startForegroundService(Intent(this, LinkService::class.java)
            .putExtra(LinkService.EXTRA_ROLE, if (isTx) "tx" else "rx")
            .putExtra(LinkService.EXTRA_SOURCE, source)
            .putExtra(LinkService.EXTRA_TRANSPORT, transport)
            .putExtra(LinkService.EXTRA_BUFFER_MS, bufferMs())
            .putExtra(LinkService.EXTRA_SONG, prefs.getString("songUri", null)))
        Hub.running = true
        render()
    }

    private fun stopLink() {
        prefs.edit().putBoolean("autostart", false).apply()
        stopService(Intent(this, LinkService::class.java))
        Hub.running = false
        render()
    }

    private fun pickSong() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("audio/*"), REQ_SONG)
    }

    @Deprecated("platform Activity API; fine for a no-AndroidX test app")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != REQ_SONG || resultCode != RESULT_OK || uri == null) return
        // Keep read access across app restarts so autostart can reopen the same song.
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        prefs.edit().putString("songUri", uri.toString()).apply()
        render()
    }

    private fun songName(): String = prefs.getString("songUri", null)?.let { u ->
        runCatching {
            contentResolver.query(Uri.parse(u), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: "(song not readable, choose again)"
    } ?: "(none chosen)"

    private fun bufferMs() = bufferEdit.text.toString().toIntOrNull()?.coerceIn(10, 1000) ?: 80

    private fun saveConfig() = prefs.edit()
        .putString("role", if (isTx) "tx" else "rx")
        .putString("source", source)
        .putString("transport", transport)
        .putInt("bufferMs", bufferMs())
        .apply()

    private fun render() {
        startBtn.text = if (Hub.running) "Stop" else "Start"
        listOf(rxBtn, txBtn, bufferEdit).forEach { it.isEnabled = !Hub.running }
        srcButtons.values.forEach { it.isEnabled = !Hub.running }
        transportButtons.forEach { (k, b) ->
            b.isEnabled = !Hub.running && when (k) {
                "aware" -> packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
                "direct" -> packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
                else -> true
            }
        }
        transportButtons.getValue("auto").text =
            "Auto (Wi-Fi Direct: works with every phone)"
        val tx = isTx
        srcLabel.visibility = if (tx) View.VISIBLE else View.GONE
        srcGroup.visibility = if (tx) View.VISIBLE else View.GONE
        songBtn.visibility = if (tx && source == "song") View.VISIBLE else View.GONE
        songBtn.isEnabled = !Hub.running
        songBtn.text = "Choose song… ${songName()}"
        bufferLabel.visibility = if (tx) View.GONE else View.VISIBLE
        bufferEdit.visibility = if (tx) View.GONE else View.VISIBLE
        statusView.text = Hub.status
        statsView.text = Hub.stats
    }

    @SuppressLint("BatteryLife") // test app on Xiaomi: aggressive killing breaks screen-off playback
    private fun openBatterySettings() {
        val pm = getSystemService(PowerManager::class.java)
        val intent = if (!pm.isIgnoringBatteryOptimizations(packageName))
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        else
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        startActivity(intent)
    }

    // ---- programmatic UI (no XML / AndroidX needed) ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun label(t: String) = TextView(this).apply { text = t; textSize = 13f; setPadding(0, dp(14), 0, dp(4)) }

        root.addView(TextView(this).apply { text = "AudioLink · Wi-Fi Aware"; textSize = 22f })

        root.addView(label("Role"))
        rxBtn = RadioButton(this).apply { id = View.generateViewId(); text = "Receive (play audio)" }
        txBtn = RadioButton(this).apply { id = View.generateViewId(); text = "Transmit" }
        val roleGroup = RadioGroup(this).apply { addView(rxBtn); addView(txBtn) }
        root.addView(roleGroup)

        root.addView(label("Transport"))
        transportButtons = linkedMapOf(
            "auto" to "Auto",
            "aware" to "Wi-Fi Aware (both phones must support it)",
            "direct" to "Wi-Fi Direct (fixed group, no prompts)",
        ).mapValues { (_, t) -> RadioButton(this).apply { id = View.generateViewId(); text = t } }
        root.addView(RadioGroup(this).apply { transportButtons.values.forEach { addView(it) } })

        srcLabel = label("Transmit source").also { root.addView(it) }
        srcButtons = linkedMapOf(
            "song" to "Song on this phone (loops)",
            "tone" to "Test tone (beep every second, for latency)",
            "mic" to "Microphone",
            "laptop" to "Laptop over USB (run laptop/feed.py)",
        ).mapValues { (_, t) -> RadioButton(this).apply { id = View.generateViewId(); text = t } }
        srcGroup = RadioGroup(this).apply { srcButtons.values.forEach { addView(it) } }
        root.addView(srcGroup)
        songBtn = Button(this).apply { isAllCaps = false; setOnClickListener { pickSong() } }
        root.addView(songBtn)

        bufferLabel = label("Jitter buffer (ms): lower = less latency, higher = fewer dropouts").also { root.addView(it) }
        bufferEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("bufferMs", 80).toString())
        }
        root.addView(bufferEdit)

        startBtn = Button(this).apply { setOnClickListener { if (Hub.running) stopLink() else startLink() } }
        root.addView(startBtn)
        root.addView(Button(this).apply {
            text = "Allow background running (battery)"
            setOnClickListener { openBatterySettings() }
        })

        root.addView(label("Status"))
        statusView = TextView(this).apply { textSize = 15f }
        root.addView(statusView)
        root.addView(label("Stats (also in: adb logcat -s AudioLink)"))
        statsView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 12f }
        root.addView(statsView)

        (if (prefs.getString("role", "rx") == "tx") txBtn else rxBtn).isChecked = true
        (transportButtons[prefs.getString("transport", "auto")] ?: transportButtons.getValue("auto")).isChecked = true
        (srcButtons[prefs.getString("source", "song")] ?: srcButtons.getValue("song")).isChecked = true
        roleGroup.setOnCheckedChangeListener { _, _ -> render() }
        srcGroup.setOnCheckedChangeListener { _, _ -> render() }

        val scroll = ScrollView(this).apply { addView(root) }
        val pad = dp(16)
        scroll.setOnApplyWindowInsetsListener { v, insets ->   // Android 15 edge-to-edge
            val (top, bottom) = if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars()); i.top to i.bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            }
            root.setPadding(pad, pad + top, pad, pad + bottom)
            insets
        }
        setContentView(scroll)
    }
}
