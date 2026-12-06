package io.github.muntashirakon.adb.android

import org.junit.Assert.*
import org.junit.Test

class NsdResolveQueueTest {
    @Test fun diagnosticCategoryDistinguishesPairingFromConnectWithoutServiceNames() {
        assertEquals("connect", AdbMdns.serviceKindFor("_adb-tls-connect._tcp"))
        assertEquals("pairing", AdbMdns.serviceKindFor("_adb-tls-pairing._tcp"))
        assertEquals("other", AdbMdns.serviceKindFor("_adb._tcp"))
    }

    @Test fun resolvesDistinctServicesOneAtATimeInOrder() {
        val queue = NsdResolveQueue<String>()
        assertTrue(queue.offer("first", "first advertisement"))
        val first = queue.next()!!
        assertFalse(queue.offer("first", "duplicate advertisement"))
        assertTrue(queue.offer("second", "second advertisement"))
        assertNull(queue.next())
        assertEquals(NsdResolveQueue.Completion.ADVANCE, queue.complete(first, false))
        assertEquals("second advertisement", queue.next()!!.service)
        assertFalse(queue.offer("first", "late duplicate"))
    }

    @Test fun alreadyActiveBacksOffAndEventuallyAdvances() {
        val queue = NsdResolveQueue<String>()
        queue.offer("first", "first")
        queue.offer("second", "second")
        var attempt = queue.next()!!
        repeat(2) {
            assertEquals(NsdResolveQueue.Completion.BACKOFF, queue.complete(attempt, true))
            assertNull(queue.next())
            queue.resume()
            val retry = queue.next()!!
            assertNotSame(attempt, retry)
            assertEquals("first", retry.service)
            assertEquals(NsdResolveQueue.Completion.IGNORED, queue.complete(attempt, false))
            attempt = retry
        }
        assertEquals(NsdResolveQueue.Completion.ADVANCE, queue.complete(attempt, true))
        assertEquals("second", queue.next()!!.service)
    }

    @Test fun cancellationDiscardsQueuedWorkAndLateCallbacks() {
        val queue = NsdResolveQueue<String>()
        queue.offer("first", "first")
        queue.offer("second", "second")
        val attempt = queue.next()!!
        assertEquals(NsdResolveQueue.Completion.BACKOFF, queue.complete(attempt, true))
        queue.stop()
        queue.resume()
        assertNull(queue.next())
        assertFalse(queue.offer("third", "third"))
        assertEquals(NsdResolveQueue.Completion.IGNORED, queue.complete(attempt, false))

        val anotherRun = NsdResolveQueue<String>()
        anotherRun.offer("fourth", "fourth")
        val active = anotherRun.next()!!
        anotherRun.stop()
        assertEquals(NsdResolveQueue.Completion.IGNORED, anotherRun.complete(active, false))
    }

    @Test fun discoveryLimitsDistinctCandidates() {
        val queue = NsdResolveQueue<Int>()
        for (index in 0 until 32) assertTrue(queue.offer(index.toString(), index))
        assertFalse(queue.offer("overflow", 32))
        for (index in 0 until 32) {
            val attempt = queue.next()!!
            assertEquals(index, attempt.service)
            queue.complete(attempt, false)
        }
        assertNull(queue.next())
    }

    @Test fun serviceLostDiscardsInFlightResolveAndAllowsFreshAdvertisement() {
        val queue = NsdResolveQueue<String>()
        assertTrue(queue.offer("local", "old"))
        val old = queue.next()!!
        queue.offer("other", "pending")
        queue.remove("other")
        queue.remove("local")
        assertTrue(queue.offer("local", "fresh"))
        assertNull(queue.next())
        assertEquals(NsdResolveQueue.Completion.DISCARDED, queue.complete(old, true))
        assertEquals("fresh", queue.next()!!.service)
    }

    @Test fun lostQueuedServiceIsNotResolvedAfterActiveAttemptCompletes() {
        val queue = NsdResolveQueue<String>()
        queue.offer("active", "active")
        val active = queue.next()!!
        queue.offer("lost", "lost")
        queue.remove("lost")
        assertEquals(NsdResolveQueue.Completion.ADVANCE, queue.complete(active, false))
        assertNull(queue.next())
    }

}
