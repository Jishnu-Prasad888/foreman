package dbo.benchmark.process

import groovy.transform.Immutable

@Immutable
class ProcessOutcome {
    int exitCode
    /** stdout and stderr interleaved, as the tool wrote them. */
    String output
    boolean timedOut
    long elapsedNanos
    /** True if the process was killed because the run was cancelled. */
    boolean cancelled
}
