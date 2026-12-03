package dbo.common

import groovy.transform.ToString

import java.time.Instant

/**
 * Tool-independent result of one benchmark run on one machine.
 *
 * Wall-clock timestamps ({@link #startedAt}, {@link #finishedAt}) are for
 * correlating runs across machines; {@link #durationSeconds} comes from the
 * local monotonic clock and is the one to use for elapsed time.
 */
@ToString(includeNames = true, excludes = ['rawOutput', 'samples'])
class BenchmarkResult {
    static final int SCHEMA_VERSION = 1

    String experimentId
    String runId
    String agentId

    String benchmarkType
    String tool
    String toolVersion
    Map<String, Object> parameters = [:]
    List<String> command = []

    Instant startedAt
    Instant finishedAt
    double durationSeconds
    Integer exitCode

    List<Measurement> measurements = []
    /** Time series collected while the workload ran (one map per sample). */
    List<Map<String, Object>> samples = []
    Map<String, Object> environment = [:]
    /**
     * Coordinated-start bookkeeping for synchronized runs: scheduled start,
     * actual start and their difference, all on the controller's clock, plus
     * the clock-offset estimate used and its uncertainty. Empty otherwise.
     */
    Map<String, Object> synchronization = [:]
    /** Adapter-specific facts that are not measurements (network path, filesystem, ...). */
    Map<String, Object> details = [:]

    RunStatus status
    String errorMessage
    List<String> warnings = []
    /** Unmodified tool output, kept so results can be re-parsed later. */
    String rawOutput

    Measurement measurement(String name) {
        measurements.find { it.name == name }
    }

    Map<String, Object> toMap() {
        [
            schema_version: SCHEMA_VERSION,
            experiment_id : experimentId,
            run_id        : runId,
            agent_id      : agentId,
            benchmark     : [
                type        : benchmarkType,
                tool        : tool,
                tool_version: toolVersion,
                parameters  : parameters,
                command     : command,
            ],
            execution     : [
                started_at      : startedAt?.toString(),
                finished_at     : finishedAt?.toString(),
                duration_seconds: durationSeconds,
                exit_code       : exitCode,
            ],
            measurements  : measurements.collectEntries { [(it.name): it.toMap()] },
            samples       : samples,
            environment   : environment,
            synchronization: synchronization,
            details       : details,
            status        : status?.name(),
            error_message : errorMessage,
            warnings      : warnings,
            raw_output    : rawOutput,
        ]
    }

    static BenchmarkResult fromMap(Map m) {
        Map b = (m.benchmark ?: [:]) as Map
        Map e = (m.execution ?: [:]) as Map
        new BenchmarkResult(
            experimentId: m.experiment_id,
            runId: m.run_id,
            agentId: m.agent_id,
            benchmarkType: b.type,
            tool: b.tool,
            toolVersion: b.tool_version,
            parameters: (b.parameters ?: [:]) as Map,
            command: (b.command ?: []) as List,
            startedAt: e.started_at ? Instant.parse(e.started_at as String) : null,
            finishedAt: e.finished_at ? Instant.parse(e.finished_at as String) : null,
            durationSeconds: (e.duration_seconds ?: 0) as double,
            exitCode: e.exit_code as Integer,
            measurements: ((m.measurements ?: [:]) as Map).collect { k, v -> Measurement.fromMap(k as String, v as Map) },
            samples: (m.samples ?: []) as List,
            environment: (m.environment ?: [:]) as Map,
            synchronization: (m.synchronization ?: [:]) as Map,
            details: (m.details ?: [:]) as Map,
            status: m.status ? RunStatus.valueOf(m.status as String) : null,
            errorMessage: m.error_message,
            warnings: (m.warnings ?: []) as List,
            rawOutput: m.raw_output,
        )
    }
}
