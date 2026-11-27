package com.toothless.collar

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Sends push alerts through ntfy (https://ntfy.sh). No account or server code needed. */
object Ntfy {
    private const val TAG = "Ntfy"
    private val executor = Executors.newSingleThreadExecutor()

    /**
     * @param priority 1 (min) to 5 (max). 4 = high (makes a sound), 2 = low.
     * @param tags comma-separated ntfy tags; known ones become emoji (e.g. "house,cat").
     */
    fun send(
        server: String,
        topic: String,
        title: String,
        body: String,
        priority: Int,
        tags: String,
        clickUrl: String,
    ) {
        if (topic.isBlank()) {
            Log.w(TAG, "No ntfy topic set; alert dropped: $title")
            return
        }
        executor.execute {
            for (attempt in 1..3) {
                try {
                    val conn = URL("${server.trimEnd('/')}/$topic").openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 15_000
                    conn.setRequestProperty("Title", title)          // header: keep ASCII
                    conn.setRequestProperty("Priority", priority.toString())
                    conn.setRequestProperty("Tags", tags)
                    if (clickUrl.isNotBlank()) conn.setRequestProperty("Click", clickUrl)
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    conn.disconnect()
                    if (code in 200..299) return@execute
                    Log.w(TAG, "ntfy answered HTTP $code")
                } catch (e: Exception) {
                    Log.w(TAG, "ntfy attempt $attempt failed", e)
                }
                Thread.sleep(15_000L * attempt)
            }
        }
    }
}
