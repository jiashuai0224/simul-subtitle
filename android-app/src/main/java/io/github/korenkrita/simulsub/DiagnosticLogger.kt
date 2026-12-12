package io.github.korenkrita.simulsub

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** App-owned diagnostics; no READ_LOGS, ADB, or speech recognition is required. */
object DiagnosticLogger {
    private const val FILE_NAME = "simulsub-diagnostic.log"
    private const val MAX_BYTES = 2L * 1024L * 1024L
    private val lock = Any()
    private val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun record(context: Context, level: String, component: String, message: String, error: Throwable? = null) {
        synchronized(lock) {
            runCatching {
                val dir = File(context.filesDir, "diagnostics").apply { mkdirs() }
                val file = File(dir, FILE_NAME)
                if (file.exists() && file.length() > MAX_BYTES) {
                    File(dir, "$FILE_NAME.1").delete()
                    file.renameTo(File(dir, "$FILE_NAME.1"))
                }
                val safeMessage = message.replace(
                    Regex("(?i)(api[_ -]?key|authorization|bearer)\\s*[:=]\\s*[^\\s,;]+"),
                    "${"$"}1=<redacted>"
                )
                val line = "${formatter.format(Date())} $level/$component [${Thread.currentThread().name}] $safeMessage" +
                    (error?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: "") + "\n"
                file.appendText(line)
            }
        }
    }

    fun info(context: Context, component: String, message: String) = record(context, "I", component, message)
    fun warn(context: Context, component: String, message: String, error: Throwable? = null) =
        record(context, "W", component, message, error)
    fun error(context: Context, component: String, message: String, error: Throwable? = null) =
        record(context, "E", component, message, error)

    fun exportToDownloads(context: Context): String {
        val source = File(File(context.filesDir, "diagnostics"), FILE_NAME)
        if (!source.exists()) info(context, "Diagnostics", "Export requested before any service run")
        val outputName = "SimulSub-diagnostic-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.txt"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, outputName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法创建下载文件")
        try {
            resolver.openOutputStream(uri)?.use { output ->
                if (source.exists()) source.inputStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var remaining = MAX_BYTES
                    while (remaining > 0) {
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        remaining -= count
                    }
                } else {
                    output.write("尚无诊断记录。请启动服务并复现问题后再次导出。\n".toByteArray())
                }
            } ?: throw IllegalStateException("无法写入下载文件")
            if (Build.VERSION.SDK_INT >= 29) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }
            return outputName
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }
}
