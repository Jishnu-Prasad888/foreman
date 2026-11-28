package dbo.controller

import java.time.Instant

class RunRecord {
    String runId
    String experimentId
    String agentId
    String benchmark
    Map<String, Object> parameters = [:]
    /** Metrics sampling interval for the agent, null to disable. */
    Long sampleIntervalMs

    RunState state = RunState.QUEUED
    boolean cancelRequested
    String errorMessage

    Instant createdAt
    Instant assignedAt
    Instant startedAt
    Instant finishedAt

    /** The agent's BenchmarkResult JSON, as received. */
    Map<String, Object> result

    Map<String, Object> assignment() {
        [run_id: runId, experiment_id: experimentId, benchmark: benchmark,
         parameters: parameters, sample_interval_ms: sampleIntervalMs]
    }

    Map<String, Object> toMap(boolean includeResult = false) {
        Map<String, Object> m = [
            run_id          : runId,
            experiment_id   : experimentId,
            agent_id        : agentId,
            benchmark       : benchmark,
            parameters      : parameters,
            state           : state.name(),
            cancel_requested: cancelRequested,
            error_message   : errorMessage,
            created_at      : createdAt?.toString(),
            assigned_at     : assignedAt?.toString(),
            started_at      : startedAt?.toString(),
            finished_at     : finishedAt?.toString(),
        ]
        if (includeResult) m.result = result
        m
    }
}
