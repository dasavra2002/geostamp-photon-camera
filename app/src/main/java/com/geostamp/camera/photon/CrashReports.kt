package com.geostamp.camera.photon

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.hinnka.mycamera.BuildConfig
import com.hinnka.mycamera.R
import com.hinnka.mycamera.utils.PLog
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves a report when the app crashes, so the next launch can offer to view or share it.
 *
 * Reports stay in app storage (`files/crash_reports/`); nothing is sent anywhere unless the
 * user shares one. The newest [MAX_REPORTS] are kept.
 */
object CrashReports {
    private const val DIR = "crash_reports"
    private const val PENDING_MARKER = "pending"
    private const val MAX_REPORTS = 5
    private const val MAX_LOG_CHARS = 200_000

    private fun dir(context: Context) = File(context.filesDir, DIR)

    /** Call first thing in Application.onCreate. Keeps any handler installed before it. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { save(app, thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun save(context: Context, thread: Thread, error: Throwable) {
        val now = Date()
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val log = runCatching { PLog.getFormattedLogs(context) }.getOrDefault("").takeLast(MAX_LOG_CHARS)
        val text = buildString {
            append("GeoStamp crash report\n")
            append("Time: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(now)).append('\n')
            append("App: ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE)
                .append(", ").append(BuildConfig.FLAVOR).append(' ').append(BuildConfig.BUILD_TYPE).append(")\n")
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (Android ").append(Build.VERSION.RELEASE).append(", API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Thread: ").append(thread.name).append("\n\n")
            append(trace)
            if (log.isNotEmpty()) append("\n\n=== Recent app log ===\n").append(log)
        }
        val dir = dir(context).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)
        File(dir, "crash_$stamp.txt").writeText(text)
        File(dir, PENDING_MARKER).writeText(stamp)
        reports(context).drop(MAX_REPORTS).forEach { it.delete() }
    }

    /** Saved reports, newest first. */
    fun reports(context: Context): List<File> =
        dir(context).listFiles { f -> f.isFile && f.name.startsWith("crash_") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.name }
            .orEmpty()

    /** The newest report if the app crashed since the user last saw the prompt. */
    fun pendingReport(context: Context): File? {
        if (!File(dir(context), PENDING_MARKER).exists()) return null
        return reports(context).firstOrNull()
    }

    fun markSeen(context: Context) {
        File(dir(context), PENDING_MARKER).delete()
    }

    fun share(context: Context, report: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", report)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.geostamp_crash_share_subject))
            putExtra(Intent.EXTRA_TEXT, report.useLines { lines -> lines.take(40).joinToString("\n") })
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(report.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(send, context.getString(R.string.geostamp_crash_share))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

/** Shows "GeoStamp closed unexpectedly" once after a crash, with View, Share and Dismiss. */
@Composable
fun CrashReportPrompt() {
    val context = LocalContext.current
    var report by remember { mutableStateOf(CrashReports.pendingReport(context)) }
    var showDetails by remember { mutableStateOf(false) }
    val current = report ?: return
    val close = {
        CrashReports.markSeen(context)
        report = null
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.geostamp_crash_title)) },
        text = {
            if (showDetails) {
                val text = remember(current) { runCatching { current.readText() }.getOrDefault("") }
                SelectionContainer(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(text, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp)
                }
            } else {
                Text(stringResource(R.string.geostamp_crash_message))
            }
        },
        confirmButton = {
            TextButton(onClick = { CrashReports.share(context, current) }) {
                Text(stringResource(R.string.geostamp_crash_share))
            }
        },
        dismissButton = {
            if (!showDetails) {
                TextButton(onClick = { showDetails = true }) {
                    Text(stringResource(R.string.geostamp_crash_view))
                }
            }
            TextButton(onClick = close) {
                Text(stringResource(R.string.geostamp_crash_dismiss))
            }
        }
    )
}
