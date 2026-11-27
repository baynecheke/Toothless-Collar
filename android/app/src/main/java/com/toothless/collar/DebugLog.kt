package com.toothless.collar

import android.content.Context
import android.util.Log
import java.io.File

/**
 * A short event history kept on the watch (and in a file, so it survives restarts). The newest
 * entries go up with every status upload and show in the map page's Debug box, so problems can be
 * seen without connecting the watch to a computer. Everything is also written to logcat.
 */
object DebugLog {
    private const val MAX = 80
    private const val TAG = "CollarDebug"
    private var file: File? = null
    private val entries = ArrayDeque<Pair<Long, String>>()

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.filesDir, "debug_log.tsv")
        file = f
        runCatching {
            if (f.exists()) f.forEachLine { line ->
                val tab = line.indexOf('\t')
                val t = if (tab > 0) line.substring(0, tab).toLongOrNull() else null
                if (t != null) entries.addLast(t to line.substring(tab + 1))
            }
            while (entries.size > MAX) entries.removeFirst()
        }
    }

    @Synchronized
    fun event(message: String) {
        Log.i(TAG, message)
        entries.addLast(System.currentTimeMillis() to message.replace('\n', ' ').replace('\t', ' '))
        while (entries.size > MAX) entries.removeFirst()
        val f = file ?: return
        runCatching { f.writeText(entries.joinToString("") { "${it.first}\t${it.second}\n" }) }
            .onFailure { Log.w(TAG, "couldn't save debug log", it) }
    }

    /** Newest last, as `{t, m}` maps for Firestore. */
    @Synchronized
    fun recent(n: Int): List<Map<String, Any>> =
        entries.toList().takeLast(n).map { mapOf("t" to it.first, "m" to it.second) }
}
