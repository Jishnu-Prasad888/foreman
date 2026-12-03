package dbo.benchmark

/**
 * A validated run whose environment has been captured, ready to start. Splitting
 * preparation from execution keeps validation, tool-version probes and the
 * environment snapshot out of the timed section, and lets an agent prepare
 * early, then start at a coordinated instant.
 */
class PreparedRun {
    Benchmark benchmark
    BenchmarkContext context
    Map<String, Object> config
    Map<String, Object> environment
    String toolVersion
    /** Created and warmed up during preparation so the timed start pays no class-loading or thread start-up cost. */
    dbo.metrics.MetricsSampler sampler
}
