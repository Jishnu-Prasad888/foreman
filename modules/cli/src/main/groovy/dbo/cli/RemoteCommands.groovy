package dbo.cli

import dbo.common.Json
import dbo.common.http.JsonHttpClient
import groovy.cli.picocli.CliBuilder

import java.nio.file.Paths

/** Talks to a controller: `dbo remote agents|runs|run|show|cancel|experiments|experiment ...`. */
class RemoteCommands {
    static final List<String> TERMINAL = ['COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLED']

    final Main main
    long pollMs = 1000

    RemoteCommands(Main main) { this.main = main }

    static final List<String> SUBCOMMANDS = ['agents', 'runs', 'run', 'show', 'cancel', 'experiments', 'experiment', 'history', 'compare', 'metrics']

    int run(List<String> args) {
        String sub = args ? args[0] : null
        // `experiment` takes an action word: dbo remote experiment run|show|report|cancel
        String action = sub == 'experiment' && args.size() > 1 ? args[1] : null
        List<String> rest = args.drop(action ? 2 : 1)
        def cli = new CliBuilder(usage: "dbo remote ${sub ?: '<' + SUBCOMMANDS.join('|') + '>'}${action ? ' ' + action : ''} [options]",
                                 stopAtNonOption: false, writer: new PrintWriter(main.err, true))
        cli.with {
            c longOpt: 'controller', args: 1, argName: 'url', 'Controller URL (else $DBO_CONTROLLER, default http://localhost:8420)'
            _ longOpt: 'token-file', args: 1, argName: 'file', 'Shared token file (else $DBO_TOKEN)'
            a longOpt: 'agent', args: 1, argName: 'id', 'run: agent that runs the benchmark; runs, history: filter by agent'
            p longOpt: 'param', args: 1, argName: 'key=value', 'run / experiment run: benchmark parameter (repeatable), e.g. -p target_agent=srv'
            d longOpt: 'duration', args: 1, argName: 'seconds', 'run: workload duration'
            w longOpt: 'workers', args: 1, argName: 'n|all', 'run: worker count'
            m longOpt: 'method', args: 1, argName: 'name', 'run: stress-ng cpu method'
            _ longOpt: 'sample-interval', args: 1, argName: 'ms', 'run: metrics sampling interval (default 500)'
            _ longOpt: 'no-metrics', 'run: disable sampling'
            _ longOpt: 'experiment', args: 1, argName: 'id', 'run: experiment id'
            _ longOpt: 'wait', 'run: wait for the result'
            o longOpt: 'output', args: 1, argName: 'file', 'Write the result / report to a file'
            f longOpt: 'file', args: 1, argName: 'file', 'experiment run: definition (.groovy DSL or .json)'
            _ longOpt: 'benchmark', args: 1, argName: 'type', 'experiment run: benchmark type; runs: filter'
            _ longOpt: 'agents', args: 1, argName: 'a,b,...', 'experiment run: target agents; compare: agents to compare'
            _ longOpt: 'mode', args: 1, argName: 'mode', 'experiment run: parallel | sequential | synchronized'
            r longOpt: 'repetitions', args: 1, argName: 'n', 'experiment run: repetitions (default 1)'
            _ longOpt: 'cooldown', args: 1, argName: 'seconds', 'experiment run: pause between rounds'
            _ longOpt: 'name', args: 1, argName: 'name', 'experiment run: experiment name'
            _ longOpt: 'format', args: 1, argName: 'fmt', 'experiment report, history, compare: text | json | csv (default text)'
            _ longOpt: 'metric', args: 1, argName: 'name', 'history: metric to show'
            _ longOpt: 'limit', args: 1, argName: 'n', 'runs, experiments, history, compare: how many (newest first)'
            h longOpt: 'help', 'Show this help'
        }
        def o = cli.parse(rest)
        if (!o) return Main.EXIT_USAGE
        if (o.help || !(sub in SUBCOMMANDS)) {
            cli.usage()
            return o.help ? Main.EXIT_OK : Main.EXIT_USAGE
        }

        def client = new JsonHttpClient(o.controller ?: main.env.DBO_CONTROLLER ?: 'http://localhost:8420',
                                        Tokens.resolve(o.'token-file' ?: null, main.env))
        try {
            switch (sub) {
                case 'agents': return agents(client)
                case 'runs': return runs(client, o)
                case 'history': return new HistoryCommands(main, client, o).history()
                case 'compare': return new HistoryCommands(main, client, o).compare()
                case 'metrics': return new HistoryCommands(main, client, o).metrics()
                case 'run': return submit(client, o)
                case 'show': return show(client, o)
                case 'cancel': return cancel(client, o)
                case 'experiments': return new ExperimentCommands(main, client, o).list()
                case 'experiment':
                    List<String> positional = o.arguments()
                    if (!action) { main.err.println 'usage: dbo remote experiment run|show|report|cancel ...'; return Main.EXIT_USAGE }
                    return new ExperimentCommands(main, client, o).run(action, positional)
            }
        } catch (IOException e) {
            main.err.println "error: cannot reach controller at ${client.base}: ${e.message ?: e.class.simpleName}"
            return Main.EXIT_RUN_FAILED
        }
        Main.EXIT_USAGE
    }

