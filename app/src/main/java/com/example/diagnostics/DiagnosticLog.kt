package com.example.diagnostics

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * A small on-device log the user can share from Settings, so problems on a real phone can be
 * diagnosed without a debugger. It records timings and decisions, never tokens or credentials.
 * Temporary: remove once camera startup and alert delivery are understood.
 */
object DiagnosticLog {
    private const val MAX_BYTES = 512 * 1024L
    private const val FILE_NAME = "diagnostics.log"

    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DiagnosticLog").apply { isDaemon = true }
    }

    @Volatile
    private var file: File? = null

    fun initialize(context: Context) {
        file = File(context.noBackupFilesDir, FILE_NAME)
    }

    fun log(tag: String, message: String) {
        Log.i("NestInstant/$tag", message)
        val target = file ?: return
        val line = "${timestamp()} [$tag] $message\n"
        writer.execute {
            runCatching {
                target.appendText(line)
                // Keep the newest half once the cap is hit, so the log never grows without bound.
                if (target.length() > MAX_BYTES) {
                    val text = target.readText()
                    target.writeText(text.substring(text.length / 2).substringAfter('\n'))
                }
            }
        }
    }

    /** Builds a share intent with the log attached, or null if nothing has been logged yet. */
    fun createShareIntent(context: Context): Intent? {
        val source = file ?: return null
        // Wait for pending writes so the export includes the most recent lines.
        runCatching { writer.submit {}.get() }
        if (!source.isFile) return null

        val shareDir = File(context.cacheDir, "shared").apply { mkdirs() }
        val export = File(shareDir, "nestinstant-log.txt")
        export.writeText(header() + source.readText())
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", export)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "NestInstant diagnostic log")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share diagnostic log")
    }

    private fun header(): String =
        "NestInstant ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), " +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
            "${Build.MANUFACTURER} ${Build.MODEL}\n\n"

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
}
