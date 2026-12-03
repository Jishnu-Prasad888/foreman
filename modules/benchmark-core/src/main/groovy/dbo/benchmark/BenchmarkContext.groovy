package dbo.benchmark

import dbo.benchmark.process.DefaultProcessRunner
import dbo.benchmark.process.ProcessRunner

import java.nio.file.Path
import java.nio.file.Paths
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

    /** Where adapters may write temporary files (tool output, logs). */
    Path scratchDir = Paths.get(System.getProperty('java.io.tmpdir'), 'dbo')
    /**
     * Directories storage benchmarks may write test files into (§6.3). A run's
     * directory must resolve inside one of them; the first is the default.
     */
    List<Path> storageDirs = [Paths.get('/var/tmp/dbo-bench')]
    /** Largest test file a storage benchmark may create. */
    long maxStorageBytes = 8L << 30

    /** Set from another thread to stop the run; adapters pass {@link #cancellation} to their processes. */
    private final AtomicBoolean cancelFlag = new AtomicBoolean(false)

    void cancel() { cancelFlag.set(true) }

    boolean isCancelled() { cancelFlag.get() }

    BooleanSupplier getCancellation() {
        AtomicBoolean flag = cancelFlag
        return { -> flag.get() } as BooleanSupplier
    }
}
