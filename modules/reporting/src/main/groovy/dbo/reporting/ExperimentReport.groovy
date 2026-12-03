package dbo.reporting

import java.time.Duration
import java.time.Instant

/**
 * Compares the completed runs of one experiment across agents.
 *
 * Input is the controller's view: the experiment map and its runs, each with
 * the agent's result JSON. Output is a plain map (JSON-ready) with per-agent
 * statistics for every measurement, a metric-by-agent comparison, start-time
 * synchronization figures, and comparability warnings: differences in tool
 * version, kernel, CPU governor and so on that could explain a gap (§11.2).
 */
class ExperimentReport {

    /** Per-agent fields whose differences are worth flagging. */
    static final List<String> COMPARABILITY_FIELDS = ['tool_version', 'cpu_governor', 'kernel']

    static Map<String, Object> build(Map experiment, List<Map> runs) {
        List<String> agentOrder = (experiment.targets ?: runs*.agent_id.unique()) as List<String>
        Map<String, List<Map>> byAgent = agentOrder.collectEntries { a -> [(a): runs.findAll { it.agent_id == a }] }
        List<String> warnings = []

        List<Map> agents = agentOrder.collect { String agentId ->
            List<Map> mine = byAgent[agentId]
            List<Map> ok = mine.findAll { it.state == 'COMPLETED' && it.result }
            Map env = (ok ? ok.last().result.environment : mine.find { it.result }?.result?.environment) ?: [:]
            [agent_id      : agentId,
             hardware      : env.hardware_model,
             cpu_model     : env.cpu_model,
             cpu_cores     : env.cpu_cores,
             architecture  : env.architecture,
             kernel        : env.kernel,
             cpu_governor  : env.cpu_governor,
             tool_version  : ok ? ok.last().result.benchmark?.tool_version : null,
             runs_total    : mine.size(),
             runs_completed: ok.size(),
             runs_failed   : mine.count { it.state != 'COMPLETED' },
             failures      : mine.findAll { it.state != 'COMPLETED' }.collect { [run_id: it.run_id, state: it.state, error: it.error_message] },
             metrics       : metricStats(ok)]
        }

        agents.findAll { it.runs_completed == 0 }.each { warnings << "agent ${it.agent_id} has no completed runs".toString() }
        COMPARABILITY_FIELDS.each { String field ->
            def values = agents.findAll { it.runs_completed > 0 }.collect { [it.agent_id, it[field]] }.findAll { it[1] != null }
            if (values*.getAt(1).unique().size() > 1) {
                warnings << "${field} differs across agents: ${values.collect { "${it[0]}=${it[1]}" }.join(', ')}".toString()
            }
        }
        agents.each { a ->
            a.metrics.each { String name, Map m ->
                // Only throughput scores: a near-zero quantity (e.g. system time) has a meaningless percentage spread.
                if (m.stats.n > 1 && m.stats.cv_percent > 5d && (m.unit as String)?.endsWith('/s')) {
                    warnings << "${a.agent_id}: ${name} varies ${String.format('%.1f', m.stats.cv_percent)}% across repetitions".toString()
                }
            }
            def mins = a.metrics.cpu_frequency_mhz_min?.stats
            def avgs = a.metrics.cpu_frequency_mhz_avg?.stats
            if (mins && avgs && mins.min < 0.8d * avgs.mean) {
                warnings << "${a.agent_id}: CPU frequency dropped to ${Math.round(mins.min)} MHz (avg ${Math.round(avgs.mean)}): possible throttling".toString()
            }
        }
        runs.findAll { it.result?.warnings }.each { r ->
            r.result.warnings.each { warnings << "${r.agent_id} ${r.run_id}: ${it}".toString() }
        }

        [experiment     : experiment.findAll { k, v -> k != 'runs' },
         generated_at   : Instant.now().toString(),
         agents         : agents,
         comparison     : comparison(agents),
         synchronization: synchronization(runs),
         runs           : runs.collect { r ->
             [run_id: r.run_id, agent_id: r.agent_id, round: r.round, repetition: r.repetition, state: r.state,
              error: r.error_message, started_at: r.result?.execution?.started_at,
              start_error_ms: r.result?.synchronization?.start_error_ms,
              measurements: ((r.result?.measurements ?: [:]) as Map).collectEntries { k, v -> [(k): [value: v.value, unit: v.unit]] }]
         },
         warnings       : warnings.unique()]
    }

    private static Map<String, Map> metricStats(List<Map> completed) {
        Map<String, List<Double>> values = new LinkedHashMap<>()
        Map<String, String> units = [:]
        completed.each { r ->
            ((r.result.measurements ?: [:]) as Map).each { String name, Map m ->
                values.computeIfAbsent(name) { [] } << (m.value as double)
                units[name] = m.unit
            }
        }
        values.collectEntries { name, vs -> [(name): [unit: units[name], stats: Stats.of(vs).toMap()]] }
    }

    /** One row per metric: mean per agent, and each agent relative to the first agent. */
    private static List<Map> comparison(List<Map> agents) {
        List<String> metrics = agents.collectMany { it.metrics.keySet() as List }.unique()
        String base = agents.find { it.runs_completed > 0 }?.agent_id
        metrics.collect { String name ->
            Map<String, Object> row = [metric: name, unit: agents.findResult { it.metrics[name]?.unit }]
            Double baseMean = agents.find { it.agent_id == base }?.metrics?.get(name)?.stats?.mean as Double
            row.agents = agents.collectEntries { a ->
                Map s = a.metrics[name]?.stats
                [(a.agent_id): s ? [mean: s.mean, stddev: s.stddev, n: s.n,
                                    relative_to_first: baseMean ? s.mean / baseMean : null] : null]
            }
            row
        }
    }

    /** Start-time spread per round, from agents' reported actual starts on the controller clock. */
    private static Map<String, Object> synchronization(List<Map> runs) {
        List<Map> synced = runs.findAll { it.result?.synchronization?.actual_start_at }
        if (!synced) return [rounds: []]
        List<Map> rounds = synced.groupBy { it.round }.sort { it.key }.collect { round, rs ->
            List<Instant> starts = rs.collect { Instant.parse(it.result.synchronization.actual_start_at as String) }
            List<Double> errors = rs.collect { it.result.synchronization.start_error_ms as Double }.findAll { it != null }
            List<Double> uncert = rs.collect { it.result.synchronization.clock_uncertainty_ms as Double }.findAll { it != null }
            [round                : round,
             agents               : rs.size(),
             start_spread_ms      : rs.size() > 1 ? Duration.between(starts.min(), starts.max()).toNanos() / 1e6d : 0d,
             max_abs_start_error_ms: errors ? errors.collect { Math.abs(it) }.max() : null,
             clock_uncertainty_ms : uncert ? uncert.max() : null]
        }
        Stats spread = Stats.of(rounds.findAll { it.agents > 1 }*.start_spread_ms)
        [rounds: rounds, start_spread_ms: spread?.toMap()]
    }
}
