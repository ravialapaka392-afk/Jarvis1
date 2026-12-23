package com.ravialapaka.jarvis

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : android.app.Activity() {
    private lateinit var toggleButton: Button
    private lateinit var statusText: TextView
    private var isOn = false
    private var requestStartAfterPermission = false

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                JarvisService.ACTION_STATUS -> {
                    statusText.text = intent.getStringExtra(JarvisService.EXTRA_STATUS)
                        ?: getString(R.string.status_ready)
                    if (intent.hasExtra(JarvisService.EXTRA_ENABLED)) {
                        setEnabled(intent.getBooleanExtra(JarvisService.EXTRA_ENABLED, false))
                    }
                }
                JarvisService.ACTION_OPEN_APP -> {
                    intent.getStringExtra(JarvisService.EXTRA_PACKAGE)?.let(::openApp)
                }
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
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(serviceReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(serviceReceiver, filter)
        }
        handlePendingLaunch(intent)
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
        val root = LinearLayout(this).apply {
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
        toggleButton = Button(this).apply {
            setOnClickListener {
                if (isOn) {
                    stopListening()
                } else {
                    requestPermissionsAndStart()
                }
            }
        }
        root.addView(title)
        root.addView(statusText)
        root.addView(toggleButton)
        setContentView(root)
    }

    private fun requestPermissionsAndStart() {
        val required = mutableListOf(Manifest.permission.RECORD_AUDIO)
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
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            startListening()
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
        val packageName = source?.getStringExtra(JarvisService.EXTRA_PACKAGE) ?: return
        source.removeExtra(JarvisService.EXTRA_PACKAGE)
        openApp(packageName)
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
        private const val REQUEST_PERMISSIONS = 100
        private const val PREF_ENABLED = "enabled"
    }
}
