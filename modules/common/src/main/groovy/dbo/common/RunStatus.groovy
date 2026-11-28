package dbo.common

/** Terminal status of a single benchmark run. */
enum RunStatus {
    COMPLETED,
    FAILED,
    TIMED_OUT,
    CANCELLED
}
