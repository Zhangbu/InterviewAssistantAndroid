package com.interviewassistant.android

/**
 * Guards every actual model request attempt (initial send and each scheduled retry) against the
 * current local-knowledge authorization and live-session state. Returning null from
 * [prepareAttempt] aborts the attempt without enqueueing any network request.
 *
 * The gate shares the controller's authorization lock (when present) so validation, request
 * construction and the actual `newCall`/`enqueue` send boundary are mutually exclusive with
 * library revocation/unselection/disable/delete.
 */
internal class AnswerAttemptAuthorizationGate(
    private val controller: LocalKnowledgeController?,
    private val initialInjection: KnowledgeAnswerInjection,
    private val initialPrompt: String,
    private val isSessionValid: () -> Boolean,
    private val buildPrompt: (localKnowledgeContext: String) -> String,
    private val onInjectionChanged: (KnowledgeAnswerInjection) -> Unit,
) {
    private val lock: Any = controller?.authorizationLock ?: Any()
    private var injection: KnowledgeAnswerInjection = initialInjection
    private var latestPrompt: String = initialPrompt
    private var attemptCount: Int = 0

    /** Lock held continuously from attempt validation through `newCall`/`enqueue`. */
    internal val sendLock: Any get() = lock

    /**
     * Deterministic test hook invoked after the first authorization validation/prompt build and
     * before the final send-boundary revalidation. Production code leaves this null.
     */
    internal var postValidationPreEnqueueHookForTest: ((attemptIndex: Int) -> Unit)? = null

    fun prepareAttempt(attemptIndex: Int): String? = synchronized(lock) {
        if (!isSessionValid()) {
            latestPrompt = ""
            return null
        }
        refreshInjectionAndPromptLocked()
        val hook = postValidationPreEnqueueHookForTest
        if (hook != null) {
            hook(attemptIndex)
            // A revocation may have happened in the interleaving window between validation and
            // request build/enqueue (or inside the deterministic hook). Revalidate and rebuild
            // the prompt under the same lock before the caller creates/enqueues the request.
            refreshInjectionAndPromptLocked()
        }
        attemptCount += 1
        latestPrompt
    }

    private fun refreshInjectionAndPromptLocked(): String {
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
        if (changed) onInjectionChanged(next)
        return latestPrompt
    }

    fun currentInjection(): KnowledgeAnswerInjection = synchronized(lock) { injection }

    fun currentPrompt(): String = synchronized(lock) { latestPrompt }

    fun preparedAttemptCount(): Int = synchronized(lock) { attemptCount }
}
