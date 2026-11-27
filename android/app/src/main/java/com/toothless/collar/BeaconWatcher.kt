package com.toothless.collar

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * Optional: watches for one Bluetooth LE beacon (e.g. stuck by the house door).
 * Seeing it with a strong signal means "at the house", no GPS needed.
 * The scan is filtered to one address, so the Bluetooth chip does the work in low power.
 */
class BeaconWatcher(
    private val context: Context,
    private val onSeen: () -> Unit,
) {
    @Volatile var lastSeenMs = 0L
        private set
    @Volatile var lastRssi = -127
        private set

    private var scanner: BluetoothLeScanner? = null
    private var address = ""

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            lastSeenMs = System.currentTimeMillis()
            lastRssi = result.rssi
            onSeen()
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.maxByOrNull { it.timestampNanos }?.let { onScanResult(0, it) }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w("BeaconWatcher", "scan failed: $errorCode")
        }
    }

    fun seenRecently(minRssi: Int, windowMs: Long = 90_000L): Boolean =
        address.isNotEmpty() &&
            System.currentTimeMillis() - lastSeenMs < windowMs &&
            lastRssi >= minRssi

    @SuppressLint("MissingPermission")
    fun configure(newAddress: String) {
        val a = newAddress.trim().uppercase()
        if (a == address) return
        stop()
        address = a
        if (a.isEmpty()) return
        if (!BluetoothAdapter.checkBluetoothAddress(a)) {
            Log.w("BeaconWatcher", "Not a valid Bluetooth address: $a")
            address = ""
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w("BeaconWatcher", "BLUETOOTH_SCAN not granted")
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val s = adapter.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder().setDeviceAddress(a).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()
        try {
            s.startScan(listOf(filter), settings, callback)
            scanner = s
        } catch (e: Exception) {
            Log.w("BeaconWatcher", "couldn't start scan", e)
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        try {
            scanner?.stopScan(callback)
        } catch (_: Exception) {
        }
        scanner = null
    }
}
