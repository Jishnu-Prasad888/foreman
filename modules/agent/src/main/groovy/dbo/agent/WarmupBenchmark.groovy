package dbo.agent

import dbo.benchmark.AdapterOutput
import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.common.Measurement

/**
 * Does nothing, measurably. The agent runs it once at startup so the JVM has
 * loaded and linked the whole prepare/execute path before the first real,
 * possibly time-coordinated, run.
 */
class WarmupBenchmark implements Benchmark {
    String name = '_warmup'
    String tool = 'none'

    Map<String, Object> validate(Map<String, Object> configuration, BenchmarkContext context) { configuration }

    String detectToolVersion(BenchmarkContext context) { null }

    AdapterOutput execute(BenchmarkContext context, Map<String, Object> configuration) {
        new AdapterOutput(exitCode: 0, measurements: [new Measurement('noop', 0d, '', 'warmup')])
    }
}
