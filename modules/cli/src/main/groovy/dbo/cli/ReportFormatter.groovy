package dbo.cli

/** Renders an experiment report (from the controller's /report endpoint) as text or CSV. */
class ReportFormatter {

    static String text(Map r) {
        def sb = new StringBuilder()
        Map e = r.experiment as Map
        sb << "Experiment ${e.experiment_id} (${e.name})\n"
        sb << "  ${e.benchmark} ${e.parameters ?: [:]}  mode=${e.mode}  repetitions=${e.repetitions}  " +
              "cooldown=${e.cooldown_seconds}s  state=${e.state}\n"
        if (e.started_at) sb << "  started ${e.started_at}${e.finished_at ? ", finished ${e.finished_at}" : ''}\n"

        List<Map> agents = r.agents as List<Map>
        sb << '\nAgents\n'
        sb << indent(table(['AGENT', 'HARDWARE', 'CPU', 'CORES', 'GOVERNOR', 'KERNEL', 'TOOL', 'RUNS OK'],
            agents.collect { [it.agent_id, it.hardware, it.cpu_model, it.cpu_cores, it.cpu_governor, it.kernel,
                              it.tool_version, "${it.runs_completed}/${it.runs_total}"] }))

        List<Map> rows = r.comparison as List<Map>
        if (rows) {
            sb << '\nComparison\n'
            sb << indent(comparisonTable(agents, rows))
        }

        List<Map> rounds = r.synchronization?.rounds as List<Map>
        if (rounds) {
            sb << '\nStart synchronization (controller clock)\n'
            sb << indent(table(['ROUND', 'AGENTS', 'SPREAD ms', 'MAX |ERROR| ms', 'CLOCK ± ms'],
                rounds.collect { [it.round, it.agents, num(it.start_spread_ms, 3), num(it.max_abs_start_error_ms, 3),
                                  num(it.clock_uncertainty_ms, 3)] }))
        }

        List<Map> failures = agents.collectMany { a -> (a.failures ?: []).collect { it + [agent_id: a.agent_id] } }
        if (failures) {
            sb << '\nRuns that did not complete\n'
            failures.each { sb << "  ${it.agent_id} ${it.run_id}: ${it.state}${it.error ? " - ${it.error}" : ''}\n" }
        }
        if (r.warnings) {
            sb << '\nWarnings\n'
            r.warnings.each { sb << "  - ${it}\n" }
        }
        sb.toString()
    }

    /** Metric rows: mean ± sd (n) per agent, then each agent relative to the first agent with results. */
    static String comparisonTable(List<Map> agents, List<Map> rows) {
        List<String> ids = agents*.agent_id
        String first = agents.find { it.runs_completed > 0 }?.agent_id
        List<String> header = ['METRIC', 'UNIT'] + ids.collect { "${it} mean ± sd (n)".toString() } +
            ids.findAll { it != first }.collect { "${it}/${first}".toString() }
        table(header, rows.collect { row ->
            [row.metric, row.unit] +
                ids.collect { id ->
                    Map a = row.agents[id] as Map
                    a ? "${num(a.mean)} ± ${num(a.stddev)} (${a.n})" : '-'
                } +
                ids.findAll { it != first }.collect { id ->
                    Double rel = row.agents[id]?.relative_to_first as Double
                    rel == null ? '-' : String.format('%.2fx', rel)
                }
        })
    }

    /** One row per run per measurement: easy to load into a spreadsheet or pandas. */
    static String csv(Map r) {
        def sb = new StringBuilder('experiment_id,round,repetition,agent_id,run_id,state,started_at,start_error_ms,metric,value,unit\n')
        String exp = r.experiment.experiment_id
        (r.runs as List<Map>).each { run ->
            Map ms = run.measurements as Map
            List base = [exp, run.round, run.repetition, run.agent_id, run.run_id, run.state, run.started_at, run.start_error_ms]
            if (!ms) {
                sb << csvRow(base + ['', '', '']) << '\n'
            } else {
                ms.each { k, v -> sb << csvRow(base + [k, v.value, v.unit]) << '\n' }
            }
        }
        sb.toString()
    }

    static String csvRow(List values) {
        values.collect { v ->
            String s = v == null ? '' : v.toString()
            s.contains(',') || s.contains('"') || s.contains('\n') ? '"' + s.replace('"', '""') + '"' : s
        }.join(',')
    }

    static String num(Object v, int decimals = 2) {
        v == null ? '-' : String.format("%.${decimals}f", v as double)
    }

    static String table(List<String> header, List<List> rows) {
        List<List<String>> all = [header] + rows.collect { row -> row.collect { it == null ? '-' : it.toString() } }
        List<Integer> widths = header.indices.collect { i -> all.collect { it[i].length() }.max() }
        all.collect { row -> row.withIndex().collect { v, i -> v.padRight(widths[i]) }.join('  ').trim() }.join('\n') + '\n'
    }

    static String indent(String s) {
        s.readLines().collect { "  ${it}" }.join('\n') + '\n'
    }
}
