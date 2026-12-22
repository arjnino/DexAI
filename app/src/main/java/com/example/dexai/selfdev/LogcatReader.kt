package com.example.dexai.selfdev

import android.os.Process
import com.example.dexai.core.security.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Reads the app's own process logcat buffer (permitted on standard Android with zero extra permissions)
 * to expose real runtime errors, Compose exceptions, and crash stacktraces to the agent.
 */
object LogcatReader {
    suspend fun read(lines: Int = 80, filter: String = "all"): String = withContext(Dispatchers.IO) {
        val safeLines = lines.coerceIn(10, 400)
        val pid = Process.myPid()
        val norm = filter.trim().lowercase()
        val args = when (norm) {
            "error", "errors" -> listOf("logcat", "-d", "-t", safeLines.toString(), "--pid=$pid", "*:E")
            "warn", "warnings" -> listOf("logcat", "-d", "-t", safeLines.toString(), "--pid=$pid", "*:W")
            "crash", "crashes" -> listOf("logcat", "-d", "-b", "crash", "-t", safeLines.toString())
            else -> listOf("logcat", "-d", "-t", safeLines.toString(), "--pid=$pid")
        }
        runCatching {
            val proc = ProcessBuilder(args).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            proc.waitFor(5, TimeUnit.SECONDS)
            val clean = SecretRedactor.redact(out).trim()
            if (clean.isBlank()) "No logcat entries for filter='$norm' (pid=$pid)."
            else clean.takeLast(14_000)
        }.getOrElse { err ->
            "logcat unavailable: ${err.message}"
        }
    }
}
