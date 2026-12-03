package dbo.controller

enum ExperimentState {
    QUEUED, RUNNING,
    /** Every run completed. */
    COMPLETED,
    /** Finished, but some runs did not complete. */
    PARTIAL,
    /** Finished with no completed run. */
    FAILED,
    CANCELLED

    boolean isTerminal() { this in [COMPLETED, PARTIAL, FAILED, CANCELLED] }
}
