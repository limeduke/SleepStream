package com.limeduke.sleepstream

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.os.bundleOf
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture

class MainActivity : ComponentActivity() {
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var batteryExempt by mutableStateOf(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        setContent {
            SleepApp(
                batteryExempt = batteryExempt,
                onBattery = ::requestBatteryExemption,
                controls = Controls(
                    play = {
                        send(
                            PlaybackService.CMD_PLAY,
                            bundleOf("login" to it.login, "name" to it.name, "avatar" to it.avatar, "title" to it.title),
                        )
                    },
                    toggle = { withController { c -> if (c.playWhenReady) c.pause() else c.play() } },
                    timer = { send(PlaybackService.CMD_TIMER, bundleOf("minutes" to it)) },
                    end = { send(PlaybackService.CMD_END) },
                ),
            )
        }
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
    }

    override fun onResume() {
        super.onResume()
        batteryExempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    }

    override fun onStop() {
        controllerFuture?.let(MediaController::releaseFuture)
        controllerFuture = null
        super.onStop()
    }

    private fun withController(block: (MediaController) -> Unit) {
        val future = controllerFuture ?: return
        future.addListener({ runCatching { future.get() }.getOrNull()?.let { c -> runCatching { block(c) } } }, mainExecutor)
    }

    private fun send(command: String, args: Bundle = Bundle.EMPTY) =
        withController { it.sendCustomCommand(SessionCommand(command, Bundle.EMPTY), args) }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        }.onFailure { note("Couldn't open battery settings: $it") }
    }
}

class Controls(
    val play: (Channel) -> Unit,
    val toggle: () -> Unit,
    val timer: (Int) -> Unit,
    val end: () -> Unit,
)
