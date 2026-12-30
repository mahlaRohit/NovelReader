package com.novel.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Runs in the background (screen off is fine): reads a chapter aloud with the phone's
 * text-to-speech voice, then downloads the next chapter and keeps going.
 */
class ReaderService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val EXTRA_URL = "url"
        private const val CHANNEL = "reader"
        private const val NOTIF_ID = 1

        @Volatile var isRunning = false
        /** The screen listens here to show progress. */
        var statusListener: ((String) -> Unit)? = null
        var lastStatus = "Stopped"
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: android.content.SharedPreferences
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocus: AudioFocusRequest? = null

    private var chapter: Chapter? = null
    private var pieces: List<String> = emptyList()
    private var index = 0
    private var prefetch: Future<Chapter>? = null
    private var pendingUrl: String? = null
    private var generation = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("reader", Context.MODE_PRIVATE)
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reading aloud", NotificationManager.IMPORTANCE_LOW))
        }
        tts = TextToSpeech(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopReading("Stopped"); return START_NOT_STICKY }
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                goForeground("Starting…")
                isRunning = true
                acquireWakeLock()
                requestAudioFocus()
                generation++
                if (ttsReady) load(url) else pendingUrl = url
            }
        }
        return START_NOT_STICKY
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) { stopReading("Text-to-speech isn't available on this phone"); return }
        tts?.language = Locale.getDefault()
        tts?.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { main.post { if (id == tag(index)) { index++; speakNext() } } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { main.post { if (id == tag(index)) { index++; speakNext() } } }
        })
        ttsReady = true
        pendingUrl?.let { pendingUrl = null; load(it) }
    }

    private fun tag(i: Int) = "$generation-$i"

    private fun load(url: String, attempt: Int = 1) {
        val gen = generation
        update("Loading ${shortName(url)}…")
        val ready = prefetch?.takeIf { chapter?.nextUrl == url }
        prefetch = null
        io.execute {
            val result = runCatching { ready?.get() ?: ChapterFetcher.fetch(url) }
            main.post {
                if (!isRunning || gen != generation) return@post
                result.onSuccess { begin(it) }.onFailure {
                    if (attempt < 3) main.postDelayed({ if (isRunning && gen == generation) load(url, attempt + 1) }, 5000)
                    else stopReading("Couldn't load ${shortName(url)}: ${it.message}")
                }
            }
        }
    }

    private fun begin(ch: Chapter) {
        chapter = ch
        prefs.edit().putString("lastUrl", ch.url).apply()
        val max = (TextToSpeech.getMaxSpeechInputLength() - 100).coerceAtLeast(500)
        pieces = listOf(ch.title) + ch.paragraphs.flatMap { split(it, max) }
        index = 0
        ch.nextUrl?.let { next -> prefetch = io.submit<Chapter> { ChapterFetcher.fetch(next) } }
        speakNext()
    }

    private fun speakNext() {
        if (!isRunning) return
        val ch = chapter ?: return
        if (index >= pieces.size) {
            val next = ch.nextUrl
            if (next == null) stopReading("Finished — no next chapter found") else load(next)
            return
        }
        update("${ch.title}  (${index + 1}/${pieces.size})")
        tts?.setSpeechRate(prefs.getFloat("rate", 1.0f))
        tts?.speak(pieces[index], TextToSpeech.QUEUE_FLUSH, null, tag(index))
    }

    private fun split(text: String, max: Int): List<String> {
        if (text.length <= max) return listOf(text)
        val out = mutableListOf<String>()
        var rest = text
        while (rest.length > max) {
            var cut = rest.lastIndexOf(". ", max)
            if (cut < max / 2) cut = rest.lastIndexOf(' ', max)
            if (cut <= 0) cut = max
            out += rest.substring(0, cut + 1).trim()
            rest = rest.substring(cut + 1)
        }
        if (rest.isNotBlank()) out += rest.trim()
        return out
    }

    private fun stopReading(msg: String) {
        isRunning = false
        generation++
        tts?.stop()
        prefetch?.cancel(true)
        prefetch = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        if (Build.VERSION.SDK_INT >= 26) audioFocus?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        update(msg)
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovelReader:reading")
            .apply { acquire(12 * 60 * 60 * 1000L) }
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT < 26) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { change ->
                // A phone call or another app took over the sound: stop cleanly.
                if (change == AudioManager.AUDIOFOCUS_LOSS) main.post { stopReading("Paused by another app — tap Start to continue") }
            }.build()
        audioFocus = req
        getSystemService(AudioManager::class.java).requestAudioFocus(req)
    }

    private fun update(status: String) {
        lastStatus = status
        statusListener?.invoke(status)
        if (isRunning) getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(status))
    }

    private fun goForeground(text: String) {
        val n = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIF_ID, n)
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, ReaderService::class.java).setAction(ACTION_STOP), flags)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Novel Reader")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun shortName(url: String) = url.trimEnd('/').substringAfterLast('/')

    override fun onDestroy() {
        isRunning = false
        tts?.shutdown()
        io.shutdownNow()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
