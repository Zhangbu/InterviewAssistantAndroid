package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackLevelTest {
    @Test
    fun distinguishesSilenceFromCapturedSpeech() {
        assertEquals(0, peakPercent(shortArrayOf(0, 0), 2))
        assertEquals(1, peakPercent(shortArrayOf(1), 1))
        assertEquals(50, peakPercent(shortArrayOf(0, 16384), 2))
        assertEquals(100, peakPercent(shortArrayOf(Short.MIN_VALUE), 1))
    }

    @Test
    fun onlyMeasuresTheSamplesReturnedByTheRecorder() {
        assertEquals(0, peakPercent(shortArrayOf(0, Short.MAX_VALUE), 1))
        assertEquals(0, peakPercent(shortArrayOf(Short.MAX_VALUE), 0))
    }
}
