package com.example.musica

import com.example.musica.player.DemoPlayerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoPlayerStateTest {
    @Test
    fun idlePlaybackActionsDoNothing() {
        val idle = DemoPlayerState()
        assertEquals(idle, idle.togglePlayback(90))
        assertEquals(idle, idle.seek(30, 90))
        assertEquals(idle, idle.tick(90))
    }

    @Test
    fun selectingEpisodeResetsPositionAndPreservesVolume() {
        val player = DemoPlayerState("old", false, 45, 0.8f).selectEpisode("new")
        assertEquals("new", player.episodeId)
        assertTrue(player.isPlaying)
        assertEquals(0, player.positionSeconds)
        assertEquals(0.8f, player.volume)
    }

    @Test
    fun seekStaysWithinEpisode() {
        val player = DemoPlayerState().selectEpisode("episode")
        assertEquals(0, player.seek(-30, 60).positionSeconds)
        assertEquals(30, player.seek(30, 60).positionSeconds)
        assertEquals(60, player.seek(90, 60).positionSeconds)
    }

    @Test
    fun playbackStopsAtEndAndCanRestart() {
        val player = DemoPlayerState().selectEpisode("episode").seek(29, 30)
        val ended = player.tick(30)
        assertEquals(30, ended.positionSeconds)
        assertFalse(ended.isPlaying)
        val restarted = ended.togglePlayback(30)
        assertTrue(restarted.isPlaying)
        assertEquals(0, restarted.positionSeconds)
        assertFalse(restarted.togglePlayback(30).isPlaying)
    }

    @Test
    fun volumeIsClamped() {
        assertEquals(0f, DemoPlayerState().setVolume(-0.2f).volume)
        assertEquals(0.7f, DemoPlayerState().setVolume(0.7f).volume)
        assertEquals(1f, DemoPlayerState().setVolume(1.2f).volume)
    }

    @Test
    fun unknownDurationAllowsSeekingAndSimulatedPlayback() {
        val player = DemoPlayerState().selectEpisode("episode").seek(30, null).tick(null)
        assertEquals(31, player.positionSeconds)
        assertTrue(player.isPlaying)
        assertEquals(0, player.seek(-90, null).positionSeconds)
        assertFalse(player.togglePlayback(null).isPlaying)
    }
}
