package dbo.reporting

/**
 * One metric over time (§11.1): the points newest first, plus per-agent
 * statistics and per-agent, per-tool-version statistics, since a tool upgrade
 * is the usual explanation for a step change.
 */
class MetricHistory {

    /** @param points maps with agent_id, value, unit, started_at, tool_version, run_id ... */
    static Map<String, Object> build(String benchmark, String metric, List<Map> points) {
        Map<String, List<Map>> byAgent = points.groupBy { it.agent_id as String }
        [benchmark: benchmark,
         metric   : metric,
         unit     : points.find { it.unit }?.unit,
         agents   : byAgent.collectEntries { agent, ps ->
             [(agent): [stats       : Stats.of(ps*.value)?.toMap(),
                        tool_versions: ps.groupBy { it.tool_version ?: 'unknown' }
                                         .collectEntries { v, vps -> [(v): Stats.of(vps*.value)?.toMap()] }]]
         },
         points   : points]
    }
}
