package com.toothless.collar

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/** Setup screen on the watch: permissions, start/stop, and tests. */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            statusView.text = CollarService.statusText + "\n\n" + permissionSummary()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusView = findViewById(R.id.status)

        findViewById<Button>(R.id.btn_permissions).setOnClickListener { requestBasicPermissions() }
        findViewById<Button>(R.id.btn_background).setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
        }
        findViewById<Button>(R.id.btn_start).setOnClickListener {
            if (has(Manifest.permission.ACCESS_FINE_LOCATION)) {
                val wasOn = trackingOn()
                CollarService.start(this)
                toast(if (wasOn) "Already tracking" else "Tracking started")
            } else {
                requestBasicPermissions()
            }
        }
        findViewById<Button>(R.id.btn_stop).setOnClickListener {
            CollarService.stop(this)
            toast("Tracking stopped")
        }
        findViewById<Button>(R.id.btn_sync).setOnClickListener {
            if (!trackingOn()) {
                toast("Start tracking first")
                return@setOnClickListener
            }
            startService(Intent(this, CollarService::class.java).setAction(CollarService.ACTION_SYNC_NOW))
            toast("Syncing… GPS fix can take 30 s")
        }
        findViewById<Button>(R.id.btn_alert).setOnClickListener {
            startService(Intent(this, CollarService::class.java).setAction(CollarService.ACTION_TEST_ALERT))
            toast("Test alert sent")
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun requestBasicPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) perms += Manifest.permission.BLUETOOTH_SCAN
        requestPermissions(perms.toTypedArray(), 1)
    }

    private fun has(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** "Start tracking" was pressed (and not "Stop"): tracking runs and restarts after reboots. */
    private fun trackingOn() =
        getSharedPreferences(CollarService.PREFS, MODE_PRIVATE).getBoolean("enabled", false)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun permissionSummary(): String {
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        return buildString {
            appendLine("Tracking: ${if (trackingOn()) "ON" else "OFF"}")
            appendLine("Location ${mark(has(Manifest.permission.ACCESS_FINE_LOCATION))}")
            append("All-the-time ${mark(has(Manifest.permission.ACCESS_BACKGROUND_LOCATION))}")
        }
    }
}
