package com.vray.vpn.service

/**
 * F7 throttle for the peer-switch notice.
 *
 * Within one connect session the «همتای سالمی برای سوییچ یافت نشد»
 * notification is surfaced at most ONCE per peer group, no matter how
 * many failover attempts, rounds or nodes of that group recur — F1
 * deliberately lets a no-candidate round happen again within the same
 * session, which is exactly why this throttle exists.
 *
 * Pure Kotlin with no Android dependencies, so the rule is unit
 * testable on the JVM. The service re-arms it at the existing
 * `halfDeadTracker.resetSession()` hook (startSmartTunnelWorkflow),
 * i.e. every new connect session starts with an empty set.
 */
internal class PeerFailoverNoticeThrottle {

    private val notifiedGroupIds = mutableSetOf<String>()

    /**
     * Returns true exactly once per [groupId] per session: the caller
     * posts the notice on the first call and stays silent on every
     * later call for the same group until [reset].
     */
    fun shouldNotify(groupId: String): Boolean = synchronized(this) {
        notifiedGroupIds.add(groupId)
    }

    /** Re-arm for a new connect session. */
    fun reset() {
        synchronized(this) { notifiedGroupIds.clear() }
    }
}
