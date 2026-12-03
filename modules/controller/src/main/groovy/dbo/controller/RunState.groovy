package dbo.controller

/**
 * Controller-side lifecycle of one run on one agent.
 *
 * PENDING (part of an experiment round not yet released) -> QUEUED ->
 * ASSIGNED (handed out in a heartbeat) -> [READY (synchronized runs: prepared,
 * waiting for a start time)] -> RUNNING -> terminal.
 */
enum RunState {
    PENDING, QUEUED, ASSIGNED, READY, RUNNING,
    COMPLETED, FAILED, TIMED_OUT, CANCELLED

    boolean isTerminal() { this in [COMPLETED, FAILED, TIMED_OUT, CANCELLED] }

    /** Handed to an agent, which may be working on it. */
    boolean isWithAgent() { this in [ASSIGNED, READY, RUNNING] }
}
