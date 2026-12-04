package io.github.muntashirakon.adb.android;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/** Resolve requests for one discovery run, guarded by its owner's lifecycle lock. */
final class NsdResolveQueue<T> {
    private static final int MAX_SERVICES = 32;
    private static final int MAX_RETRIES = 2;

    enum Completion { IGNORED, ADVANCE, BACKOFF }

    static final class Attempt<T> {
        final T service;
        private final int retries;

        Attempt(T service, int retries) {
            this.service = service;
            this.retries = retries;
        }
    }

    private final Set<String> seen = new HashSet<>();
    private final ArrayDeque<Attempt<T>> pending = new ArrayDeque<>();
    private Attempt<T> active;
    private boolean backingOff;
    private boolean stopped;

    boolean offer(String key, T service) {
        if (stopped || seen.size() >= MAX_SERVICES || !seen.add(key)) return false;
        pending.addLast(new Attempt<>(service, 0));
        return true;
    }

    Attempt<T> next() {
        if (stopped || backingOff || active != null) return null;
        active = pending.pollFirst();
        return active;
    }

    Completion complete(Attempt<T> attempt, boolean alreadyActive) {
        if (active == null || active != attempt) return Completion.IGNORED;
        active = null;
        if (alreadyActive && attempt.retries < MAX_RETRIES) {
            pending.addFirst(new Attempt<>(attempt.service, attempt.retries + 1));
            backingOff = true;
            return Completion.BACKOFF;
        }
        return Completion.ADVANCE;
    }

    void resume() {
        backingOff = false;
    }

    void stop() {
        stopped = true;
        backingOff = false;
        active = null;
        pending.clear();
        seen.clear();
    }
}
