package dbo.benchmark

import dbo.benchmark.process.DefaultProcessRunner
import dbo.benchmark.process.ProcessRunner

import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier

/** Per-run execution environment and safety limits handed to adapters. */
class BenchmarkContext {
    String experimentId = 'adhoc'
    String runId
    String agentId

    ProcessRunner processRunner = new DefaultProcessRunner()

    /** Hard ceiling on requested workload duration (§13.3). */
    int maxDurationSeconds = 3600
    /** Extra time allowed past the requested duration before the process is killed. */
    int timeoutGraceSeconds = 30
    /** Upper bound on worker processes, relative to available cores. */
    int maxWorkersPerCore = 4

    int availableCores = Runtime.runtime.availableProcessors()

    /** Set from another thread to stop the run; adapters pass {@link #cancellation} to their processes. */
    private final AtomicBoolean cancelFlag = new AtomicBoolean(false)

    void cancel() { cancelFlag.set(true) }

    boolean isCancelled() { cancelFlag.get() }

    BooleanSupplier getCancellation() {
        AtomicBoolean flag = cancelFlag
        return { -> flag.get() } as BooleanSupplier
    }
}
