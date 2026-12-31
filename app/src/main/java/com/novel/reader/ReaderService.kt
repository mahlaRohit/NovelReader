package com.novel.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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

/**
 * Runs in the background (screen off is fine): reads a chapter aloud with the phone's
 * text-to-speech voice, then downloads the next chapter and keeps going.
 */
class ReaderService : Service() {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val EXTRA_URL = "url"
        const val EXTRA_INDEX = "index"
        private const val CHANNEL = "reader"
        private const val NOTIF_ID = 1

        @Volatile var isRunning = false
        /** The screen listens here to show progress. */
        var statusListener: ((String) -> Unit)? = null
        var progressListener: ((Chapter, Int) -> Unit)? = null
        var lastStatus = "Stopped"
            private set
        var current: Chapter? = null
            private set
        var currentIndex = -1
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: SharedPreferences
    private var tts: TextToSpeech? = null
    private var ttsEngine: String? = null
    private var ttsReady = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocus: AudioFocusRequest? = null

    private var chapter: Chapter? = null
    private var index = 0
    private var pending: Pair<String, Int>? = null
    private var generation = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("reader", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Reading aloud", NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopReading("Stopped"); return START_NOT_STICKY }
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val start = intent.getIntExtra(EXTRA_INDEX, 0)
                goForeground("Starting…")
                isRunning = true
                acquireWakeLock()
                requestAudioFocus()
                generation++
                tts?.stop()
                val engine = prefs.getString("engine", "") ?: ""
                if (tts == null || engine != ttsEngine) { pending = url to start; initTts(engine) }
                else if (!ttsReady) pending = url to start
                else load(url, start)
            }
        }
        return START_NOT_STICKY
    }

    private fun initTts(engine: String) {
        tts?.shutdown()
        ttsReady = false
        ttsEngine = engine
        val listener = TextToSpeech.OnInitListener { status -> onTtsInit(status) }
        tts = TextToSpeech(this, listener, engine.ifEmpty { null })
    }

    private fun onTtsInit(status: Int) {
        val t = tts
        if (status != TextToSpeech.SUCCESS || t == null) { stopReading("This voice engine couldn't start — pick another in Voice"); return }
        t.language = Locale.getDefault()
        t.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { main.post { if (id == tag(index)) { index++; speakNext() } } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { main.post { if (id == tag(index)) { index++; speakNext() } } }
        })
        ttsReady = true
        pending?.let { pending = null; load(it.first, it.second) }
    }

    private fun tag(i: Int) = "$generation-$i"

    private fun load(url: String, start: Int, attempt: Int = 1) {
        val gen = generation
        ChapterFetcher.cached(url)?.let { begin(it, start); return }
        update("Loading ${shortName(url)}…")
        io.execute {
            val result = runCatching { ChapterFetcher.get(url) }
            main.post {
                if (!isRunning || gen != generation) return@post
                result.onSuccess { begin(it, start) }.onFailure {
                    if (attempt < 3) main.postDelayed({ if (isRunning && gen == generation) load(url, start, attempt + 1) }, 5000)
                    else stopReading("Couldn't load ${shortName(url)}: ${it.message}")
                }
            }
        }
    }

    private fun begin(ch: Chapter, start: Int) {
        chapter = ch
        current = ch
        index = start.coerceIn(0, (ch.pieces.size - 1).coerceAtLeast(0))
        // Download the next chapter in advance so there's no pause between chapters.
        ch.nextUrl?.let { next -> io.execute { runCatching { ChapterFetcher.get(next) } } }
        speakNext()
    }

    private fun speakNext() {
        if (!isRunning) return
        val ch = chapter ?: return
        if (index >= ch.pieces.size) {
            History.save(this, HistoryItem(ch.url, ch.title, ch.pieces.size - 1, ch.pieces.size, System.currentTimeMillis()))
            val next = ch.nextUrl
            if (next == null) stopReading("Finished — no next chapter found") else load(next, 0)
            return
        }
        currentIndex = index
        prefs.edit().putString("lastUrl", ch.url).putInt("lastIndex", index).apply()
        History.save(this, HistoryItem(ch.url, ch.title, index, ch.pieces.size, System.currentTimeMillis()))
        progressListener?.invoke(ch, index)
        update("${ch.title}  (${index + 1}/${ch.pieces.size})")
        applyVoice()
        tts?.speak(ch.pieces[index], TextToSpeech.QUEUE_FLUSH, null, tag(index))
    }

    private fun applyVoice() {
        val t = tts ?: return
        t.setSpeechRate(prefs.getFloat("rate", 1.0f))
        t.setPitch(prefs.getFloat("pitch", 1.0f))
        val name = prefs.getString("voice", "") ?: ""
        if (name.isNotEmpty() && t.voice?.name != name) {
            runCatching { t.voices?.firstOrNull { it.name == name }?.let { t.voice = it } }
        }
    }

    private fun stopReading(msg: String) {
        isRunning = false
        generation++
        tts?.stop()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        if (Build.VERSION.SDK_INT >= 26) audioFocus?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        update(msg)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovelReader:reading")
            .apply { acquire(12 * 60 * 60 * 1000L) }
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT < 26 || audioFocus != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { change ->
                // Another app started playing sound: stop cleanly (you can resume from History).
                if (change == AudioManager.AUDIOFOCUS_LOSS) main.post { audioFocus = null; stopReading("Paused by another app — tap Start to continue") }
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
