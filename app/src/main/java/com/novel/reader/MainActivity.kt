package com.novel.reader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.text.InputType
import android.text.format.DateUtils
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var urlBox: EditText
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var adapter: ParagraphAdapter

    private val io = Executors.newSingleThreadExecutor()
    private var shown: Chapter? = null
    private var previewTts: TextToSpeech? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("reader", Context.MODE_PRIVATE)
        val pad = dp(12)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, 0) }

        // Link + Load
        val urlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        urlBox = EditText(this).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            hint = "Paste chapter link"
            setText(prefs.getString("lastUrl", "https://lightnovel.to/novel/the-broken-halo-2/chapter-833"))
        }
        urlRow.addView(urlBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        urlRow.addView(Button(this).apply { text = "Open"; setOnClickListener { preview(urlBox.text.toString().trim(), -1) } })
        root.addView(urlRow)

        // Main buttons
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun addButton(label: String, onClick: () -> Unit) =
            buttons.addView(Button(this).apply { text = label; setOnClickListener { onClick() } },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addButton("▶ Start") { startFromSaved() }
        addButton("■ Stop") { stop() }
        addButton("Voice") { voiceMenu() }
        addButton("History") { showHistory() }
        root.addView(buttons)

        root.addView(slider("Speed", "rate", 0.5f, 3.0f))
        root.addView(slider("Pitch", "pitch", 0.5f, 2.0f))

        status = TextView(this).apply { textSize = 14f; setPadding(0, dp(4), 0, dp(4)) }
        root.addView(status)
        root.addView(TextView(this).apply {
            textSize = 12f
            alpha = 0.7f
            text = "Tap any paragraph to start reading from there. You can lock the screen while it reads."
        })

        adapter = ParagraphAdapter()
        list = ListView(this).apply {
            this.adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> shown?.let { startAt(it.url, pos) } }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        handleShare(intent)
        askPermissions()
    }

    // ---------- Reading ----------

    private fun startFromSaved() {
        val url = urlBox.text.toString().trim()
        if (!url.startsWith("http")) { status.text = "Please paste a chapter link first"; return }
        val saved = History.load(this).firstOrNull { it.url == url || it.url == shown?.url }
        startAt(url, saved?.index ?: 0)
    }

    private fun startAt(url: String, index: Int) {
        val i = Intent(this, ReaderService::class.java)
            .setAction(ReaderService.ACTION_START)
            .putExtra(ReaderService.EXTRA_URL, url)
            .putExtra(ReaderService.EXTRA_INDEX, index)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        adapter.highlight(index)
    }

    private fun stop() {
        startService(Intent(this, ReaderService::class.java).setAction(ReaderService.ACTION_STOP))
    }

    /** Shows a chapter's text so you can pick where to start. */
    private fun preview(url: String, highlight: Int) {
        if (!url.startsWith("http")) { status.text = "Please paste a chapter link first"; return }
        urlBox.setText(url)
        status.text = "Opening…"
        io.execute {
            val r = runCatching { ChapterFetcher.get(url) }
            runOnUiThread {
                r.onSuccess { show(it, highlight, true); status.text = it.title }
                 .onFailure { status.text = "Couldn't open: ${it.message}" }
            }
        }
    }

    private fun show(ch: Chapter, highlight: Int, scroll: Boolean) {
        if (shown !== ch) {
            shown = ch
            adapter.setItems(ch.pieces)
            urlBox.setText(ch.url)
        }
        adapter.highlight(highlight)
        if (scroll && highlight >= 0) list.setSelectionFromTop(highlight, dp(80))
    }

    // ---------- History ----------

    private fun showHistory() {
        val items = History.load(this)
        if (items.isEmpty()) { toast("No history yet"); return }
        val labels = items.map {
            val ago = DateUtils.getRelativeTimeSpanString(it.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            "${it.title}\nParagraph ${it.index + 1} of ${it.total} · $ago"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("History — tap to continue")
            .setItems(labels) { _, i ->
                val h = items[i]
                preview(h.url, h.index)
                AlertDialog.Builder(this)
                    .setMessage("Continue \"${h.title}\" from paragraph ${h.index + 1}?")
                    .setPositiveButton("Play") { _, _ -> startAt(h.url, h.index) }
                    .setNegativeButton("Just show", null)
                    .show()
            }
            .setNeutralButton("Clear history") { _, _ ->
                AlertDialog.Builder(this).setMessage("Delete all history?")
                    .setPositiveButton("Delete") { _, _ -> History.clear(this) }
                    .setNegativeButton("Cancel", null).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------- Voices ----------

    private fun voiceMenu() {
        AlertDialog.Builder(this)
            .setTitle("Voice")
            .setItems(arrayOf("Choose voice", "Choose voice engine", "Download more voices")) { _, which ->
                when (which) {
                    0 -> withPreviewTts { chooseVoice(it, false) }
                    1 -> withPreviewTts { chooseEngine(it) }
                    2 -> openTtsSettings()
                }
            }.show()
    }

    private fun withPreviewTts(then: (TextToSpeech) -> Unit) {
        previewTts?.let { then(it); return }
        status.text = "Loading voices…"
        var t: TextToSpeech? = null
        t = TextToSpeech(this, { st ->
            runOnUiThread {
                val ready = t
                if (st == TextToSpeech.SUCCESS && ready != null) { previewTts = ready; status.text = ReaderService.lastStatus; then(ready) }
                else status.text = "This voice engine couldn't start"
            }
        }, (prefs.getString("engine", "") ?: "").ifEmpty { null })
    }

    private fun chooseVoice(t: TextToSpeech, allLanguages: Boolean) {
        val lang = Locale.getDefault().language
        val all: List<Voice> = runCatching { t.voices?.toList() ?: emptyList() }.getOrDefault(emptyList())
            .filter { !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
        val voices = (if (allLanguages) all else all.filter { it.locale.language == lang || it.locale.language == "en" })
            .sortedWith(compareBy<Voice>({ it.locale.language != lang }, { it.locale.displayName }, { it.isNetworkConnectionRequired }, { it.name }))
        val labels = listOf("Phone's default voice") + voices.mapIndexed { i, v ->
            val online = if (v.isNetworkConnectionRequired) " · needs internet" else ""
            "${i + 1}. ${v.locale.displayName}$online\n    ${v.name}"
        }
        val savedName = prefs.getString("voice", "") ?: ""
        var picked = voices.indexOfFirst { it.name == savedName } + 1
        AlertDialog.Builder(this)
            .setTitle(if (allLanguages) "All voices (${voices.size})" else "Voices (${voices.size}) — tap to hear")
            .setSingleChoiceItems(labels.toTypedArray(), picked) { _, i ->
                picked = i
                t.setSpeechRate(prefs.getFloat("rate", 1f))
                t.setPitch(prefs.getFloat("pitch", 1f))
                if (i == 0) t.language = Locale.getDefault() else runCatching { t.voice = voices[i - 1] }
                t.speak("Hello! This is how I will read your novel.", TextToSpeech.QUEUE_FLUSH, null, "preview")
            }
            .setPositiveButton("Use this voice") { _, _ ->
                prefs.edit().putString("voice", if (picked <= 0) "" else voices[picked - 1].name).apply()
                toast(if (ReaderService.isRunning) "Voice changes from the next paragraph" else "Voice saved")
            }
            .setNeutralButton(if (allLanguages) "Fewer languages" else "All languages") { _, _ -> chooseVoice(t, !allLanguages) }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { t.stop() }
            .show()
    }

    private fun chooseEngine(t: TextToSpeech) {
        val engines = t.engines
        if (engines.isEmpty()) { toast("No voice engines found"); return }
        val current = (prefs.getString("engine", "") ?: "").ifEmpty { t.defaultEngine }
        AlertDialog.Builder(this)
            .setTitle("Voice engine")
            .setSingleChoiceItems(engines.map { it.label }.toTypedArray(), engines.indexOfFirst { it.name == current }) { d, i ->
                prefs.edit().putString("engine", engines[i].name).putString("voice", "").apply()
                previewTts?.shutdown(); previewTts = null
                d.dismiss()
                toast("Engine changed. Tap Start again to use it.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openTtsSettings() {
        toast("Open your voice engine's settings → Install voice data to add more voices")
        runCatching { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
            .onFailure { runCatching { startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)) } }
    }

    // ---------- Screen ----------

    override fun onResume() {
        super.onResume()
        status.text = ReaderService.lastStatus
        ReaderService.statusListener = { s -> runOnUiThread { status.text = s } }
        ReaderService.progressListener = { ch, i -> runOnUiThread { show(ch, i, true) } }
        val cur = ReaderService.current
        if (ReaderService.isRunning && cur != null) show(cur, ReaderService.currentIndex, true)
        else if (shown == null) {
            val url = prefs.getString("lastUrl", null)
            if (url != null) preview(url, prefs.getInt("lastIndex", -1))
        }
    }

    override fun onPause() {
        ReaderService.statusListener = null
        ReaderService.progressListener = null
        super.onPause()
    }

    override fun onDestroy() {
        previewTts?.shutdown()
        io.shutdownNow()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleShare(intent) }

    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        Regex("https?://\\S+").find(text)?.let { preview(it.value, -1) }
    }

    private fun slider(label: String, key: String, min: Float, max: Float): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val value = prefs.getFloat(key, 1.0f)
        val text = TextView(this).apply { textSize = 14f; this.text = "%s %.1fx".format(label, value) }
        row.addView(text, LinearLayout.LayoutParams(dp(90), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(SeekBar(this).apply {
            this.max = ((max - min) * 10).toInt()
            progress = ((value - min) * 10).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = min + p / 10f
                    text.text = "%s %.1fx".format(label, v)
                    prefs.edit().putFloat(key, v).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun askPermissions() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        // Ask Android not to put the app to sleep while it reads with the screen off.
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                @Suppress("BatteryLife")
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    /** The chapter text, one paragraph per row; the one being read is highlighted. */
    private inner class ParagraphAdapter : ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_list_item_1, ArrayList()) {
        private var current = -1

        fun setItems(items: List<String>) { clear(); addAll(items); current = -1 }
        fun highlight(i: Int) { current = i; notifyDataSetChanged() }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = super.getView(position, convertView, parent) as TextView
            v.textSize = 15f
            v.setPadding(dp(8), dp(8), dp(8), dp(8))
            v.setBackgroundColor(if (position == current) Color.argb(90, 255, 200, 0) else Color.TRANSPARENT)
            return v
        }
    }
}
