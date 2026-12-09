package io.github.vsh147.ifsee

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class LogNode(
    val className: String,
    val text: String,
    val description: String,
    val viewId: String,
    val children: List<LogNode>
)

class EventLogWriter private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val currentFile = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, FILE_NAME)
    private val oldFile = File(currentFile.parentFile, OLD_FILE_NAME)
    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, THREAD_NAME) }
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun getFile(): File = currentFile

    fun clear() {
        val task = executor.submit {
            synchronized(lock) {
                if (currentFile.exists() && !currentFile.delete()) {
                    Log.w(TAG, "Failed to delete event log")
                }
                if (oldFile.exists() && !oldFile.delete()) {
                    Log.w(TAG, "Failed to delete old event log")
                }
            }
        }
        try {
            task.get()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear event log", e)
        }
    }

    fun enqueue(ruleName: String, roots: List<LogNode>) {
        val timestamp = timeFormat.format(Date())
        executor.execute {
            try {
                synchronized(lock) {
                    rotateIfNeeded()

                    val entry = StringBuilder()
                    entry.append(timestamp)
                        .append(' ')
                        .append(sanitizeHeader(ruleName))
                        .append('\n')

                    for (root in roots) {
                        appendNode(entry, root, 0)
                    }
                    entry.append('\n')

                    currentFile.appendText(entry.toString(), Charsets.UTF_8)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write event log", e)
            }
        }
    }

    private fun appendNode(out: StringBuilder, node: LogNode, depth: Int) {
        out.append(INDENT.repeat(depth))
            .append('<')
            .append(node.className.ifEmpty { UNKNOWN_CLASS })
            .append('>')

        if (node.text.isNotEmpty()) {
            out.append(" text=\"").append(escape(node.text)).append('"')
        }
        if (node.description.isNotEmpty()) {
            out.append(" desc=\"").append(escape(node.description)).append('"')
        }
        if (node.viewId.isNotEmpty()) {
            out.append(" id=\"").append(escape(node.viewId)).append('"')
        }
        out.append('\n')

        for (child in node.children) {
            appendNode(out, child, depth + 1)
        }
    }

    private fun rotateIfNeeded() {
        if (!currentFile.exists() || currentFile.length() <= MAX_FILE_SIZE) return

        if (oldFile.exists() && !oldFile.delete()) {
            Log.w(TAG, "Failed to delete previous event log")
            return
        }
        if (!currentFile.renameTo(oldFile)) {
            Log.w(TAG, "Failed to rotate event log")
        }
    }

    private fun sanitizeHeader(value: String): String =
        value
            .replace("\r", "\\r")
            .replace("\n", "\\n")
            .replace("\t", "\\t")

    private fun escape(value: String): String =
        value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
            .replace("\t", "\\t")

    companion object {
        private const val TAG = "EventLogWriter"
        private const val FILE_NAME = "events_log.txt"
        private const val OLD_FILE_NAME = "events_log.old.txt"
        private const val THREAD_NAME = "event-log-writer"
        private const val INDENT = "  "
        private const val UNKNOWN_CLASS = "node"
        private const val MAX_FILE_SIZE = 25L * 1024L * 1024L

        @Volatile
        private var instance: EventLogWriter? = null

        fun get(context: Context): EventLogWriter =
            instance ?: synchronized(this) {
                instance ?: EventLogWriter(context).also { instance = it }
            }
    }
}
