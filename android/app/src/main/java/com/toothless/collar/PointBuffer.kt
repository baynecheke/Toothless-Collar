package com.toothless.collar

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToLong

/**
 * Location points waiting to be uploaded. Kept in memory and mirrored to a small file
 * so a restart doesn't lose them. Once handed to Firestore, the Firestore SDK keeps
 * its own offline queue, so points survive dead zones too.
 */
class PointBuffer(context: Context) {
    private val file = File(context.filesDir, "pending_points.jsonl")
    private val points = mutableListOf<Map<String, Any>>()

    init {
        load()
    }

    val size: Int
        @Synchronized get() = points.size

    @Synchronized
    fun add(t: Long, lat: Double, lng: Double, acc: Double, bat: Int, zone: String, extra: Map<String, Any> = emptyMap()) {
        val p = mapOf(
            "t" to t,
            "lat" to round(lat, 1e6),
            "lng" to round(lng, 1e6),
            "acc" to round(acc, 10.0),
            "bat" to bat,
            "z" to zone,
        ) + extra
        points.add(p)
        try {
            file.appendText(JSONObject(p).toString() + "\n")
        } catch (e: Exception) {
            Log.w("PointBuffer", "couldn't persist point", e)
        }
    }

    @Synchronized
    fun drain(): List<Map<String, Any>> {
        val out = points.toList()
        points.clear()
        file.delete()
        return out
    }

    private fun load() {
        if (!file.exists()) return
        try {
            file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                runCatching {
                    val o = JSONObject(line)
                    o.getLong("t") // must have a time
                    points.add(o.keys().asSequence().associateWith { o.get(it) })
                }
            }
        } catch (e: Exception) {
            Log.w("PointBuffer", "couldn't read saved points", e)
        }
    }

    private fun round(v: Double, scale: Double) = (v * scale).roundToLong() / scale
}
