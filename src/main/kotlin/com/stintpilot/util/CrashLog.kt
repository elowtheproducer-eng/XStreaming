package com.stintpilot.util

import java.io.File
import java.util.Date
import javax.swing.JOptionPane

/**
 * The packaged exe has no console, so startup progress and crashes go to
 * `%USERPROFILE%\StintPilot-startup.log`. Kept out of Downloads and free of other app code
 * so it still works when storage or settings are what failed.
 */
object CrashLog {
    private val file = File(System.getProperty("user.home"), "StintPilot-startup.log")

    /** Starts a fresh log for this launch and records uncaught errors from any thread. */
    fun install() {
        runCatching {
            file.writeText(
                "${Date()} main reached, java ${System.getProperty("java.version")}, " +
                    "${System.getProperty("os.name")} ${System.getProperty("os.version")}\n"
            )
        }
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            note("uncaught on ${thread.name}: ${error.stackTraceToString()}")
        }
    }

    @Synchronized
    fun note(message: String) {
        runCatching { file.appendText("${Date()} $message\n") }
    }

    /** For errors that stop the app: log it and tell the person where to find it. */
    fun fatal(error: Throwable) {
        note("fatal: ${error.stackTraceToString()}")
        runCatching {
            JOptionPane.showMessageDialog(
                null,
                "StintPilot could not start:\n$error\n\nDetails: ${file.absolutePath}",
                "StintPilot",
                JOptionPane.ERROR_MESSAGE
            )
        }
    }
}
