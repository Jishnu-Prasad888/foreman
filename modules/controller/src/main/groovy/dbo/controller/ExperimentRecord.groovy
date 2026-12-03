package dbo.controller

import java.time.Instant

/**
 * One experiment definition and the progress of its execution. The definition
 * is kept verbatim (§11.4); its runs are separate records, one per agent per
 * repetition, grouped into rounds that execute one after another.
 */
class ExperimentRecord {
    static final List<String> MODES = ['sequential', 'parallel', 'synchronized']

    String experimentId
    String name
    String description
    String benchmark
    Map<String, Object> parameters = [:]
    List<String> targets = []
    /** sequential: one run at a time; parallel: one round per repetition; synchronized: parallel with a coordinated start. */
    String mode
    int repetitions
    int cooldownSeconds
    Long sampleIntervalMs
    int prepareTimeoutSeconds
    /** The request as submitted, for reproducibility. */
    Map<String, Object> definition = [:]

    ExperimentState state = ExperimentState.QUEUED
    Instant createdAt
    Instant startedAt
    Instant finishedAt

    /** Run ids per round, in execution order. */
    List<List<String>> rounds = []
    int currentRound = -1
    Instant roundReleasedAt
    Instant nextRoundNotBefore
    boolean roundStartScheduled

    Map<String, Object> toMap() {
        [experiment_id          : experimentId,
         name                   : name,
         description            : description,
         benchmark              : benchmark,
         parameters             : parameters,
         targets                : targets,
         mode                   : mode,
         repetitions            : repetitions,
         cooldown_seconds       : cooldownSeconds,
         sample_interval_ms     : sampleIntervalMs,
         prepare_timeout_seconds: prepareTimeoutSeconds,
         state                  : state.name(),
         created_at             : createdAt?.toString(),
         started_at             : startedAt?.toString(),
         finished_at            : finishedAt?.toString(),
         rounds_total           : rounds.size(),
         current_round          : currentRound,
         definition             : definition]
    }
}
