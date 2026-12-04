package com.interviewassistant.android

internal class AnswerRequestGate {
    private var generation = 0L

    fun begin(): Long = ++generation
    fun isCurrent(token: Long): Boolean = token == generation
    fun publishIfCurrent(token: Long, publish: () -> Unit): Boolean {
        if (!isCurrent(token)) return false
        publish()
        return true
    }
    fun invalidate() { generation++ }
}
