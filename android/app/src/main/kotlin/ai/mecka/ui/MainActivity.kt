package ai.mecka.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import ai.mecka.R
import ai.mecka.pal.android.AndroidSystemAccessor
import ai.mecka.services.MeckaMainService

/**
 * Launcher screen: collects the runtime permissions Mecka needs and shows
 * whether the accessibility service and notification listener are enabled
 * (spec §9.4 Phase 1/2).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var systemAccessor: AndroidSystemAccessor

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        systemAccessor = AndroidSystemAccessor(this)
        systemAccessor.attachActivity(this)

        statusText = findViewById(R.id.statusText)
        findViewById<Button>(R.id.startServiceButton).setOnClickListener {
            MeckaMainService.start(this)
            refreshStatus()
        }
        findViewById<Button>(R.id.debugOverlayButton).setOnClickListener {
            startActivity(
                Intent(this, DebugOverlayActivity::class.java)
                    .putExtra(DebugOverlayActivity.EXTRA_SHOW_AGENTS, true)
                    .putExtra(DebugOverlayActivity.EXTRA_SHOW_STATE, true)
                    .putExtra(DebugOverlayActivity.EXTRA_SHOW_LOGS, true)
            )
        }

        checkPermissions()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            refreshStatus()
        }
    }

    /** Requests every runtime permission the baseline agents depend on. */
    private fun checkPermissions() {
        val missing = requiredPermissions().filterNot { isGranted(it) }
        if (missing.isEmpty()) {
            refreshStatus()
            return
        }
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_CODE_PERMISSIONS)
        refreshStatus()
    }

    private fun checkAccessibilityService(): Boolean = systemAccessor.isAccessibilityServiceEnabled()

    private fun checkNotificationListener(): Boolean = systemAccessor.isNotificationListenerEnabled()

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requiredPermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun refreshStatus() {
        val missing = requiredPermissions().filterNot { isGranted(it) }
        val accessibility = checkAccessibilityService()
        val notifications = checkNotificationListener()

        statusText.text = buildString {
            append("Permissions: ")
            append(if (missing.isEmpty()) "granted" else "missing ${missing.size}")
            append("\nAccessibility service: ")
            append(if (accessibility) "enabled" else "disabled — tap to open settings")
            append("\nNotification listener: ")
            append(if (notifications) "enabled" else "disabled — tap to open settings")
        }

        statusText.setOnClickListener {
            when {
                !accessibility -> openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS, REQUEST_CODE_ACCESSIBILITY)
                !notifications -> openSettings(ACTION_NOTIFICATION_LISTENER_SETTINGS, REQUEST_CODE_NOTIFICATION)
                missing.isNotEmpty() -> checkPermissions()
            }
        }
    }

    private fun openSettings(action: String, requestCode: Int) {
        try {
            startActivityForResult(Intent(action), requestCode)
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    companion object {
        const val REQUEST_CODE_ACCESSIBILITY = 1001
        const val REQUEST_CODE_NOTIFICATION = 1002
        const val REQUEST_CODE_PERMISSIONS = 1003

        /** `Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS` (API 22+ constant). */
        const val ACTION_NOTIFICATION_LISTENER_SETTINGS =
            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"
    }
}
