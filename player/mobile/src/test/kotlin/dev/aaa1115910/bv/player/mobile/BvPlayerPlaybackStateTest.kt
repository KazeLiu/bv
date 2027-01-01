package dev.aaa1115910.bv.player.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BvPlayerPlaybackStateTest {
    @Test
    fun retriesFromPlayerOrLastDisplayedPositionAfterSourceTimeout() {
        assertEquals(41_000L, vodRetryPosition(41_000L, 40_000L))
        assertEquals(41_000L, vodRetryPosition(0L, 41_000L))
        assertEquals(0L, vodRetryPosition(-1L, -1L))
    }

    @Test
    fun preservesFirstPlayTapWhileInitialCidIsResolved() {
        assertFalse(shouldResetPlaybackStartedState(previousCid = 0L, currentCid = 123L))
    }

    @Test
    fun resetsPlaybackStateWhenSwitchingBetweenResolvedVideos() {
        assertTrue(shouldResetPlaybackStartedState(previousCid = 123L, currentCid = 456L))
        assertFalse(shouldResetPlaybackStartedState(previousCid = 123L, currentCid = 123L))
    }
}
