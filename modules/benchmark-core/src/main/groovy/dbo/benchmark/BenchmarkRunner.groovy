package dbo.benchmark

import dbo.common.BenchmarkResult
import dbo.common.Ids
import dbo.common.RunStatus
import dbo.metrics.MetricsSampler
import dbo.metrics.SystemInfoCollector
import dbo.metrics.SystemProbe

import java.time.Instant

/**
 * Runs one benchmark and produces a normalized {@link BenchmarkResult}.
 *
 * Validation errors are thrown (nothing ran). Anything that goes wrong after
 * the workload starts is captured in the result instead, so a failed run is
 * still recorded with its environment and partial output.
 */
class BenchmarkRunner {
    final SystemInfoCollector systemInfo
    /** Sampling interval in ms, or null to disable sampling. */
    final Long sampleIntervalMs
    final Closure<MetricsSampler> samplerFactory

    BenchmarkRunner(SystemInfoCollector systemInfo = new SystemInfoCollector(),
                    Long sampleIntervalMs = 500,
                    Closure<MetricsSampler> samplerFactory = { long ms -> new MetricsSampler(new SystemProbe(), ms) }) {
        this.systemInfo = systemInfo
        this.sampleIntervalMs = sampleIntervalMs
        this.samplerFactory = samplerFactory
    }

    BenchmarkResult run(Benchmark benchmark, Map<String, Object> configuration, BenchmarkContext context) {
        if (context.cancelled) return notRun(benchmark, configuration, context, RunStatus.CANCELLED, 'cancelled before start')
        Map<String, Object> config = benchmark.validate(configuration ?: [:], context)

        Map<String, Object> environment = systemInfo.collect()
        context.runId = context.runId ?: Ids.newRunId()
        context.agentId = context.agentId ?: environment.hostname

        def result = new BenchmarkResult(
            experimentId: context.experimentId, runId: context.runId, agentId: context.agentId,
            benchmarkType: benchmark.name, tool: benchmark.tool, parameters: config,
            environment: environment)
        if (sampleIntervalMs) environment.sample_interval_ms = sampleIntervalMs

        MetricsSampler sampler = sampleIntervalMs ? samplerFactory.call(sampleIntervalMs) : null
        AdapterOutput out = null
        result.startedAt = Instant.now()
        long t0 = System.nanoTime()
        try {
            sampler?.start()
            out = benchmark.execute(context, config)
        } catch (Exception e) {
            out = new AdapterOutput(status: RunStatus.FAILED, errorMessage: "${e.class.simpleName}: ${e.message}")
        } finally {
            result.samples = sampler ? sampler.stop() : []
            result.durationSeconds = (System.nanoTime() - t0) / 1e9d
            result.finishedAt = Instant.now()
        }

        result.with {
            toolVersion = out.toolVersion
            command = out.command
            exitCode = out.exitCode
            status = out.status
            errorMessage = out.errorMessage
            warnings = out.warnings
            rawOutput = out.rawOutput
            measurements = out.measurements + MetricsSampler.summarize(result.samples)
        }
        result
    }

    /** A result for a run that never started (cancelled, invalid, or unknown benchmark). */
    static BenchmarkResult notRun(Benchmark benchmark, Map<String, Object> configuration, BenchmarkContext context,
                                  RunStatus status, String message) {
        notRun(benchmark?.name, benchmark?.tool, configuration, context, status, message)
    }

    static BenchmarkResult notRun(String type, String tool, Map<String, Object> configuration, BenchmarkContext context,
                                  RunStatus status, String message) {
        Instant now = Instant.now()
        new BenchmarkResult(
            experimentId: context.experimentId, runId: context.runId ?: Ids.newRunId(), agentId: context.agentId,
            benchmarkType: type, tool: tool, parameters: configuration ?: [:],
            startedAt: now, finishedAt: now, durationSeconds: 0d,
            status: status, errorMessage: message)
    }
}
