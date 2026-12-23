package com.ravialapaka.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class JarvisService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var enabled = false
    @Volatile private var recognizingCommand = false
    @Volatile private var audioRecord: AudioRecord? = null
    private var worker: Thread? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var ttsReady = false
    private var openPendingIntent: PendingIntent? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        textToSpeech = TextToSpeech(this) { result ->
            ttsReady = result == TextToSpeech.SUCCESS
            if (ttsReady) {
                val languageResult = textToSpeech?.setLanguage(Locale("te", "IN"))
                if (languageResult == TextToSpeech.LANG_MISSING_DATA ||
                    languageResult == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    ttsReady = false
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopListening()
            else -> startListening()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startListening() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopListening(getString(R.string.error_microphone))
            return
        }
        if (!enabled) {
            enabled = true
            openPendingIntent = null
            startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.status_starting)))
        }
        recognizingCommand = false
        reportStatus(getString(R.string.status_starting), true)
        startDetector()
    }

    private fun startDetector() {
        if (!enabled || recognizingCommand || worker?.isAlive == true) return
        worker = Thread({
            try {
                detectWakeWord()
            } catch (error: Exception) {
                if (enabled && !recognizingCommand) {
                    mainHandler.post {
                        stopListening(
                            getString(
                                R.string.error_model,
                                error.localizedMessage ?: error.javaClass.simpleName
                            )
                        )
                    }
                }
            }
        }, "Jarvis-WakeWord").also { it.start() }
    }

    private fun detectWakeWord() {
        val minimumBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minimumBytes <= 0) throw IllegalStateException(getString(R.string.error_audio_record))
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimumBytes, FRAME_SIZE * 2)
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException(getString(R.string.error_audio_record))
        }
        audioRecord = recorder
        var detector: OpenWakeWordDetector? = null
        try {
            val wakeDetector = OpenWakeWordDetector(this)
            detector = wakeDetector
            recorder.startRecording()
            val frame = ShortArray(FRAME_SIZE)
            var filled = 0
            while (enabled && !recognizingCommand) {
                val count = recorder.read(frame, filled, frame.size - filled)
                if (count < 0) throw IllegalStateException(getString(R.string.error_audio_record))
                filled += count
                if (filled == FRAME_SIZE) {
                    if (wakeDetector.score(frame) >= WAKE_THRESHOLD) {
                        recognizingCommand = true
                        mainHandler.post { onWakeWord() }
                        break
                    }
                    filled = 0
                }
            }
        } finally {
            audioRecord = null
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            recorder.release()
            detector?.close()
        }
    }

    private fun onWakeWord() {
        if (!enabled || !recognizingCommand) return
        updateNotification(getString(R.string.status_wake_detected))
        reportStatus(getString(R.string.status_wake_detected), true)
        sayPrompt()
    }

    private fun sayPrompt() {
        val speaker = textToSpeech
        if (!ttsReady || speaker == null) {
            reportStatus(getString(R.string.error_telugu_voice), true)
            mainHandler.postDelayed({ beginSpeechRecognition() }, SPEECH_START_DELAY_MS)
            return
        }
        speaker.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                mainHandler.post { beginSpeechRecognition() }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    reportStatus(getString(R.string.error_telugu_voice), true)
                    beginSpeechRecognition()
                }
            }
        })
        val result = speaker.speak(PROMPT, TextToSpeech.QUEUE_FLUSH, Bundle(), PROMPT_ID)
        if (result == TextToSpeech.ERROR) {
            reportStatus(getString(R.string.error_telugu_voice), true)
            mainHandler.postDelayed({ beginSpeechRecognition() }, SPEECH_START_DELAY_MS)
        }
    }

    private fun beginSpeechRecognition() {
        if (!enabled || !recognizingCommand) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            reportError(getString(R.string.error_recognition_unavailable))
            resumeWakeDetection()
            return
        }
        speechRecognizer?.destroy()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                reportStatus(getString(R.string.status_listening_command), true)
                updateNotification(getString(R.string.status_listening_command))
            }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onError(error: Int) {
                reportError(getString(R.string.error_speech, error))
                resumeWakeDetection()
            }
            override fun onResults(results: Bundle?) {
                val phrase = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                if (phrase.isNullOrBlank()) {
                    reportError(getString(R.string.error_no_speech))
                    resumeWakeDetection()
                    return
                }
                handleCommand(phrase)
            }
        })
        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "te-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            if (Build.VERSION.SDK_INT >= 34) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                putStringArrayListExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                    arrayListOf("te-IN", "en-IN")
                )
            } else {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "te-IN")
            }
        }
        try {
            recognizer.startListening(request)
        } catch (error: Exception) {
            reportError(getString(R.string.error_start_recognition, error.localizedMessage ?: ""))
            resumeWakeDetection()
        }
    }

    private fun handleCommand(phrase: String) {
        val requestedApp = extractAppName(phrase)
        if (requestedApp == null) {
            reportError(getString(R.string.error_command, phrase))
            resumeWakeDetection()
            return
        }
        val target = findLaunchableApp(requestedApp)
        if (target == null) {
            reportError(getString(R.string.error_app_not_found, requestedApp))
            resumeWakeDetection()
            return
        }
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(EXTRA_PACKAGE, target.first)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        openPendingIntent = PendingIntent.getActivity(
            this,
            target.first.hashCode(),
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        updateNotification(getString(R.string.status_tap_to_open, target.second))
        sendBroadcast(
            Intent(ACTION_OPEN_APP)
                .setPackage(packageName)
                .putExtra(EXTRA_PACKAGE, target.first)
        )
        reportStatus(getString(R.string.status_opening, target.second), true)
        resumeWakeDetection()
    }

    private fun extractAppName(phrase: String): String? {
        val original = phrase.trim().lowercase(Locale.ROOT)
        var command = original.replace(Regex("[.!?,]+$"), "")
        command = command.removePrefix("open ").trim()
        command = command.replace(
            Regex("\\s+(ఓపెన్\\s+(చెయ్|చేయ్|చేయి|చెయ్యి))$"),
            ""
        ).trim()
        return command.takeIf { it.isNotBlank() && it != original }
    }

    @Suppress("DEPRECATION")
    private fun findLaunchableApp(requestedName: String): Pair<String, String>? {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
        val normalized = requestedName.lowercase(Locale.ROOT).trim()
        val candidates = apps.mapNotNull { info ->
            val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty()
            if (label.isBlank() || info.activityInfo.packageName == packageName) null
            else Triple(info.activityInfo.packageName, label, label.lowercase(Locale.ROOT))
        }.distinctBy { it.first }
        val match = candidates.firstOrNull { it.third == normalized }
            ?: candidates.firstOrNull { it.third.startsWith(normalized) }
            ?: candidates.firstOrNull { normalized.startsWith(it.third) }
        return match?.let { it.first to it.second }
    }

    private fun resumeWakeDetection() {
        speechRecognizer?.destroy()
        speechRecognizer = null
        recognizingCommand = false
        if (enabled) {
            mainHandler.postDelayed({
                if (enabled && !recognizingCommand) {
                    updateNotification(getString(R.string.status_listening_wake))
                    reportStatus(getString(R.string.status_listening_wake), true)
                    startDetector()
                }
            }, RESUME_DELAY_MS)
        }
    }

    private fun stopListening(error: String? = null) {
        enabled = false
        recognizingCommand = false
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        textToSpeech?.stop()
        audioRecord?.let {
            if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
        }
        reportStatus(error ?: getString(R.string.status_stopped), false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun reportError(message: String) {
        reportStatus(message, enabled)
        updateNotification(message)
    }

    private fun reportStatus(message: String, isEnabled: Boolean) {
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS, message)
                .putExtra(EXTRA_ENABLED, isEnabled)
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            STOP_REQUEST,
            Intent(this, JarvisService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.button_off),
                stopIntent
            )
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        enabled = false
        audioRecord?.let {
            if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
        }
        speechRecognizer?.destroy()
        textToSpeech?.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.ravialapaka.jarvis.START"
        const val ACTION_STOP = "com.ravialapaka.jarvis.STOP"
        const val ACTION_STATUS = "com.ravialapaka.jarvis.STATUS"
        const val ACTION_OPEN_APP = "com.ravialapaka.jarvis.OPEN_APP"
        const val EXTRA_STATUS = "status"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_PACKAGE = "package"
        private const val CHANNEL_ID = "jarvis_listening"
        private const val NOTIFICATION_ID = 17
        private const val STOP_REQUEST = 18
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SIZE = 1280
        private const val WAKE_THRESHOLD = 0.5f
        private const val PROMPT = "చెప్పండి రవి"
        private const val PROMPT_ID = "jarvis-prompt"
        private const val SPEECH_START_DELAY_MS = 500L
        private const val RESUME_DELAY_MS = 700L
    }
}
