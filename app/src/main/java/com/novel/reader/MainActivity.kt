package com.novel.reader

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var urlBox: EditText
    private lateinit var status: TextView
    private lateinit var rateLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("reader", Context.MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }

        root.addView(TextView(this).apply { text = "Chapter link"; textSize = 16f })
        urlBox = EditText(this).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            hint = "https://…/chapter-833"
            setText(prefs.getString("lastUrl", "https://lightnovel.to/novel/the-broken-halo-2/chapter-833"))
        }
        root.addView(urlBox)

        rateLabel = TextView(this).apply { textSize = 16f; setPadding(0, pad, 0, 0) }
        val rate = prefs.getFloat("rate", 1.0f)
        rateLabel.text = "Speed: %.1fx".format(rate)
        root.addView(rateLabel)
        root.addView(SeekBar(this).apply {
            max = 25 // 0.5x … 3.0x
            progress = ((rate - 0.5f) * 10).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val r = 0.5f + p / 10f
                    rateLabel.text = "Speed: %.1fx".format(r)
                    prefs.edit().putFloat("rate", r).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, pad, 0, 0) }
        buttons.addView(Button(this).apply { text = "▶  Start"; setOnClickListener { start() } },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(Button(this).apply { text = "■  Stop"; setOnClickListener { stop() } },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(buttons)

        status = TextView(this).apply { textSize = 16f; setPadding(0, pad, 0, 0); gravity = Gravity.START }
        root.addView(status)

        root.addView(TextView(this).apply {
            textSize = 13f
            setPadding(0, pad * 2, 0, 0)
            text = "Tip: you can also tap Share → Novel Reader on a chapter page in Brave.\n" +
                "The app remembers where you stopped. You can lock the screen while it reads."
        })
        setContentView(root)

        handleShare(intent)
        askPermissions()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleShare(intent) }

    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        Regex("https?://\\S+").find(text)?.let { urlBox.setText(it.value) }
    }

    private fun start() {
        val url = urlBox.text.toString().trim()
        if (!url.startsWith("http")) { status.text = "Please paste a chapter link first"; return }
        val i = Intent(this, ReaderService::class.java).setAction(ReaderService.ACTION_START).putExtra(ReaderService.EXTRA_URL, url)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun stop() {
        startService(Intent(this, ReaderService::class.java).setAction(ReaderService.ACTION_STOP))
    }

    override fun onResume() {
        super.onResume()
        status.text = ReaderService.lastStatus
        val prefs = getSharedPreferences("reader", Context.MODE_PRIVATE)
        if (!ReaderService.isRunning) prefs.getString("lastUrl", null)?.let { urlBox.setText(it) }
        ReaderService.statusListener = { s -> runOnUiThread { status.text = s } }
    }

    override fun onPause() { ReaderService.statusListener = null; super.onPause() }

    private fun askPermissions() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        // Ask Android not to put the app to sleep while it reads with the screen off.
        val pm = getSystemService(PowerManager::class.java)
        if (Build.VERSION.SDK_INT >= 23 && !pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                @Suppress("BatteryLife")
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        }
    }
}
