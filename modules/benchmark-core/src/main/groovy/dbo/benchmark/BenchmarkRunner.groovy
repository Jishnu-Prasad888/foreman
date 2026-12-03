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
 * {@link #prepare} validates and snapshots the environment; {@link #execute}
 * runs the timed workload. Validation errors are thrown (nothing ran). Anything
 * that goes wrong after the workload starts is captured in the result instead,
 * so a failed run is still recorded with its environment and partial output.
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

    /** Prepare and execute immediately. */
    BenchmarkResult run(Benchmark benchmark, Map<String, Object> configuration, BenchmarkContext context) {
        if (context.cancelled) return notRun(benchmark, configuration, context, RunStatus.CANCELLED, 'cancelled before start')
        execute(prepare(benchmark, configuration, context))
    }

    /** @throws BenchmarkValidationException if the configuration is invalid or the tool is missing */
    PreparedRun prepare(Benchmark benchmark, Map<String, Object> configuration, BenchmarkContext context) {
        Map<String, Object> config = benchmark.validate(configuration ?: [:], context)
        Map<String, Object> environment = systemInfo.collect()
        if (sampleIntervalMs) environment.sample_interval_ms = sampleIntervalMs
        context.runId = context.runId ?: Ids.newRunId()
        context.agentId = context.agentId ?: environment.hostname
        String version = null
        try { version = benchmark.detectToolVersion(context) } catch (Exception ignored) { }
        MetricsSampler sampler = sampleIntervalMs ? samplerFactory.call(sampleIntervalMs) : null
        sampler?.warmUp()
        new PreparedRun(benchmark: benchmark, context: context, config: config,
                        environment: environment, toolVersion: version, sampler: sampler)
    }

    BenchmarkResult execute(PreparedRun p) {
        BenchmarkContext context = p.context
        if (context.cancelled) {
            def r = notRun(p.benchmark, p.config, context, RunStatus.CANCELLED, 'cancelled before start')
            r.environment = p.environment
            return r
        }
        def result = new BenchmarkResult(
            experimentId: context.experimentId, runId: context.runId, agentId: context.agentId,
            benchmarkType: p.benchmark.name, tool: p.benchmark.tool, toolVersion: p.toolVersion,
            parameters: p.config, environment: p.environment)

        MetricsSampler sampler = p.sampler
        AdapterOutput out = null
        sampler?.start()
        result.startedAt = Instant.now()
        long t0 = System.nanoTime()
        try {
            out = p.benchmark.execute(context, p.config)
        } catch (Exception e) {
            out = new AdapterOutput(status: RunStatus.FAILED, errorMessage: "${e.class.simpleName}: ${e.message}")
        } finally {
            result.durationSeconds = (System.nanoTime() - t0) / 1e9d
            result.finishedAt = Instant.now()
            result.samples = sampler ? sampler.stop() : []
        }

        result.with {
            command = out.command
            exitCode = out.exitCode
            status = out.status
            errorMessage = out.errorMessage
            warnings = out.warnings
            rawOutput = out.rawOutput
            details = out.details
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
