package dbo.cli

import dbo.common.Json
import dbo.common.http.JsonHttpClient
import dbo.dsl.ExperimentDsl

import java.nio.file.Files
import java.nio.file.Paths

/** `dbo remote experiments` and `dbo remote experiment run|show|report|cancel`. */
class ExperimentCommands {
    static final List<String> TERMINAL = ['COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED']

    final Main main
    final JsonHttpClient client
    final def opts
    long pollMs = 1000

    ExperimentCommands(Main main, JsonHttpClient client, def opts) {
        this.main = main
        this.client = client
        this.opts = opts
    }

    int list() {
        def r = check(client.get('/api/experiments' + HistoryCommands.query([limit: opts.limit ?: null])))
        if (r == null) return Main.EXIT_RUN_FAILED
        main.out.print ReportFormatter.table(
            ['EXPERIMENT', 'NAME', 'BENCHMARK', 'MODE', 'TARGETS', 'STATE', 'RUNS OK', 'CREATED'],
            r.experiments.collect { [it.experiment_id, it.name, it.benchmark, it.mode, it.targets.join(','), it.state,
                                     "${it.runs_completed}/${it.runs_total}", it.created_at] })
        Main.EXIT_OK
    }

    int run(String action, List<String> positional) {
        switch (action) {
            case 'run': return create(positional ? positional[0] : null)
            case 'show': return withId(positional) { show(it) }
            case 'report': return withId(positional) { report(it) }
            case 'cancel': return withId(positional) { cancel(it) }
            default:
                main.err.println 'usage: dbo remote experiment run|show|report|cancel ...'
                return Main.EXIT_USAGE
        }
    }

    private int withId(List<String> positional, Closure<Integer> action) {
        if (!positional) { main.err.println 'error: experiment id required'; return Main.EXIT_USAGE }
        action.call(positional[0])
    }

    /** From --file (.groovy DSL or .json), with command-line flags overriding. */
    Map<String, Object> definition(String positionalBenchmark = null) {
        Map<String, Object> d = [:]
        if (opts.file) {
            def path = Paths.get(opts.file as String)
            if (!Files.isReadable(path)) throw new IllegalArgumentException("cannot read ${opts.file}")
            String text = Files.readString(path)
            if (opts.file.toString().endsWith('.json')) {
                def parsed = Json.parse(text)
                if (!(parsed instanceof Map)) throw new IllegalArgumentException("${opts.file} must contain a JSON object")
                d.putAll(parsed as Map)
            } else {
                try {
                    d.putAll(ExperimentDsl.parse(text, path.fileName.toString()))
                } catch (ExperimentDsl.DslException e) {
                    throw new IllegalArgumentException("${opts.file}: ${e.message}")
                }
            }
        }
        Map params = new LinkedHashMap((d.parameters ?: [:]) as Map)
        params.putAll(CliParams.parse(opts.ps ?: []))
        if (opts.benchmark) d.benchmark = opts.benchmark
        else if (positionalBenchmark) d.benchmark = positionalBenchmark
        if (opts.agents) d.targets = (opts.agents as String).split(',')*.trim().findAll()
        if (opts.mode) d.mode = opts.mode
        if (opts.repetitions) d.repetitions = intOpt('repetitions')
        if (opts.cooldown) d.cooldown_seconds = intOpt('cooldown')
        if (opts.name) d.name = opts.name
        if (opts.duration) params.duration = opts.duration
        if (opts.workers) params.workers = opts.workers
        if (opts.method) params.cpuMethod = opts.method
        if (opts.'no-metrics') d.sample_interval_ms = null
        else if (opts.'sample-interval') d.sample_interval_ms = intOpt('sample-interval') as long
        d.parameters = params
        d
    }

    private int create(String positionalBenchmark) {
        Map d = definition(positionalBenchmark)
        if (!d.benchmark || !d.targets) {
            main.err.println 'usage: dbo remote experiment run (--file exp.groovy | <benchmark> --agents a,b) ' +
                             '[--mode parallel|sequential|synchronized] [--repetitions n] [--cooldown s] [--wait]'
            return Main.EXIT_USAGE
        }
        def exp = check(client.post('/api/experiments', d))
        if (exp == null) return Main.EXIT_RUN_FAILED
        main.out.println exp.experiment_id
        main.err.println "experiment ${exp.experiment_id}: ${exp.benchmark} on ${exp.targets.join(', ')}, " +
                         "${exp.mode}, ${exp.repetitions} repetition(s), ${exp.runs.size()} runs"
        if (!opts.wait) return Main.EXIT_OK

        String last = null
        while (true) {
            Map cur = check(client.get("/api/experiments/${exp.experiment_id}")) as Map
            if (cur == null) return Main.EXIT_RUN_FAILED
            String progress = "${cur.state} round ${cur.current_round + 1}/${cur.rounds_total}  " +
                cur.runs.countBy { it.state }.collect { k, v -> "${k}=${v}" }.join(' ')
            if (progress != last) { main.err.println "  ${progress}"; last = progress }
            if (cur.state in TERMINAL) break
            Thread.sleep(pollMs)
        }
        report(exp.experiment_id as String)
    }

    private int show(String id) {
        Map e = check(client.get("/api/experiments/${id}")) as Map
        if (e == null) return Main.EXIT_RUN_FAILED
        main.out.println "${e.experiment_id} (${e.name}): ${e.state}, ${e.mode}, round ${e.current_round + 1}/${e.rounds_total}"
        main.out.print ReportFormatter.table(['ROUND', 'REP', 'AGENT', 'RUN', 'STATE', 'SCHEDULED START', 'ERROR'],
            e.runs.collect { [it.round, it.repetition, it.agent_id, it.run_id, it.state, it.scheduled_start_at, it.error_message] })
        Main.EXIT_OK
    }

    private int report(String id) {
        Map r = check(client.get("/api/experiments/${id}/report")) as Map
        if (r == null) return Main.EXIT_RUN_FAILED
        String format = opts.format ?: 'text'
        String body
        switch (format) {
            case 'text': body = ReportFormatter.text(r); break
            case 'json': body = Json.write(r) + '\n'; break
            case 'csv': body = ReportFormatter.csv(r); break
            default:
                main.err.println "error: --format must be text, json or csv"
                return Main.EXIT_USAGE
        }
        if (opts.output) {
            Files.writeString(Paths.get(opts.output as String), body)
            main.err.println "wrote ${opts.output}"
        } else {
            main.out.print body
        }
        r.experiment.state == 'COMPLETED' ? Main.EXIT_OK : Main.EXIT_RUN_FAILED
    }

    private int cancel(String id) {
        def e = check(client.post("/api/experiments/${id}/cancel", [:]))
        if (e == null) return Main.EXIT_RUN_FAILED
        main.err.println "${e.experiment_id}: ${e.state}"
        Main.EXIT_OK
    }

    private int intOpt(String name) {
        String v = opts."${name}"
        if (!v.isInteger()) throw new IllegalArgumentException("--${name} must be an integer, got '${v}'")
        v as int
    }

    private Object check(JsonHttpClient.Response r) {
        if (r.ok) return r.body
        main.err.println "error: controller returned ${r.status}: ${r.error}"
        null
    }
}
