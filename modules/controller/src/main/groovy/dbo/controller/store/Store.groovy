package dbo.controller.store

import dbo.controller.AgentRecord
import dbo.controller.ExperimentRecord
import dbo.controller.RunRecord

/**
 * Durable storage for the controller (§10.2). The controller keeps working
 * state in memory and writes every change through; on startup it reloads
 * agents and unfinished work. Finished history is read back on demand.
 *
 * Experiment definitions and runs are separate records, so one definition can
 * be executed many times and compared over time.
 */
interface Store extends Closeable {
    /**
     * Upserts the given records in one transaction. A run with a result also
     * gets its measurements rewritten.
     */
    void saveAll(Collection<AgentRecord> agents, Collection<ExperimentRecord> experiments, Collection<RunRecord> runs)

    List<AgentRecord> loadAgents()

    /** Experiments not yet finished, with their run ids grouped into rounds. */
    List<ExperimentRecord> loadUnfinishedExperiments()

    /** Runs not yet terminal, plus every run of an unfinished experiment. */
    List<RunRecord> loadUnfinishedRuns()

    RunRecord findRun(String runId)

    ExperimentRecord findExperiment(String experimentId)

    List<RunRecord> runsOfExperiment(String experimentId)

    /** Newest first. Filters may be null. */
    List<RunRecord> listRuns(String agentId, String benchmark, String experimentId, int limit)

    /** Newest first. */
    List<ExperimentRecord> listExperiments(int limit)

    /** experiment id -> [total:, completed:, failed:] (failed = any other terminal state). */
    Map<String, Map<String, Integer>> runCounts(Collection<String> experimentIds)

    /**
     * One metric's values across completed runs, newest first: the raw
     * material for "how did this change over time" (§11, §20).
     */
    List<Map<String, Object>> metricHistory(String agentId, String benchmark, String metric, int limit)

    /** Completed runs of a benchmark on the given agents, with results, newest first. */
    List<RunRecord> completedRuns(String benchmark, Collection<String> agentIds, int limit)

    /** Names of metrics recorded for a benchmark (optionally one agent's runs). */
    List<String> metricNames(String benchmark, String agentId)
}
