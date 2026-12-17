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
    initialRendered: RenderedAnswerPrompt,
    private val isSessionValid: () -> Boolean,
    private val renderPrompt: (KnowledgeAnswerInjection) -> RenderedAnswerPrompt,
    private val onInjectionChanged: (KnowledgeAnswerInjection) -> Unit,
) {
    /**
     * Backwards-compatible entry point for callers/tests that only care about prompt text and
     * injection sources. Provenance then contains the actually rendered direct injection sources.
     */
    constructor(
        controller: LocalKnowledgeController?,
        initialInjection: KnowledgeAnswerInjection,
        initialPrompt: String,
        isSessionValid: () -> Boolean,
        buildPrompt: (localKnowledgeContext: String) -> String,
        onInjectionChanged: (KnowledgeAnswerInjection) -> Unit,
    ) : this(
        controller = controller,
        initialInjection = initialInjection,
        initialRendered = RenderedAnswerPrompt(
            prompt = initialPrompt,
            provenance = AnswerPromptProvenance(localKnowledgeSources = initialInjection.sources),
        ),
        isSessionValid = isSessionValid,
        renderPrompt = { next ->
            RenderedAnswerPrompt(
                prompt = buildPrompt(next.context),
                provenance = AnswerPromptProvenance(localKnowledgeSources = next.sources),
            )
        },
        onInjectionChanged = onInjectionChanged,
    )

    private val lock: Any = controller?.authorizationLock ?: Any()
    private var injection: KnowledgeAnswerInjection = initialInjection
    private var latestPrompt: String = initialRendered.prompt
    private var latestProvenance: AnswerPromptProvenance = initialRendered.provenance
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
            latestProvenance = AnswerPromptProvenance.EMPTY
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
        // Prompt text and its provenance are produced together under the authorization lock from
        // the exact injected context and authorized history window that is rendered into the
        // request body.
        val rendered = renderPrompt(next)
        latestPrompt = rendered.prompt
        latestProvenance = rendered.provenance
        if (changed) onInjectionChanged(next)
        return latestPrompt
    }

    fun currentInjection(): KnowledgeAnswerInjection = synchronized(lock) { injection }

    fun currentPrompt(): String = synchronized(lock) { latestPrompt }

    fun currentProvenance(): AnswerPromptProvenance = synchronized(lock) { latestProvenance }

    fun preparedAttemptCount(): Int = synchronized(lock) { attemptCount }
}
