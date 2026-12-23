package com.ravialapaka.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.graphics.Color
import android.graphics.PixelFormat
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.drawable.GradientDrawable
import java.util.Locale
import java.net.URLEncoder
import kotlin.math.sqrt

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
    private var pendingContactMatches = emptyList<ContactOption>()
    private var pendingMessage: PendingMessage? = null
    private var pendingMessageText: String? = null
    private var sendingConfirmation = false
    @Volatile private var currentStatus = ""
    @Volatile private var micState = ""
    @Volatile private var wakeScore = -1f
    @Volatile private var highestWakeScore = -1f
    @Volatile private var micVolumePercent = 0f
    @Volatile private var lastError = ""
    private var lastScoreReportAt = 0L
    private var overlayView: View? = null
    private var overlayDetails: TextView? = null
    private val sendResultReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (intent.action != ACTION_SEND_RESULT) return
            clearArmedWhatsAppSend()
            val sent = intent.getBooleanExtra(EXTRA_SEND_SUCCEEDED, false)
            val status = if (sent) getString(R.string.status_message_sent)
            else getString(R.string.error_whatsapp_send)
            openPendingIntent = null
            reportStatus(status, enabled)
            updateNotification(status)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = android.content.IntentFilter(ACTION_SEND_RESULT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(sendResultReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(sendResultReceiver, filter)
        }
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
            ACTION_SELECT_CONTACT -> selectContact(intent.getIntExtra(EXTRA_CONTACT_INDEX, -1))
            ACTION_CANCEL_MESSAGE -> {
                cancelPendingMessage()
                resumeWakeDetection()
            }
            ACTION_STATUS_REQUEST -> {
                if (enabled) {
                    broadcastStatus()
                } else if (getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .getBoolean(PREF_ENABLED, false)
                ) {
                    startListening()
                } else {
                    lastError = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .getString(PREF_LAST_ERROR, "")
                        .orEmpty()
                    micState = getString(R.string.mic_stopped)
                    reportStatus(getString(R.string.status_stopped), false)
                    stopSelf(startId)
                }
            }
            else -> startListening()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startListening() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopListening(getString(R.string.error_microphone))
            return
        }
        if (!enabled) {
            enabled = true
            lastError = ""
            wakeScore = -1f
            highestWakeScore = -1f
            micVolumePercent = 0f
            micState = getString(R.string.mic_starting)
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(PREF_ENABLED, true)
                .putString(PREF_LAST_ERROR, "")
                .apply()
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
                        val message = getString(
                            R.string.error_model,
                            error.localizedMessage ?: error.javaClass.simpleName
                        )
                        stopListening(message)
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
            mainHandler.post {
                if (enabled && !recognizingCommand) {
                    micState = getString(R.string.mic_listening)
                    reportStatus(getString(R.string.status_listening_wake), true)
                    updateNotification(getString(R.string.status_listening_wake))
                }
            }
            val frame = ShortArray(FRAME_SIZE)
            var filled = 0
            while (enabled && !recognizingCommand) {
                val count = recorder.read(frame, filled, frame.size - filled)
                if (count < 0) throw IllegalStateException(getString(R.string.error_audio_record))
                filled += count
                if (filled == FRAME_SIZE) {
                    micVolumePercent = rmsPercent(frame)
                    val score = wakeDetector.score(frame)
                    highestWakeScore = maxOf(highestWakeScore, score)
                    val now = System.currentTimeMillis()
                    if (now - lastScoreReportAt >= SCORE_REPORT_INTERVAL_MS) {
                        lastScoreReportAt = now
                        mainHandler.post {
                            wakeScore = score
                            broadcastStatus()
                            refreshOverlay()
                        }
                    }
                    if (score >= WAKE_THRESHOLD) {
                        recognizingCommand = true
                        wakeScore = score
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
        lastError = ""
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(PREF_LAST_ERROR, "")
            .apply()
        micState = getString(R.string.mic_starting_speech_recognition)
        showListeningOverlay(getString(R.string.status_wake_detected))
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

    private fun beginSpeechRecognition(
        confirm: Boolean = false,
        confirmationLanguage: String = "te-IN"
    ) {
        if (!enabled || !recognizingCommand) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            reportError(getString(R.string.error_recognition_unavailable))
            if (confirm) cancelPendingMessage()
            resumeWakeDetection()
            return
        }
        speechRecognizer?.destroy()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                val status = if (confirm) getString(R.string.status_listening_confirmation)
                else getString(R.string.status_listening_command)
                micState = getString(R.string.mic_speech_recognition)
                reportStatus(status, true)
                updateNotification(status)
                updateListeningOverlay(status)
            }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onError(error: Int) {
                if (confirm) {
                    retryConfirmationInEnglishOrCancel(confirmationLanguage, error)
                } else {
                    reportError(getString(R.string.error_speech, error))
                    resumeWakeDetection()
                }
            }
            override fun onResults(results: Bundle?) {
                val phrase = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                if (confirm) {
                    if (!isSendConfirmation(phrase) &&
                        Build.VERSION.SDK_INT < 34 &&
                        confirmationLanguage == "te-IN"
                    ) {
                        beginSpeechRecognition(confirm = true, confirmationLanguage = "en-IN")
                    } else {
                        handleSendConfirmation(phrase)
                    }
                    return
                }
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
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE,
                    if (confirm) confirmationLanguage else "te-IN"
                )
            }
        }
        try {
            recognizer.startListening(request)
        } catch (error: Exception) {
            if (confirm) {
                retryConfirmationInEnglishOrCancel(
                    confirmationLanguage,
                    SpeechRecognizer.ERROR_CLIENT
                )
            } else {
                reportError(getString(R.string.error_start_recognition, error.localizedMessage ?: ""))
                resumeWakeDetection()
            }
        }
    }

    private fun handleCommand(phrase: String) {
        openPendingIntent = null
        if (isMessageCommand(phrase)) {
            handleMessageCommand(phrase)
            return
        }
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
        hideListeningOverlay()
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

    private fun isMessageCommand(phrase: String): Boolean {
        val normalized = phrase.trim().trimEnd('.', ',', '!', '?', '।').lowercase(Locale.ROOT)
        return normalized.startsWith("send message to ") ||
            (normalized.endsWith(" అని మెసేజ్ పంపు") && normalized.contains(" కి "))
    }

    private fun handleMessageCommand(phrase: String) {
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            reportError(getString(R.string.error_contacts_permission))
            resumeWakeDetection()
            return
        }
        val contacts = try {
            readPhoneContacts(contentResolver)
        } catch (error: SecurityException) {
            reportError(getString(R.string.error_contacts_permission))
            resumeWakeDetection()
            return
        }
        val matches = findMessageMatches(phrase, contacts)
        if (matches.isEmpty()) {
            reportError(getString(R.string.error_contact_not_found))
            resumeWakeDetection()
            return
        }
        pendingContactMatches = matches.map { it.contact }
        pendingMessageText = matches.first().text
        if (matches.size == 1) {
            confirmMessage(matches.single().contact)
            return
        }
        val displayNames = ArrayList(matches.map { contactChoiceLabel(it.contact) })
        val openReview = PendingIntent.getActivity(
            this,
            REVIEW_REQUEST,
            Intent(this, MainActivity::class.java)
                .setAction(ACTION_REVIEW_CONTACTS)
                .putStringArrayListExtra(EXTRA_CONTACT_NAMES, displayNames)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        openPendingIntent = openReview
        val message = getString(R.string.status_choose_contact)
        updateNotification(message)
        reportStatus(message, true)
        sendBroadcast(
            Intent(ACTION_REVIEW_CONTACTS)
                .setPackage(packageName)
                .putStringArrayListExtra(EXTRA_CONTACT_NAMES, displayNames)
        )
    }

    private fun readPhoneContacts(resolver: ContentResolver): List<ContactOption> {
        val contacts = mutableListOf<ContactOption>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            null,
            null,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE NOCASE"
        )?.use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
            )
            val numberColumn = cursor.getColumnIndexOrThrow(
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameColumn)?.trim().orEmpty()
                val number = cursor.getString(numberColumn)?.trim().orEmpty()
                if (name.isNotBlank() && number.isNotBlank()) {
                    contacts += ContactOption(name, number)
                }
            }
        }
        return contacts.distinctBy { it.name.lowercase(Locale.ROOT) to normalizePhone(it.number) }
    }

    private fun findMessageMatches(
        phrase: String,
        contacts: List<ContactOption>
    ): List<MessageMatch> {
        val normalized = phrase.trim().trimEnd('.', ',', '!', '?', '।')
        val teluguSuffix = Regex("\\s+అని\\s+మెసేజ్\\s+పంపు$")
        if (teluguSuffix.containsMatchIn(normalized)) {
            val withoutSuffix = normalized.replace(teluguSuffix, "").trim()
            val delimiter = " కి "
            return contacts.mapNotNull { contact ->
                val recipientPrefix = contact.name.trim() + delimiter
                if (!withoutSuffix.startsWith(recipientPrefix, ignoreCase = true)) {
                    return@mapNotNull null
                }
                val text = withoutSuffix.substring(recipientPrefix.length).trim()
                    .trimStart(',', ':', '-', ' ')
                if (text.isBlank()) null else MessageMatch(contact, text)
            }.distinctBy { normalizePhone(it.contact.number) }
        }

        val prefix = Regex("^send\\s+message\\s+to\\s+", RegexOption.IGNORE_CASE)
            .find(normalized) ?: return emptyList()
        val recipientAndMessage = normalized.substring(prefix.range.last + 1).trim()
        val possible = contacts.mapNotNull { contact ->
            val contactName = contact.name.trim()
            if (!recipientAndMessage.startsWith(contactName, ignoreCase = true) ||
                recipientAndMessage.length <= contactName.length ||
                (!recipientAndMessage[contactName.length].isWhitespace() &&
                    recipientAndMessage[contactName.length] !in charArrayOf(',', ':', '-'))
            ) return@mapNotNull null
            val remainder = recipientAndMessage.substring(contactName.length).trim()
                .trimStart(',', ':', '-', ' ')
            if (remainder.isBlank()) null else MessageMatch(contact, remainder)
        }
        val longestNameLength = possible.maxOfOrNull { it.contact.name.length } ?: return emptyList()
        return possible
            .filter { it.contact.name.length == longestNameLength }
            .distinctBy { normalizePhone(it.contact.number) }
    }

    private fun contactChoiceLabel(contact: ContactOption): String {
        return "${contact.name} ···${normalizePhone(contact.number).takeLast(4)}"
    }

    private fun confirmMessage(contact: ContactOption) {
        val messageText = pendingMessageText ?: run {
            reportError(getString(R.string.error_message_missing))
            cancelPendingMessage()
            return
        }
        pendingMessage = PendingMessage(contact, messageText)
        val prompt = getString(R.string.prompt_confirm_message, contact.name, messageText)
        val speaker = textToSpeech
        if (speaker == null || !ttsReady) {
            failMessageReadback()
            return
        }
        speaker.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                mainHandler.post { beginConfirmationRecognition() }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post { failMessageReadback() }
            }
        })
        if (speaker.speak(prompt, TextToSpeech.QUEUE_FLUSH, Bundle(), CONFIRMATION_PROMPT_ID) ==
            TextToSpeech.ERROR
        ) {
            failMessageReadback()
        } else {
            updateNotification(getString(R.string.status_reading_message))
            reportStatus(getString(R.string.status_reading_message), true)
        }
    }

    private fun failMessageReadback() {
        reportError(getString(R.string.error_telugu_voice))
        cancelPendingMessage()
        resumeWakeDetection()
    }

    private fun selectContact(index: Int) {
        val selected = pendingContactMatches.getOrNull(index) ?: run {
            reportError(getString(R.string.error_contact_selection))
            cancelPendingMessage()
            return
        }
        openPendingIntent = null
        confirmMessage(selected)
    }

    private fun beginConfirmationRecognition() {
        sendingConfirmation = true
        beginSpeechRecognition(confirm = true)
    }

    private fun retryConfirmationInEnglishOrCancel(language: String, error: Int) {
        if (Build.VERSION.SDK_INT < 34 && language == "te-IN") {
            beginSpeechRecognition(confirm = true, confirmationLanguage = "en-IN")
        } else {
            reportError(getString(R.string.error_confirmation_speech, error))
            cancelPendingMessage()
            resumeWakeDetection()
        }
    }

    private fun isSendConfirmation(phrase: String?): Boolean {
        return phrase?.trim()?.trimEnd('.', ',', '!', '?', '।')?.lowercase(Locale.ROOT)?.let {
            it == "yes" || it == "పంపు"
        } == true
    }

    private fun handleSendConfirmation(phrase: String?) {
        sendingConfirmation = false
        val accepted = isSendConfirmation(phrase)
        if (!accepted) {
            reportStatus(getString(R.string.status_message_cancelled), true)
            cancelPendingMessage()
            resumeWakeDetection()
            return
        }
        prepareWhatsAppSend()
    }

    private fun prepareWhatsAppSend() {
        val message = pendingMessage ?: run {
            reportError(getString(R.string.error_message_missing))
            resumeWakeDetection()
            return
        }
        if (!isAccessibilityServiceEnabled()) {
            reportError(getString(R.string.error_enable_accessibility))
            cancelPendingMessage()
            resumeWakeDetection()
            return
        }
        val phone = normalizePhone(message.contact.number)
        if (phone.isBlank()) {
            reportError(getString(R.string.error_phone_number))
            cancelPendingMessage()
            resumeWakeDetection()
            return
        }
        val encoded = URLEncoder.encode(message.text, Charsets.UTF_8.name()).replace("+", "%20")
        val uri = Uri.parse("https://wa.me/$phone?text=$encoded")
        val whatsappIntent = Intent(Intent.ACTION_VIEW, uri).setPackage(WHATSAPP_PACKAGE)
        if (whatsappIntent.resolveActivity(packageManager) == null) {
            reportError(getString(R.string.error_whatsapp_unavailable))
            cancelPendingMessage()
            resumeWakeDetection()
            return
        }
        val settings = getSharedPreferences(WhatsAppAccessibilityService.PREFS_NAME, MODE_PRIVATE)
        settings.edit()
            .putBoolean(WhatsAppAccessibilityService.KEY_PENDING, true)
            .putBoolean(WhatsAppAccessibilityService.KEY_ARMED, false)
            .putString(WhatsAppAccessibilityService.KEY_EXPECTED_TEXT, message.text)
            .putLong(
                WhatsAppAccessibilityService.KEY_EXPIRES_AT,
                System.currentTimeMillis() + ACCESSIBILITY_SEND_TIMEOUT_MS
            )
            .apply()
        openPendingIntent = PendingIntent.getActivity(
            this,
            uri.toString().hashCode(),
            Intent(this, MainActivity::class.java)
                .setAction(MainActivity.ACTION_OPEN_WHATSAPP)
                .setData(uri)
                .putExtra(MainActivity.EXTRA_MESSAGE_TEXT, message.text)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val status = getString(R.string.status_tap_whatsapp_to_send)
        updateNotification(status)
        reportStatus(status, true)
        mainHandler.postDelayed({
            if ((settings.getBoolean(WhatsAppAccessibilityService.KEY_PENDING, false) ||
                    settings.getBoolean(WhatsAppAccessibilityService.KEY_ARMED, false)) &&
                System.currentTimeMillis() >= settings.getLong(
                    WhatsAppAccessibilityService.KEY_EXPIRES_AT,
                    0L
                )
            ) {
                clearArmedWhatsAppSend()
                openPendingIntent = null
                reportError(getString(R.string.error_send_timed_out))
            }
        }, ACCESSIBILITY_SEND_TIMEOUT_MS)
        pendingMessage = null
        pendingMessageText = null
        pendingContactMatches = emptyList()
        resumeWakeDetection()
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = ComponentName(this, WhatsAppAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        return splitter.any { ComponentName.unflattenFromString(it) == expected }
    }

    private fun normalizePhone(rawNumber: String): String {
        val trimmed = rawNumber.trim()
        val hasPlus = trimmed.startsWith("+")
        val rawDigits = trimmed.filter(Char::isDigit)
        val digits = if (rawDigits.startsWith("00")) rawDigits.drop(2) else rawDigits
        if (digits.isBlank()) return ""
        return when {
            digits.startsWith("91") && digits.length == 12 -> digits
            digits.length == 10 -> "91$digits"
            digits.startsWith("0") && digits.length == 11 -> "91${digits.drop(1)}"
            hasPlus -> digits
            digits.length > 10 -> digits
            else -> "91$digits"
        }
    }

    private fun cancelPendingMessage() {
        openPendingIntent = null
        pendingMessage = null
        pendingMessageText = null
        pendingContactMatches = emptyList()
        sendingConfirmation = false
        clearArmedWhatsAppSend()
    }

    private fun clearArmedWhatsAppSend() {
        getSharedPreferences(WhatsAppAccessibilityService.PREFS_NAME, MODE_PRIVATE)
            .edit()
            .remove(WhatsAppAccessibilityService.KEY_PENDING)
            .remove(WhatsAppAccessibilityService.KEY_ARMED)
            .remove(WhatsAppAccessibilityService.KEY_EXPECTED_TEXT)
            .remove(WhatsAppAccessibilityService.KEY_EXPIRES_AT)
            .apply()
    }

    private fun resumeWakeDetection() {
        speechRecognizer?.destroy()
        speechRecognizer = null
        recognizingCommand = false
        hideListeningOverlay()
        if (enabled) {
            mainHandler.postDelayed({
                if (enabled && !recognizingCommand) {
                    micState = getString(R.string.mic_starting)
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
        micState = getString(R.string.mic_stopped)
        if (error != null) lastError = error
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(PREF_ENABLED, false)
            .putString(PREF_LAST_ERROR, lastError)
            .apply()
        cancelPendingMessage()
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        textToSpeech?.stop()
        audioRecord?.let {
            if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
        }
        hideListeningOverlay()
        reportStatus(error ?: getString(R.string.status_stopped), false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun reportError(message: String) {
        lastError = message
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(PREF_LAST_ERROR, message)
            .apply()
        reportStatus(message, enabled)
        updateNotification(message)
    }

    private fun reportStatus(message: String, isEnabled: Boolean) {
        currentStatus = message
        broadcastStatus(isEnabled)
    }

    private fun broadcastStatus(isEnabled: Boolean = enabled) {
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS, currentStatus)
                .putExtra(EXTRA_ENABLED, isEnabled)
                .putExtra(EXTRA_MIC_STATE, micState)
                .putExtra(EXTRA_MIC_VOLUME_PERCENT, micVolumePercent)
                .putExtra(EXTRA_WAKE_SCORE, wakeScore)
                .putExtra(EXTRA_HIGHEST_WAKE_SCORE, highestWakeScore)
                .putExtra(EXTRA_ERROR, lastError)
        )
    }

    private fun rmsPercent(samples: ShortArray): Float {
        val meanSquare = samples.sumOf { sample ->
            val normalized = sample / 32768.0
            normalized * normalized
        } / samples.size
        return (sqrt(meanSquare) * 100.0).toFloat()
    }

    private fun showListeningOverlay(status: String) {
        if (!Settings.canDrawOverlays(this)) {
            lastError = getString(R.string.error_overlay_permission)
            broadcastStatus()
            return
        }
        if (overlayView != null) {
            updateListeningOverlay(status)
            return
        }

        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.rgb(32, 38, 48))
                cornerRadius = dp(16).toFloat()
            }
        }
        overlayDetails = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(0, 0, 0, dp(8))
        }
        container.addView(
            TextView(this).apply {
                text = getString(R.string.overlay_title)
                setTextColor(Color.WHITE)
                textSize = 20f
                setPadding(0, 0, 0, dp(8))
            }
        )
        container.addView(overlayDetails)
        container.addView(Button(this).apply {
            text = getString(R.string.button_dismiss_overlay)
            setOnClickListener { hideListeningOverlay() }
        })
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            y = dp(32)
        }
        try {
            windowManager.addView(container, params)
            overlayView = container
            updateListeningOverlay(status)
        } catch (error: RuntimeException) {
            overlayView = null
            overlayDetails = null
            lastError = getString(
                R.string.error_overlay_show,
                error.localizedMessage ?: error.javaClass.simpleName
            )
            broadcastStatus()
        }
    }

    private fun updateListeningOverlay(status: String) {
        currentStatus = status
        refreshOverlay()
        broadcastStatus()
    }

    private fun refreshOverlay() {
        overlayDetails?.text = getString(
            R.string.overlay_details,
            currentStatus,
            micState.ifBlank { getString(R.string.mic_starting) },
            "%.1f%%".format(Locale.ROOT, micVolumePercent),
            if (wakeScore >= 0f) "%.3f".format(Locale.ROOT, wakeScore)
            else getString(R.string.score_not_available),
            if (highestWakeScore >= 0f) "%.3f".format(Locale.ROOT, highestWakeScore)
            else getString(R.string.score_not_available),
            lastError.ifBlank { getString(R.string.error_none) }
        )
    }

    private fun hideListeningOverlay() {
        val view = overlayView ?: return
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view)
        } catch (_: IllegalArgumentException) {
            // The window was already removed by the system.
        }
        overlayView = null
        overlayDetails = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
        hideListeningOverlay()
        audioRecord?.let {
            if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
        }
        speechRecognizer?.destroy()
        textToSpeech?.shutdown()
        unregisterReceiver(sendResultReceiver)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.ravialapaka.jarvis.START"
        const val ACTION_STOP = "com.ravialapaka.jarvis.STOP"
        const val ACTION_STATUS = "com.ravialapaka.jarvis.STATUS"
        const val ACTION_OPEN_APP = "com.ravialapaka.jarvis.OPEN_APP"
        const val EXTRA_STATUS = "status"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_MIC_STATE = "mic_state"
        const val EXTRA_MIC_VOLUME_PERCENT = "mic_volume_percent"
        const val EXTRA_WAKE_SCORE = "wake_score"
        const val EXTRA_HIGHEST_WAKE_SCORE = "highest_wake_score"
        const val EXTRA_ERROR = "error"
        const val ACTION_STATUS_REQUEST = "com.ravialapaka.jarvis.STATUS_REQUEST"
        const val EXTRA_PACKAGE = "package"
        const val ACTION_REVIEW_CONTACTS = "com.ravialapaka.jarvis.REVIEW_CONTACTS"
        const val EXTRA_CONTACT_NAMES = "contact_names"
        const val ACTION_SEND_RESULT = "com.ravialapaka.jarvis.SEND_RESULT"
        const val EXTRA_SEND_SUCCEEDED = "send_succeeded"
        const val EXTRA_CONTACT_INDEX = "contact_index"
        const val ACTION_SELECT_CONTACT = "com.ravialapaka.jarvis.SELECT_CONTACT"
        const val ACTION_CANCEL_MESSAGE = "com.ravialapaka.jarvis.CANCEL_MESSAGE"
        const val WHATSAPP_PACKAGE = "com.whatsapp"
        private const val PREFS_NAME = "jarvis_service"
        private const val PREF_ENABLED = "enabled"
        private const val PREF_LAST_ERROR = "last_error"
        private const val CHANNEL_ID = "jarvis_listening"
        private const val NOTIFICATION_ID = 17
        private const val STOP_REQUEST = 18
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SIZE = 1280
        private const val WAKE_THRESHOLD = 0.5f
        private const val SCORE_REPORT_INTERVAL_MS = 500L
        private const val PROMPT = "చెప్పండి రవి"
        private const val PROMPT_ID = "jarvis-prompt"
        private const val SPEECH_START_DELAY_MS = 500L
        private const val RESUME_DELAY_MS = 700L
        private const val REVIEW_REQUEST = 19
        private const val ACCESSIBILITY_SEND_TIMEOUT_MS = 120_000L
        private const val CONFIRMATION_PROMPT_ID = "jarvis-message-confirmation"
    }

    private data class ContactOption(val name: String, val number: String)
    private data class MessageMatch(val contact: ContactOption, val text: String)
    private data class PendingMessage(val contact: ContactOption, val text: String)
}
