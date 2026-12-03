package dbo.benchmark

/**
 * Adapter around one benchmark tool. Adapters translate a validated
 * configuration into a process invocation and normalize the tool's output;
 * timing, environment capture and metrics sampling are done by
 * {@link BenchmarkRunner} so every adapter is measured the same way.
 */
interface Benchmark {
    /** Workload category, e.g. "cpu". */
    String getName()

    /** Underlying tool, e.g. "stress-ng". */
    String getTool()

    /**
     * Checks a user-supplied configuration and returns it with defaults applied.
     * @throws BenchmarkValidationException listing every problem found
     */
    Map<String, Object> validate(Map<String, Object> configuration, BenchmarkContext context)

    /** Version of the underlying tool, or null if unknown. Called during preparation, outside the timed section. */
    String detectToolVersion(BenchmarkContext context)

    /** Runs the workload. Called only with a configuration returned by {@link #validate}. */
    AdapterOutput execute(BenchmarkContext context, Map<String, Object> configuration)
}
