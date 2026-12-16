package dev.hyeseong.lifelog.collector.sources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioSourceTest {
    @Test
    fun constants_match_4m_soft_800ms_silence_6m_hard_cap() {
        assertEquals(20 * 60 * 4, AudioSource.SOFT_SPLIT_FRAMES)
        assertEquals(16, AudioSource.SPLIT_SILENCE_FRAMES)
        assertEquals(20 * 60 * 6, AudioSource.HARD_MAX_FRAMES)
    }

    @Test
    fun normal_silence_closes_at_5s() {
        assertFalse(AudioSource.shouldCloseSegment(segmentFrames = 500, quietFrames = 99))
        assertTrue(AudioSource.shouldCloseSegment(segmentFrames = 500, quietFrames = 100))
    }

    @Test
    fun before_4m_short_silence_does_not_split() {
        assertFalse(AudioSource.shouldCloseSegment(segmentFrames = AudioSource.SOFT_SPLIT_FRAMES - 1, quietFrames = 16))
        assertFalse(AudioSource.shouldCloseSegment(segmentFrames = AudioSource.SOFT_SPLIT_FRAMES - 1, quietFrames = 40))
    }

    @Test
    fun after_4m_800ms_silence_splits_cleanly() {
        assertFalse(AudioSource.shouldCloseSegment(segmentFrames = AudioSource.SOFT_SPLIT_FRAMES, quietFrames = 15))
        assertTrue(AudioSource.shouldCloseSegment(segmentFrames = AudioSource.SOFT_SPLIT_FRAMES, quietFrames = 16))
        assertTrue(AudioSource.shouldCloseSegment(segmentFrames = AudioSource.SOFT_SPLIT_FRAMES + 200, quietFrames = 16))
    }

    @Test
    fun hard_cap_at_6m_splits_even_without_silence() {
        assertFalse(AudioSource.shouldCloseSegment(segmentFrames = AudioSource.HARD_MAX_FRAMES - 1, quietFrames = 0))
        assertTrue(AudioSource.shouldCloseSegment(segmentFrames = AudioSource.HARD_MAX_FRAMES, quietFrames = 0))
    }
}
