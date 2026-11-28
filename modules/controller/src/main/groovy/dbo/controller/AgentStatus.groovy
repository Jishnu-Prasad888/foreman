package dbo.controller

/**
 * Derived from heartbeat age. A missing heartbeat does not prove the machine is
 * down, so there is an intermediate STALE state before OFFLINE (§9.3).
 */
enum AgentStatus {
    /** Heartbeat within 3 intervals. */
    ONLINE,
    /** Missed several heartbeats: probably a network blip or a heavily loaded machine. */
    STALE,
    /** No heartbeat for 12 intervals. */
    OFFLINE
}
