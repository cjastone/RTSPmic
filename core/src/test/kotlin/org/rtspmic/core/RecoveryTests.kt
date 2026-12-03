package org.rtspmic.core

import org.rtspmic.core.util.Backoff
import org.rtspmic.core.util.ComponentState
import org.rtspmic.core.util.Health
import org.rtspmic.core.util.ServiceState
import org.rtspmic.core.util.ServiceStateMachine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackoffTests {
    @Test fun growsExponentiallyThenCapsThenGoesSlow() {
        val b = Backoff(baseMs = 1000, maxDelayMs = 8000, maxFastAttempts = 5, slowDelayMs = 300_000)
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 8000L, 300_000L, 300_000L), (1..7).map { b.nextDelayMs() })
        assertTrue(b.exhaustedFast)
        b.reset()
        assertEquals(1000L, b.nextDelayMs())
    }

    @Test fun canGiveUpWhenSlowRetryDisabled() {
        val b = Backoff(baseMs = 10, maxFastAttempts = 2, slowDelayMs = 0)
        b.nextDelayMs(); b.nextDelayMs()
        assertNull(b.nextDelayMs())
    }

    @Test fun neverOverflowsWithLargeAttemptCounts() {
        val b = Backoff(baseMs = 1000, maxDelayMs = 60_000, maxFastAttempts = 1000, slowDelayMs = 0)
        repeat(500) { assertTrue(b.nextDelayMs()!! in 1000L..60_000L) }
    }
}

class ServiceStateTests {
    private val ok = Health(
        wanted = true, permissionGranted = true, capture = ComponentState.RUNNING, captureProducing = true,
        rtsp = ComponentState.RUNNING, http = ComponentState.RUNNING, networkUp = true
    )

    @Test fun streamingOnlyWhenEverythingWorks() = assertEquals(ServiceState.STREAMING, ServiceStateMachine.overall(ok))
    @Test fun notWantedIsStopped() = assertEquals(ServiceState.STOPPED, ServiceStateMachine.overall(ok.copy(wanted = false)))
    @Test fun missingPermissionIsError() = assertEquals(ServiceState.ERROR, ServiceStateMachine.overall(ok.copy(permissionGranted = false)))
    @Test fun rtspDisabledStillStreaming() = assertEquals(ServiceState.STREAMING, ServiceStateMachine.overall(ok.copy(rtsp = ComponentState.DISABLED)))

    @Test fun captureRunningButSilentIsNotStreaming() =
        assertEquals(ServiceState.RECOVERING, ServiceStateMachine.overall(ok.copy(captureProducing = false)))

    @Test fun networkLossIsRecoveringNotStreaming() =
        assertEquals(ServiceState.RECOVERING, ServiceStateMachine.overall(ok.copy(networkUp = false)))

    @Test fun anyComponentRecovering() {
        assertEquals(ServiceState.RECOVERING, ServiceStateMachine.overall(ok.copy(http = ComponentState.RECOVERING)))
        assertEquals(ServiceState.RECOVERING, ServiceStateMachine.overall(ok.copy(capture = ComponentState.RECOVERING)))
    }

    @Test fun brokenEncoderIsNotStreaming() =
        assertEquals(ServiceState.RECOVERING, ServiceStateMachine.overall(ok.copy(encoder = ComponentState.RECOVERING)))

    @Test fun failedComponentIsError() = assertEquals(ServiceState.ERROR, ServiceStateMachine.overall(ok.copy(rtsp = ComponentState.FAILED)))
    @Test fun startupIsStarting() = assertEquals(ServiceState.STARTING, ServiceStateMachine.overall(ok.copy(capture = ComponentState.STARTING)))
}
