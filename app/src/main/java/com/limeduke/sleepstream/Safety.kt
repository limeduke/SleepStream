package com.limeduke.sleepstream

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.Executors

/** Own log on the phone, since the system log gets overwritten during the night. Never contains the session. */
object Diary {
    private const val MAX_BYTES = 300_000L
    private val writer = Executors.newSingleThreadExecutor()
    private var file: File? = null

    fun init(context: Context) {
        file = context.getExternalFilesDir(null)?.let { File(it, "log.txt") }
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { append("CRASH " + Log.getStackTraceString(error)) }
            system?.uncaughtException(thread, error)
        }
    }

    fun write(line: String) {
        runCatching { writer.execute { runCatching { append(line) } } }
    }

    @Synchronized
    private fun append(line: String) {
        val f = file ?: return
        if (f.length() > MAX_BYTES) f.renameTo(File(f.parentFile, "log-old.txt"))
        f.appendText("${LocalDateTime.now()} $line\n")
    }
}

fun note(message: String) {
    Log.i(TAG, message)
    Diary.write(message)
}

/**
 * Wakes playback if the whole process died and the system didn't restart it.
 * The service keeps pushing the alarm forward while alive, so it only fires once it's gone.
 */
class Watchdog : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (PlaybackService.running || Store.loadResumable() == null) return
        note("Alarm restarting playback")
        arm(context)
        runCatching {
            context.startForegroundService(
                Intent(context, PlaybackService::class.java).setAction(PlaybackService.ACTION_RESUME)
            )
        }.onFailure { note("Restart denied: $it") }
    }

    companion object {
        private const val DELAY_MS = 3 * 60_000L

        fun arm(context: Context) {
            runCatching {
                context.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + DELAY_MS, pending(context),
                )
            }.onFailure { note("Couldn't set alarm: $it") }
        }

        fun cancel(context: Context) {
            runCatching { context.getSystemService(AlarmManager::class.java).cancel(pending(context)) }
        }

        private fun pending(context: Context) = PendingIntent.getBroadcast(
            context, 1, Intent(context, Watchdog::class.java).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
