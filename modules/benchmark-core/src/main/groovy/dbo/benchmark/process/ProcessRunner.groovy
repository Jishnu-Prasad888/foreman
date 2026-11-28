package dbo.benchmark.process

import java.time.Duration
import java.util.function.BooleanSupplier

/**
 * Executes tools with an explicit argument vector, never through a shell
 * (§13.2). Swappable so adapters can be tested without the real tool.
 */
interface ProcessRunner {
    /**
     * Runs to completion, or kills the process tree once {@code timeout} passes
     * or {@code cancelled} turns true (checked about every 100 ms).
     */
    ProcessOutcome run(List<String> command, Duration timeout, BooleanSupplier cancelled)

    /** Absolute path of an executable on PATH, or null. */
    String which(String executable)
}
