package com.oxvenzz.upscaleroffs

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Remembers what the app was doing and how it ended, so a restart can be explained
 * (a crash, or Android closing the app because memory ran out).
 */
object CrashLog {
    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun install(context: Context) {
        val dir = context.applicationContext.filesDir
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val text = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                File(dir, "last_crash.txt").writeText("Thread: ${thread.name}\n" + text.take(2500))
            } catch (_: Throwable) {}
            previous?.uncaughtException(thread, error)
        }
    }

    /** What the app is doing right now ("" when idle). Written at once, so it survives a sudden kill. */
    fun stage(context: Context, text: String) {
        prefs(context).edit().putString("stage", text).commit()
    }

    /** Call just before the Kill button ends the process, so that is not reported as a problem. */
    fun userKill(context: Context) {
        prefs(context).edit().putBoolean("userKill", true).commit()
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Android ran out of memory and closed the app"
        ApplicationExitInfo.REASON_SIGNALED -> "Android stopped the app (usually because memory ran out)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "a crash in native code (C++)"
        ApplicationExitInfo.REASON_CRASH -> "a crash"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android stopped the app for using too many resources"
        ApplicationExitInfo.REASON_ANR -> "the app stopped responding"
        else -> ""
    }

    /** A description of how the app last ended when that was a problem, otherwise null. Returned once per ending. */
    fun lastProblem(context: Context): String? {
        val prefs = prefs(context)
        val stage = prefs.getString("stage", "") ?: ""
        val doing = if (stage.isNotEmpty()) "It was busy with: $stage.\n\n" else ""
        val crash = File(context.filesDir, "last_crash.txt")
        if (crash.exists()) {
            val details = try { crash.readText() } catch (_: Throwable) { "" }
            crash.delete()
            prefs.edit().putString("stage", "").apply()
            return "The app crashed. ${doing}$details".trim()
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val info = manager.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
                if (info != null && info.timestamp > prefs.getLong("exitSeen", 0L)) {
                    val byUser = prefs.getBoolean("userKill", false)
                    prefs.edit().putLong("exitSeen", info.timestamp).putBoolean("userKill", false).apply()
                    val name = reasonName(info.reason)
                    val inUse = info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
                    if (!byUser && name.isNotEmpty() && (inUse || stage.isNotEmpty())) {
                        prefs.edit().putString("stage", "").apply()
                        val extra = info.description?.takeIf { it.isNotBlank() }?.let { "\nDetails: $it" } ?: ""
                        return "The app was closed: $name.\n${doing}Code ${info.reason}, status ${info.status}.$extra".trim()
                    }
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    /** Shows the explanation, if there is one. Call from onCreate of the screens. */
    fun showLast(activity: Activity) {
        val text = lastProblem(activity) ?: return
        AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Oxmo closed last time")
            .setMessage(text + "\n\nIf you tell the developer this text, the cause can be fixed.")
            .setPositiveButton("Close", null)
            .show()
    }
}
