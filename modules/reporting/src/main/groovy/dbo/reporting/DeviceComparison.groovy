package dbo.reporting

import dbo.common.Json

import java.time.Instant

/**
 * Compares devices across every completed run of a benchmark, not just one
 * experiment (§11.2, §20): "how does the Pi 5 compare with the Pi 4 on
 * 4k random reads, over everything we have measured".
 *
 * Runs are only comparable with the same parameters, so they are grouped by
 * parameter set first (ignoring the controller-filled target_host and
 * target_services); each group is compared like an experiment, with the same
 * per-agent statistics and comparability warnings.
 */
class DeviceComparison {
    static final List<String> IGNORED_PARAMETERS = ['target_host', 'target_services']
    static final int FEW_RUNS = 3

    /**
     * @param runs controller run maps (state COMPLETED, with result), any order
     * @param agentIds agents to compare, in order; the first is the baseline
     */
    static Map<String, Object> build(String benchmark, List<String> agentIds, List<Map> runs) {
        List<Map> relevant = runs.findAll { it.state == 'COMPLETED' && it.result && it.agent_id in agentIds }
        Map<String, List<Map>> groups = relevant.groupBy { canonical(it.parameters as Map) }
        List<Map> out = groups.collect { String key, List<Map> rs ->
            List<String> present = agentIds.findAll { a -> rs.any { it.agent_id == a } }
            Map report = ExperimentReport.build([benchmark: benchmark, targets: present], rs.sort { it.started_at ?: it.created_at })
            List<String> warnings = report.warnings as List<String>
            report.agents.findAll { it.runs_completed < FEW_RUNS }.each {
                warnings << "${it.agent_id}: only ${it.runs_completed} run(s); differences may be noise".toString()
            }
            agentIds.findAll { !(it in present) }.each { warnings << "${it}: no completed runs with these parameters".toString() }
            [parameters  : Json.parse(key),
             agents      : report.agents,
             comparison  : report.comparison,
             runs        : rs.collect { [run_id: it.run_id, agent_id: it.agent_id, experiment_id: it.experiment_id, started_at: it.started_at] },
             warnings    : warnings.unique()]
        }.sort { -it.runs.size() }
        [benchmark   : benchmark,
         agents      : agentIds,
         generated_at: Instant.now().toString(),
         runs_used   : relevant.size(),
         groups      : out]
    }

    /** Parameters as stable JSON (sorted keys), for grouping. */
    static String canonical(Map params) {
        Json.write(sortDeep((params ?: [:]).findAll { k, v -> !(k in IGNORED_PARAMETERS) }), false)
    }

    private static Object sortDeep(Object o) {
        o instanceof Map ? (o as Map).sort { it.key as String }.collectEntries { k, v -> [(k): sortDeep(v)] } :
            o instanceof List ? (o as List).collect { sortDeep(it) } : o
    }
}
