package dbo.controller

/**
 * Controller-side lifecycle of one run on one agent.
 * QUEUED -> ASSIGNED (handed out in a heartbeat) -> RUNNING (agent confirmed) -> terminal.
 */
enum RunState {
    QUEUED, ASSIGNED, RUNNING,
    COMPLETED, FAILED, TIMED_OUT, CANCELLED

    boolean isTerminal() { this in [COMPLETED, FAILED, TIMED_OUT, CANCELLED] }
}
