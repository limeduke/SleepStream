package com.limeduke.sleepstream

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * What the system sees of the player. While reconnecting it shows "buffering" instead of "error",
 * otherwise the service would lose its foreground status during a network outage and could be killed.
 */
@OptIn(UnstableApi::class)
class SleepPlayer(player: Player, private val service: PlaybackService) : ForwardingSimpleBasePlayer(player) {

    fun refresh() = invalidateState()

    override fun getState(): State {
        val state = super.getState()
        val builder = state.buildUpon().setAvailableCommands(
            state.availableCommands.buildUpon().removeAll(
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
            ).build()
        )
        val down = state.playbackState == Player.STATE_IDLE || state.playbackState == Player.STATE_ENDED
        if (service.wanted && down && !state.timeline.isEmpty) {
            builder.setPlayerError(null).setPlaybackState(Player.STATE_BUFFERING)
        }
        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) service.resume() else service.pause()
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleStop(): ListenableFuture<*> {
        service.end()
        return Futures.immediateVoidFuture()
    }
}
