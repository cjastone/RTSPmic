package org.rtspmic.app

import kotlin.test.Test
import kotlin.test.assertEquals

class RestartLimiterTests {
    private var now = 1_000L
    private val limiter = RestartLimiter(30_000) { now }

    @Test fun firstRequestIsAllowed() = assertEquals(0, limiter.tryAcquire())

    @Test fun secondRequestWithinIntervalIsDeferredByTheRemainingTime() {
        limiter.tryAcquire()
        now += 10_000
        assertEquals(20_000, limiter.tryAcquire())
    }

    @Test fun deniedRequestDoesNotExtendTheInterval() {
        limiter.tryAcquire()
        now += 29_000
        assertEquals(1_000, limiter.tryAcquire())
        now += 1_000
        assertEquals(0, limiter.tryAcquire())
    }

    @Test fun allowedAgainAfterTheInterval() {
        limiter.tryAcquire()
        now += 30_000
        assertEquals(0, limiter.tryAcquire())
        now += 1
        assertEquals(29_999, limiter.tryAcquire())
    }
}
