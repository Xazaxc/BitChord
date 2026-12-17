package com.music.bitchord.data

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Captures uncaught exceptions to app storage so remote device crashes can be
 * inspected and copied on the next launch without needing ADB.
 */
object CrashLogStore {

    private const val FILE_NAME = "last_crash.txt"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                var root: Throwable = throwable
                while (root.cause != null && root.cause !== root) {
                    root = root.cause!!
                }
                val sw = StringWriter()
                PrintWriter(sw).use { pw ->
                    pw.println("ROOT CAUSE (${thread.name}):")
                    root.printStackTrace(pw)
                    if (root !== throwable) {
                        pw.println("\n--- OUTER EXCEPTION ---")
                        throwable.printStackTrace(pw)
                    }
                }
                val text = sw.toString()
                File(appContext.filesDir, FILE_NAME).writeText(text)
                appContext.getExternalFilesDir(null)?.let { ext ->
                    File(ext, FILE_NAME).writeText(text)
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun consumeLastCrash(context: Context): String? {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.exists()) return null
        val text = runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() }
        runCatching { file.delete() }
        return text
    }
}
