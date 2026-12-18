package com.interviewassistant.android

import okhttp3.Call

/**
 * Authorization boundary for every `BILINGUAL_TRANSLATION` request (streamed answer paragraphs and
 * translation-only retries). The turn's rendered provenance must still be authorized at the actual
 * send boundary, and the check plus the synchronous requester (`newCall`/`enqueue`) run under the
 * controller's authorization lock so revocation cannot interleave between them.
 */
internal class TranslationAuthorizationGate(
    private val controller: LocalKnowledgeController?,
    private val provenanceProvider: () -> AnswerPromptProvenance,
) {
    private val lock: Any = controller?.authorizationLock ?: Any()

    /** Lock held continuously from provenance validation through `newCall`/`enqueue`. */
    internal val sendLock: Any get() = lock

    fun isAuthorizedNow(): Boolean = synchronized(lock) {
        LocalKnowledgeHistoryGuard.isProvenanceAuthorized(provenanceProvider(), controller)
    }

    /**
     * Returns null without invoking [send] when [recheck] fails or any provenance source/library
     * is no longer authorized. [send] runs while the authorization lock is held.
     */
    fun sendIfAuthorized(
        recheck: () -> Boolean = { true },
        send: () -> Call?,
    ): Call? = synchronized(lock) {
        if (!recheck()) return null
        if (!LocalKnowledgeHistoryGuard.isProvenanceAuthorized(provenanceProvider(), controller)) return null
        send()
    }
}
