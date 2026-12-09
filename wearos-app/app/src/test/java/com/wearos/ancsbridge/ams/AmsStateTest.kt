package com.wearos.ancsbridge.ams

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class AmsStateTest {

    @Test
    fun `track attributes are stored`() {
        val state = AmsState()
            .withEntityUpdate(AmsConstants.ENTITY_TRACK, AmsConstants.TRACK_ATTR_TITLE, "Song", 0)
            .withEntityUpdate(AmsConstants.ENTITY_TRACK, AmsConstants.TRACK_ATTR_ARTIST, "Artist", 0)
            .withEntityUpdate(AmsConstants.ENTITY_TRACK, AmsConstants.TRACK_ATTR_ALBUM, "Album", 0)
            .withEntityUpdate(AmsConstants.ENTITY_TRACK, AmsConstants.TRACK_ATTR_DURATION, "134.021", 0)

        assertEquals("Song", state.title)
        assertEquals("Artist", state.artist)
        assertEquals("Album", state.album)
        assertEquals(134.021f, state.durationSec, 0.001f)
    }

    @Test
    fun `playback info is parsed and stamped with its arrival time`() {
        val state = AmsState().withEntityUpdate(
            AmsConstants.ENTITY_PLAYER, AmsConstants.PLAYER_ATTR_PLAYBACK_INFO, "1,1.0,118.020", now = 5_000
        )

        assertTrue(state.isPlaying)
        assertEquals(1.0f, state.playbackRate, 0f)
        assertEquals(118.020f, state.elapsedSec, 0.001f)
        assertEquals(5_000L, state.elapsedAt)
    }

    @Test
    fun `playback info with empty fields means paused at zero`() {
        // What an iPhone reports when no track is loaded
        val state = AmsState(playbackState = AmsConstants.PLAYBACK_PLAYING, playbackRate = 1f, elapsedSec = 9f)
            .withEntityUpdate(AmsConstants.ENTITY_PLAYER, AmsConstants.PLAYER_ATTR_PLAYBACK_INFO, "0,,", 0)

        assertFalse(state.isPlaying)
        assertEquals(0f, state.playbackRate, 0f)
        assertEquals(0f, state.elapsedSec, 0f)
    }

    @Test
    fun `volume is stored and an unparseable volume keeps the previous one`() {
        val state = AmsState()
            .withEntityUpdate(AmsConstants.ENTITY_PLAYER, AmsConstants.PLAYER_ATTR_VOLUME, "0.5625", 0)
        assertEquals(0.5625f, state.volume, 0f)

        val unchanged = state.withEntityUpdate(AmsConstants.ENTITY_PLAYER, AmsConstants.PLAYER_ATTR_VOLUME, "", 0)
        assertEquals(0.5625f, unchanged.volume, 0f)
    }

    @Test
    fun `unknown entities and attributes are ignored`() {
        val state = AmsState(title = "Song")

        assertEquals(state, state.withEntityUpdate(AmsConstants.ENTITY_QUEUE, 0, "3", 0))
        assertEquals(state, state.withEntityUpdate(AmsConstants.ENTITY_TRACK, 99, "x", 0))
    }

    @Test
    fun `playback commands use the most specific advertised support`() {
        val state = AmsState(supportedCommands = setOf(AmsConstants.CMD_TOGGLE_PLAY_PAUSE, AmsConstants.CMD_PLAY))
        assertEquals(AmsConstants.CMD_PLAY, state.playbackCommand(true))
        assertNull(state.playbackCommand(false))
        assertEquals(AmsConstants.CMD_TOGGLE_PLAY_PAUSE, state.copy(playbackState = AmsConstants.PLAYBACK_PLAYING).playbackCommand(false))
        assertNull(AmsState(supportedCommands = setOf(AmsConstants.CMD_NEXT_TRACK)).playbackCommand(true))
    }

    @Test
    fun `invalid volume and nonfinite playback numbers do not leak into Media3`() {
        val state = AmsState(volume = .5f).withEntityUpdate(AmsConstants.ENTITY_PLAYER, AmsConstants.PLAYER_ATTR_VOLUME, "NaN", 1)
            .withEntityUpdate(AmsConstants.ENTITY_PLAYER, AmsConstants.PLAYER_ATTR_PLAYBACK_INFO, "1,Infinity,-2", 1)
        assertEquals(.5f, state.volume, 0f)
        assertEquals(0f, state.playbackRate, 0f)
        assertEquals(0f, state.elapsedSec, 0f)
    }
}
