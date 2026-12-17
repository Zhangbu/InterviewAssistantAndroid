package com.interviewassistant.android

/**
 * Guards every actual model request attempt (initial send and each scheduled retry) against the
 * current local-knowledge authorization and live-session state. Returning null from
 * [prepareAttempt] aborts the attempt without enqueueing any network request.
 */
internal class AnswerAttemptAuthorizationGate(
    private val controller: LocalKnowledgeController?,
    private val initialInjection: KnowledgeAnswerInjection,
    private val initialPrompt: String,
    private val isSessionValid: () -> Boolean,
    private val buildPrompt: (localKnowledgeContext: String) -> String,
    private val onInjectionChanged: (KnowledgeAnswerInjection) -> Unit,
) {
    private val lock = Any()
    private var injection: KnowledgeAnswerInjection = initialInjection
    private var latestPrompt: String = initialPrompt
    private var attemptCount: Int = 0

    fun prepareAttempt(attemptIndex: Int): String? = synchronized(lock) {
        if (!isSessionValid()) {
            latestPrompt = ""
            return null
        }
        val next = if (controller != null) {
            KnowledgeAnswerInjectionResolver.beforeSend(controller, injection)
        } else {
            injection
        }
        val changed = next.context != injection.context ||
            next.sources != injection.sources ||
            next.status != injection.status
        injection = next
        latestPrompt = buildPrompt(next.context)
        attemptCount += 1
        if (changed) onInjectionChanged(next)
        latestPrompt
    }

    fun currentInjection(): KnowledgeAnswerInjection = synchronized(lock) { injection }

    fun currentPrompt(): String = synchronized(lock) { latestPrompt }

    fun preparedAttemptCount(): Int = synchronized(lock) { attemptCount }
}
