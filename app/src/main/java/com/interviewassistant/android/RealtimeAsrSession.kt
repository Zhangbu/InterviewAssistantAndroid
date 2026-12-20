package com.interviewassistant.android

/** Minimal lifecycle contract shared by realtime WebSocket ASR sessions. */
internal interface RealtimeAsrSession {
    fun sendAudio(samples: ShortArray, count: Int)
    fun stop()
}
