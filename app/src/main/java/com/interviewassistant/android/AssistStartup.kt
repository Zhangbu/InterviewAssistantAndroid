package com.interviewassistant.android

/** Tracks one asynchronous transcription start and ignores callbacks from cancelled attempts. */
internal class AssistStartup {
    private var generation = 0L
    private var pending = false

    val isPending: Boolean get() = pending

    fun begin(): Long? {
        if (pending) return null
        pending = true
        return ++generation
    }

    fun finishOnFirstPcm(token: Long, capture: CaptureState, source: String): Boolean =
        capture.hasFramesFrom(source) && finish(token)

    fun finish(token: Long): Boolean {
        if (!pending || token != generation) return false
        pending = false
        return true
    }

    fun cancel() {
        generation++
        pending = false
    }
}
