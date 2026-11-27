package com.toothless.collar

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.CellSignalStrengthLte
import android.telephony.TelephonyManager

/**
 * Which connection the watch has right now, and how strong the cell signal is, for the debug info.
 * Needs only ACCESS_NETWORK_STATE. Cell signal is unknown while the watch has parked its cellular
 * radio (it does that on Wi-Fi or near the paired phone).
 */
object NetInfo {
    data class Snapshot(
        val net: String,     // "wifi", "cell", "phone" (Bluetooth via the paired phone), "none"
        val cellLevel: Int,  // 0..4 bars, -1 = unknown
        val rsrp: Int,       // LTE signal dBm (about -80 strong .. -120 barely), 0 = unknown
    ) {
        fun describe(): String = buildString {
            append(when (net) { "cell" -> "LTE"; "wifi" -> "Wi-Fi"; "phone" -> "phone (Bluetooth)"; else -> "no connection" })
            if (cellLevel >= 0) append(", cell ${cellLevel}/4")
            if (rsrp != 0) append(" ($rsrp dBm)")
        }
    }

    fun now(context: Context): Snapshot {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val net = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "phone"
            else -> "other"
        }
        val ss = runCatching { context.getSystemService(TelephonyManager::class.java)?.signalStrength }.getOrNull()
        val lte = ss?.getCellSignalStrengths(CellSignalStrengthLte::class.java)?.firstOrNull()
        val rsrp = lte?.rsrp?.takeIf { it != Int.MAX_VALUE && it < 0 } ?: 0
        return Snapshot(net, ss?.level ?: -1, rsrp)
    }
}
