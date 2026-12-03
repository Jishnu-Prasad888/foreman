package dbo.cli

import dbo.common.Json
import dbo.common.http.JsonHttpClient

import java.nio.file.Files
import java.nio.file.Paths

/**
 * Results across runs and experiments, from the controller's database:
 *   dbo remote history <benchmark> --metric <m> [--agent a]   one metric over time
 *   dbo remote compare <benchmark> --agents a,b               devices across all their runs
 *   dbo remote metrics <benchmark> [--agent a]                metric names recorded
 */
class HistoryCommands {
    final Main main
    final JsonHttpClient client
    final def opts
    private final RemoteCommands remote

    HistoryCommands(Main main, JsonHttpClient client, def opts) {
        this.main = main
        this.client = client
        this.opts = opts
        this.remote = new RemoteCommands(main)
    }

    /** "?k=v&..." for the non-null values, URL-encoded; "" if none. */
    static String query(Map q) {
        def parts = q.findAll { k, v -> v != null && v != '' }.collect { k, v ->
            "${URLEncoder.encode(k as String, 'UTF-8')}=${URLEncoder.encode(v as String, 'UTF-8')}"
        }
        parts ? '?' + parts.join('&') : ''
    }

    int history() {
        String benchmark = opts.arguments() ? opts.arguments()[0] : null
        if (!benchmark || !opts.metric) {
            main.err.println 'usage: dbo remote history <benchmark> --metric <name> [--agent id] [--limit n] [--format text|json|csv]'
            return Main.EXIT_USAGE
        }
        Map h = remote.check(client.get('/api/history' + query([benchmark: benchmark, metric: opts.metric, agent: opts.agent ?: null,
                                                                limit: opts.limit ?: null]))) as Map
        if (h == null) return Main.EXIT_RUN_FAILED
        emit(h, {
            def sb = new StringBuilder("${h.benchmark} ${h.metric} (${h.unit ?: 'no unit'}), newest first\n\n")
            if (!h.points) return sb << 'no completed runs recorded this metric\n'
            sb << ReportFormatter.table(['AGENT', 'N', 'MEAN', 'SD', 'CV %', 'MIN', 'MAX'], (h.agents as Map).collect { a, v ->
                Map s = v.stats as Map
                [a, s.n, ReportFormatter.num(s.mean), ReportFormatter.num(s.stddev), ReportFormatter.num(s.cv_percent, 1),
                 ReportFormatter.num(s.min), ReportFormatter.num(s.max)]
            })
            sb << '\n' << ReportFormatter.table(['STARTED', 'AGENT', 'VALUE', 'TOOL', 'RUN', 'EXPERIMENT'],
                h.points.collect { [it.started_at, it.agent_id, ReportFormatter.num(it.value), it.tool_version, it.run_id, it.experiment_id] })
        }, {
            def sb = new StringBuilder('started_at,agent_id,benchmark,metric,value,unit,tool_version,run_id,experiment_id,parameters\n')
            h.points.each { p ->
                sb << ReportFormatter.csvRow([p.started_at, p.agent_id, h.benchmark, h.metric, p.value, p.unit, p.tool_version,
                                              p.run_id, p.experiment_id, Json.write(p.parameters, false)]) << '\n'
            }
            sb
        })
    }

    int compare() {
        String benchmark = opts.arguments() ? opts.arguments()[0] : null
        if (!benchmark || !opts.agents) {
            main.err.println 'usage: dbo remote compare <benchmark> --agents a,b[,...] [--limit n] [--format text|json|csv]'
            return Main.EXIT_USAGE
        }
        Map c = remote.check(client.get('/api/compare' + query([benchmark: benchmark, agents: opts.agents, limit: opts.limit ?: null]))) as Map
        if (c == null) return Main.EXIT_RUN_FAILED
        emit(c, {
            def sb = new StringBuilder("${c.benchmark}: ${c.agents.join(' vs ')} over ${c.runs_used} completed run(s)\n")
            if (!c.groups) return sb << '\nno completed runs\n'
            c.groups.each { g ->
                sb << "\nParameters ${g.parameters ?: '{}'}  (${g.runs.size()} runs)\n"
                sb << ReportFormatter.indent(ReportFormatter.table(['AGENT', 'HARDWARE', 'CPU', 'KERNEL', 'TOOL', 'RUNS'],
                    g.agents.collect { [it.agent_id, it.hardware, it.cpu_model, it.kernel, it.tool_version, it.runs_completed] }))
                sb << '\n' << ReportFormatter.indent(ReportFormatter.comparisonTable(g.agents as List<Map>, g.comparison as List<Map>))
                g.warnings.each { sb << "  ! ${it}\n" }
            }
            sb
        }, {
            def sb = new StringBuilder('benchmark,parameters,metric,unit,agent_id,n,mean,stddev,relative_to_first\n')
            c.groups.each { g ->
                String params = Json.write(g.parameters, false)
                g.comparison.each { row ->
                    (row.agents as Map).each { a, v ->
                        if (v) sb << ReportFormatter.csvRow([c.benchmark, params, row.metric, row.unit, a, v.n, v.mean, v.stddev, v.relative_to_first]) << '\n'
                    }
                }
            }
            sb
        })
    }

    int metrics() {
        String benchmark = opts.arguments() ? opts.arguments()[0] : null
        Map r = remote.check(client.get('/api/metrics' + query([benchmark: benchmark, agent: opts.agent ?: null]))) as Map
        if (r == null) return Main.EXIT_RUN_FAILED
        r.metrics.each { main.out.println it }
        Main.EXIT_OK
    }

    private int emit(Map data, Closure text, Closure csv) {
        String format = opts.format ?: 'text'
        String out
        switch (format) {
            case 'json': out = Json.write(data) + '\n'; break
            case 'csv': out = csv().toString(); break
            case 'text': out = text().toString(); break
            default:
                main.err.println "error: --format must be text, json or csv"
                return Main.EXIT_USAGE
        }
        if (opts.output) {
            Files.writeString(Paths.get(opts.output as String), out)
            main.err.println "wrote ${opts.output}"
        } else {
            main.out.print out
        }
        Main.EXIT_OK
    }
}