    private int agents(JsonHttpClient client) {
        def r = check(client.get('/api/agents'))
        if (r == null) return Main.EXIT_RUN_FAILED
        def rows = r.agents.collect { a ->
            [a.agent_id, a.status, a.info.architecture, a.info.hardware ?: a.info.cpu?.model, a.info.cpu?.cores,
             a.info.memory?.total_mb, (a.info.capabilities ?: []).join(','), a.last_heartbeat?.status ?: '', a.last_seen]
        }
        table(['AGENT', 'STATUS', 'ARCH', 'HARDWARE', 'CORES', 'MEM_MB', 'BENCHMARKS', 'STATE', 'LAST_SEEN'], rows)
        Main.EXIT_OK
    }

    private int runs(JsonHttpClient client, def o) {
        Map q = [agent: o.agent ?: null, benchmark: o.benchmark ?: null, experiment: o.experiment ?: null, limit: o.limit ?: null]
        def r = check(client.get('/api/runs' + HistoryCommands.query(q)))
        if (r == null) return Main.EXIT_RUN_FAILED
        table(['RUN', 'AGENT', 'BENCHMARK', 'STATE', 'CREATED', 'ERROR'],
              r.runs.collect { [it.run_id, it.agent_id, it.benchmark, it.state, it.created_at, it.error_message ?: ''] })
        Main.EXIT_OK
    }

    private int submit(JsonHttpClient client, def o) {
        List<String> positional = o.arguments()
        if (!positional || !o.agent) {
            main.err.println 'usage: dbo remote run <benchmark> --agent <id> [--duration s] [--workers n] [--wait]'
            return Main.EXIT_USAGE
        }
        Map params = CliParams.parse(o.ps ?: [])
        if (o.duration) params.duration = o.duration
        if (o.workers) params.workers = o.workers
        if (o.method) params.cpuMethod = o.method
        Map body = [agent_id: o.agent, benchmark: positional[0], parameters: params]
        if (o.experiment) body.experiment_id = o.experiment
        if (o.'no-metrics') body.sample_interval_ms = null
        else if (o.'sample-interval') body.sample_interval_ms = o.'sample-interval' as long

        def run = check(client.post('/api/runs', body))
        if (run == null) return Main.EXIT_RUN_FAILED
        main.out.println run.run_id
        if (!o.wait) return Main.EXIT_OK

        main.err.println "waiting for ${run.run_id} on ${o.agent} ..."
        String last = null
        while (true) {
            Map cur = check(client.get("/api/runs/${run.run_id}")) as Map
            if (cur == null) return Main.EXIT_RUN_FAILED
            if (cur.state != last) { main.err.println "  ${cur.state}"; last = cur.state }
            if (cur.state in TERMINAL) return finish(cur, o)
            Thread.sleep(pollMs)
        }
    }

    private int show(JsonHttpClient client, def o) {
        if (!o.arguments()) { main.err.println 'usage: dbo remote show <run-id> [--output file]'; return Main.EXIT_USAGE }
        Map cur = check(client.get("/api/runs/${o.arguments()[0]}")) as Map
        if (cur == null) return Main.EXIT_RUN_FAILED
        if (!o.output && !cur.result) { main.out.println Json.write(cur); return Main.EXIT_OK }
        finish(cur, o)
    }

    private int cancel(JsonHttpClient client, def o) {
        if (!o.arguments()) { main.err.println 'usage: dbo remote cancel <run-id>'; return Main.EXIT_USAGE }
        def r = check(client.post("/api/runs/${o.arguments()[0]}/cancel", [:]))
        if (r == null) return Main.EXIT_RUN_FAILED
        main.err.println "${r.run_id}: ${r.state}${r.cancel_requested && r.state != 'CANCELLED' ? ' (cancel sent to agent)' : ''}"
        Main.EXIT_OK
    }

    /** Prints/writes the result and summary; exit status reflects the run outcome. */
    private int finish(Map run, def o) {
        Map result = run.result as Map
        if (result) {
            String json = Json.write(result)
            if (o.output) {
                Paths.get(o.output as String).toFile().text = json + '\n'
                main.err.println "wrote ${o.output}"
            } else {
                main.out.println json
            }
            main.err.println "status: ${result.status}  agent: ${result.agent_id}  duration: ${String.format('%.2f', (result.execution?.duration_seconds ?: 0) as double)}s"
            (result.measurements ?: [:]).each { k, v ->
                main.err.println "  ${k.padRight(34)} ${String.format('%12.2f', v.value as double)} ${v.unit}"
            }
        }
        if (run.error_message) main.err.println "error: ${run.error_message}"
        run.state == 'COMPLETED' ? Main.EXIT_OK : Main.EXIT_RUN_FAILED
    }

    Object check(JsonHttpClient.Response r) {
        if (r.ok) return r.body
        main.err.println "error: controller returned ${r.status}: ${r.error}"
        null
    }

    void table(List<String> header, List<List> rows) {
        List<List<String>> all = [header] + rows.collect { row -> row.collect { it == null ? '-' : it.toString() } }
        List<Integer> widths = header.indices.collect { i -> all.collect { it[i].length() }.max() }
        all.each { row -> main.out.println row.withIndex().collect { v, i -> v.padRight(widths[i]) }.join('  ').trim() }
    }
}
