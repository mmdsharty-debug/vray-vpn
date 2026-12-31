package com.vray.vpn.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the F7 no-candidate notice throttle: at most one
 * «همتای سالمی برای سوییچ یافت نشد» notification per peer group per
 * connect session, re-armed when a new session starts.
 */
class PeerFailoverNoticeThrottleTest {

    @Test
    fun firstNoCandidateNoticeForGroupIsAllowed() {
        val throttle = PeerFailoverNoticeThrottle()
        assertTrue(throttle.shouldNotify("group-1"))
    }

    @Test
    fun repeatedNoticesForSameGroupAreSuppressed() {
        val throttle = PeerFailoverNoticeThrottle()
        assertTrue(throttle.shouldNotify("group-1"))
        // F1 makes no-candidate rounds recur within a session by
        // design — the throttle must hold across all of them.
        repeat(10) {
            assertFalse(throttle.shouldNotify("group-1"))
        }
    }

    @Test
    fun differentGroupsAreNotifiedIndependently() {
        val throttle = PeerFailoverNoticeThrottle()
        assertTrue(throttle.shouldNotify("group-1"))
        assertTrue(throttle.shouldNotify("group-2"))
        assertFalse(throttle.shouldNotify("group-1"))
        assertTrue(throttle.shouldNotify("group-3"))
    }

    @Test
    fun throttleHoldsAcrossRoundsAndNodesOfSameGroup() {
        val throttle = PeerFailoverNoticeThrottle()
        // Simulates several failover rounds walking the same group
        // (multiple nodes failing, several watchdog/hard/half-dead
        // attempts) inside one session.
        assertTrue(throttle.shouldNotify("group-1"))
        repeat(3) {
            repeat(3) {
                assertFalse(throttle.shouldNotify("group-1"))
            }
        }
    }

    @Test
    fun resetRearmsTheThrottleForANewSession() {
        val throttle = PeerFailoverNoticeThrottle()
        assertTrue(throttle.shouldNotify("group-1"))
        assertFalse(throttle.shouldNotify("group-1"))
        // New connect session (resetSession() hook).
        throttle.reset()
        assertTrue(throttle.shouldNotify("group-1"))
        // Other groups re-arm too.
        throttle.reset()
        assertTrue(throttle.shouldNotify("group-2"))
    }
}
