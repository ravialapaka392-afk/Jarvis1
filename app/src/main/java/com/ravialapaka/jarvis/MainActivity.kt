package com.ravialapaka.jarvis

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.app.AlertDialog

class MainActivity : android.app.Activity() {
    private lateinit var toggleButton: Button
    private lateinit var statusText: TextView
    private lateinit var micStateText: TextView
    private lateinit var micVolumeText: TextView
    private lateinit var wakeScoreText: TextView
    private lateinit var highestWakeScoreText: TextView
    private lateinit var errorText: TextView
    private lateinit var overlayPermissionButton: Button
    private lateinit var batteryPermissionButton: Button
    private var isOn = false
    private var requestStartAfterPermission = false

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                JarvisService.ACTION_STATUS -> {
                    statusText.text = intent.getStringExtra(JarvisService.EXTRA_STATUS)
                        ?: getString(R.string.status_ready)
                    micStateText.text = getString(
                        R.string.live_mic_state,
                        intent.getStringExtra(JarvisService.EXTRA_MIC_STATE)
                            ?: getString(R.string.mic_unknown)
                    )
                    micVolumeText.text = getString(
                        R.string.live_mic_volume,
                        "%.1f%%".format(
                            java.util.Locale.ROOT,
                            intent.getFloatExtra(JarvisService.EXTRA_MIC_VOLUME_PERCENT, 0f)
                        )
                    )
                    val score = intent.getFloatExtra(JarvisService.EXTRA_WAKE_SCORE, -1f)
                    wakeScoreText.text = getString(
                        R.string.live_wake_score,
                        if (score >= 0f) "%.3f".format(java.util.Locale.ROOT, score)
                        else getString(R.string.score_not_available)
                    )
                    val highestScore =
                        intent.getFloatExtra(JarvisService.EXTRA_HIGHEST_WAKE_SCORE, -1f)
                    highestWakeScoreText.text = getString(
                        R.string.live_highest_wake_score,
                        if (highestScore >= 0f) "%.3f".format(java.util.Locale.ROOT, highestScore)
                        else getString(R.string.score_not_available)
                    )
                    errorText.text = getString(
                        R.string.live_error,
                        intent.getStringExtra(JarvisService.EXTRA_ERROR)
                            ?.takeIf(String::isNotBlank)
                            ?: getString(R.string.error_none)
                    )
                    if (intent.hasExtra(JarvisService.EXTRA_ENABLED)) {
                        setEnabled(intent.getBooleanExtra(JarvisService.EXTRA_ENABLED, false))
                    }
                }
                JarvisService.ACTION_OPEN_APP -> {
                    intent.getStringExtra(JarvisService.EXTRA_PACKAGE)?.let(::openApp)
                }
                JarvisService.ACTION_REVIEW_CONTACTS -> showContactChoices(intent)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        isOn = getPreferences(MODE_PRIVATE).getBoolean(PREF_ENABLED, false)
        updateButton()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction(JarvisService.ACTION_STATUS)
            addAction(JarvisService.ACTION_OPEN_APP)
            addAction(JarvisService.ACTION_REVIEW_CONTACTS)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(serviceReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(serviceReceiver, filter)
        }
        handlePendingLaunch(intent)
        startService(
            Intent(this, JarvisService::class.java).setAction(JarvisService.ACTION_STATUS_REQUEST)
        )
        updatePermissionButtons()
    }

    override fun onPause() {
        unregisterReceiver(serviceReceiver)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePendingLaunch(intent)
    }

    private fun buildScreen() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        val title = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 32f
            gravity = Gravity.CENTER
        }
        statusText = TextView(this).apply {
            text = getString(R.string.status_ready)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 24)
        }
        micStateText = TextView(this).apply {
            text = getString(R.string.live_mic_state, getString(R.string.mic_unknown))
            textSize = 16f
        }
        micVolumeText = TextView(this).apply {
            text = getString(R.string.live_mic_volume, "0.0%")
            textSize = 16f
        }
        wakeScoreText = TextView(this).apply {
            text = getString(R.string.live_wake_score, getString(R.string.score_not_available))
            textSize = 16f
        }
        highestWakeScoreText = TextView(this).apply {
            text = getString(
                R.string.live_highest_wake_score,
                getString(R.string.score_not_available)
            )
            textSize = 16f
        }
        errorText = TextView(this).apply {
            text = getString(R.string.live_error, getString(R.string.error_none))
            textSize = 14f
            setPadding(0, 8, 0, 16)
        }
        toggleButton = Button(this).apply {
            setOnClickListener {
                if (isOn) {
                    stopListening()
                } else {
                    requestPermissionsAndStart()
                }
            }
        }
        content.addView(title)
        content.addView(statusText)
        content.addView(micStateText)
        content.addView(micVolumeText)
        content.addView(wakeScoreText)
        content.addView(highestWakeScoreText)
        content.addView(errorText)
        content.addView(toggleButton)
        val helpText = TextView(this).apply {
            text = getString(R.string.whatsapp_permissions_help)
            textSize = 13f
            maxLines = 4
            setPadding(0, 24, 0, 12)
        }
        val accessibilityButton = Button(this).apply {
            text = getString(R.string.button_accessibility)
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    statusText.text = getString(R.string.error_accessibility_settings)
                }
            }
        }
        content.addView(helpText)
        content.addView(accessibilityButton)
        overlayPermissionButton = Button(this).apply {
            setOnClickListener {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: ActivityNotFoundException) {
                    statusText.text = getString(R.string.error_overlay_settings)
                }
            }
        }
        content.addView(overlayPermissionButton)
        batteryPermissionButton = Button(this).apply {
            setOnClickListener {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: ActivityNotFoundException) {
                    statusText.text = getString(R.string.error_battery_settings)
                }
            }
        }
        content.addView(batteryPermissionButton)
        setContentView(ScrollView(this).apply { addView(content) })
    }

    private fun updatePermissionButtons() {
        if (!::overlayPermissionButton.isInitialized) return
        val overlayAllowed = Settings.canDrawOverlays(this)
        overlayPermissionButton.text = getString(
            if (overlayAllowed) R.string.button_overlay_granted
            else R.string.button_overlay_permission
        )
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        val batteryExempt = powerManager.isIgnoringBatteryOptimizations(packageName)
        batteryPermissionButton.text = getString(
            if (batteryExempt) R.string.button_battery_granted
            else R.string.button_battery_permission
        )
    }

    private fun requestPermissionsAndStart() {
        val required = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= 33) required += Manifest.permission.POST_NOTIFICATIONS
        val missing = required.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestStartAfterPermission = true
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
            return
        }
        startListening()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS || !requestStartAfterPermission) return
        requestStartAfterPermission = false
        val microphoneGranted =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notificationsGranted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (microphoneGranted && notificationsGranted
        ) {
            startListening()
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                statusText.text = getString(R.string.error_contacts_permission)
            }
        } else {
            statusText.text = getString(R.string.error_permissions)
            Toast.makeText(this, R.string.error_permissions, Toast.LENGTH_LONG).show()
        }
    }

    private fun startListening() {
        val serviceIntent = Intent(this, JarvisService::class.java).setAction(JarvisService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        setEnabled(true)
        statusText.text = getString(R.string.status_starting)
    }

    private fun stopListening() {
        startService(Intent(this, JarvisService::class.java).setAction(JarvisService.ACTION_STOP))
        setEnabled(false)
        statusText.text = getString(R.string.status_stopped)
    }

    private fun setEnabled(enabled: Boolean) {
        isOn = enabled
        getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, enabled).apply()
        updateButton()
    }

    private fun updateButton() {
        if (::toggleButton.isInitialized) {
            toggleButton.text = if (isOn) getString(R.string.button_off) else getString(R.string.button_on)
        }
    }

    private fun handlePendingLaunch(source: Intent?) {
        if (source?.action == ACTION_OPEN_WHATSAPP) {
            openConfirmedWhatsApp(source)
            source.action = null
            source.data = null
            source.removeExtra(EXTRA_MESSAGE_TEXT)
        }
        if (source?.action == JarvisService.ACTION_REVIEW_CONTACTS) {
            showContactChoices(source)
            source.action = null
            source.removeExtra(JarvisService.EXTRA_CONTACT_NAMES)
        }
        val packageName = source?.getStringExtra(JarvisService.EXTRA_PACKAGE) ?: return
        source.removeExtra(JarvisService.EXTRA_PACKAGE)
        openApp(packageName)
    }

    private fun openConfirmedWhatsApp(source: Intent) {
        val uri = source.data ?: return
        val message = source.getStringExtra(EXTRA_MESSAGE_TEXT) ?: return
        val settings = getSharedPreferences(WhatsAppAccessibilityService.PREFS_NAME, MODE_PRIVATE)
        if (!settings.getBoolean(WhatsAppAccessibilityService.KEY_PENDING, false) ||
            System.currentTimeMillis() > settings.getLong(
                WhatsAppAccessibilityService.KEY_EXPIRES_AT,
                0L
            )
        ) {
            clearWhatsAppSendState()
            statusText.text = getString(R.string.error_send_timed_out)
            return
        }
        settings.edit()
            .putBoolean(WhatsAppAccessibilityService.KEY_PENDING, false)
            .putBoolean(WhatsAppAccessibilityService.KEY_ARMED, true)
            .putString(WhatsAppAccessibilityService.KEY_EXPECTED_TEXT, message)
            .apply()
        val whatsappIntent = Intent(Intent.ACTION_VIEW, uri).setPackage(JarvisService.WHATSAPP_PACKAGE)
        try {
            startActivity(whatsappIntent)
        } catch (_: ActivityNotFoundException) {
            clearWhatsAppSendState()
            statusText.text = getString(R.string.error_whatsapp_unavailable)
        } catch (_: SecurityException) {
            clearWhatsAppSendState()
            statusText.text = getString(R.string.error_open_app)
        }
    }

    private fun clearWhatsAppSendState() {
        getSharedPreferences(WhatsAppAccessibilityService.PREFS_NAME, MODE_PRIVATE).edit()
            .remove(WhatsAppAccessibilityService.KEY_PENDING)
            .remove(WhatsAppAccessibilityService.KEY_ARMED)
            .remove(WhatsAppAccessibilityService.KEY_EXPECTED_TEXT)
            .remove(WhatsAppAccessibilityService.KEY_EXPIRES_AT)
            .apply()
    }

    private fun showContactChoices(intent: Intent) {
        val names = intent.getStringArrayListExtra(JarvisService.EXTRA_CONTACT_NAMES) ?: return
        if (names.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.title_choose_contact)
            .setItems(names.toTypedArray()) { _, which ->
                startService(
                    Intent(this, JarvisService::class.java)
                        .setAction(JarvisService.ACTION_SELECT_CONTACT)
                        .putExtra(JarvisService.EXTRA_CONTACT_INDEX, which)
                )
            }
            .setOnCancelListener {
                startService(
                    Intent(this, JarvisService::class.java)
                        .setAction(JarvisService.ACTION_CANCEL_MESSAGE)
                )
            }
            .show()
    }

    private fun openApp(packageName: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            statusText.text = getString(R.string.error_app_unavailable)
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(launchIntent)
        } catch (error: ActivityNotFoundException) {
            statusText.text = getString(R.string.error_app_unavailable)
        } catch (error: SecurityException) {
            statusText.text = getString(R.string.error_open_app)
        }
    }

    companion object {
        const val ACTION_OPEN_WHATSAPP = "com.ravialapaka.jarvis.OPEN_WHATSAPP"
        const val EXTRA_MESSAGE_TEXT = "message_text"
        private const val REQUEST_PERMISSIONS = 100
        private const val PREF_ENABLED = "enabled"
    }
}
