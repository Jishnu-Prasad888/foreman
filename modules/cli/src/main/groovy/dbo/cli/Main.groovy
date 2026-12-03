package dbo.cli

import dbo.adapters.cpu.StressNgCpuBenchmark
import dbo.adapters.memory.SysbenchMemoryBenchmark
import dbo.adapters.network.IperfNetworkBenchmark
import dbo.adapters.network.PingLatencyBenchmark
import dbo.adapters.storage.FioStorageBenchmark
import dbo.benchmark.Sizes
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkRegistry
import dbo.benchmark.BenchmarkRunner
import dbo.benchmark.BenchmarkValidationException
import dbo.common.BenchmarkResult
import dbo.common.Json
import dbo.common.RunStatus
import dbo.metrics.SystemInfoCollector
import groovy.cli.picocli.CliBuilder

import java.nio.file.Paths

/**
 * dbo benchmark list | run <type>      local execution
 * dbo sysinfo
 * dbo controller                       start the controller
 * dbo agent --controller <url>         start an agent
 * dbo remote agents|runs|run|show|cancel
 * dbo remote experiments | experiment run|show|report|cancel
 * dbo remote history|compare|metrics  results across runs, from the database
 */
class Main {
    static final int EXIT_OK = 0
    static final int EXIT_RUN_FAILED = 1
    static final int EXIT_USAGE = 2

    final BenchmarkRegistry registry
    final PrintStream out
    final PrintStream err
    final Map<String, String> env

    Main(BenchmarkRegistry registry = defaultRegistry(), PrintStream out = System.out, PrintStream err = System.err,
         Map<String, String> env = System.getenv()) {
        this.registry = registry
        this.out = out
        this.err = err
        this.env = env
    }

    static BenchmarkRegistry defaultRegistry() {
        new BenchmarkRegistry()
            .register(new StressNgCpuBenchmark())
            .register(new SysbenchMemoryBenchmark())
            .register(new FioStorageBenchmark())
            .register(new IperfNetworkBenchmark())
            .register(new PingLatencyBenchmark())
    }

    static void main(String[] args) {
        // One line per record; the default format names Groovy's call-site class as the source.
        System.setProperty('java.util.logging.SimpleFormatter.format', '%1$tF %1$tT %4$-7s %3$s: %5$s%6$s%n')
        System.exit(new Main().run(args as List))
    }

    int run(List<String> args) {
        switch (args.take(2)) {
            case { it == ['benchmark', 'list'] }: return listBenchmarks()
            case { it == ['benchmark', 'run'] }: return guarded { runBenchmark(args.drop(2)) }
            case { it.take(1) == ['sysinfo'] }: out.println(Json.write(new SystemInfoCollector().collect())); return EXIT_OK
            case { it.take(1) == ['controller'] }: return guarded { new ServiceCommands(this).controller(args.drop(1)) }
            case { it.take(1) == ['agent'] }: return guarded { new ServiceCommands(this).agent(args.drop(1)) }
            case { it.take(1) == ['remote'] }: return guarded { new RemoteCommands(this).run(args.drop(1)) }
            default: usage(); return args ? EXIT_USAGE : EXIT_OK
        }
    }

    /** Turns bad-input exceptions (unreadable token file, bad URL, bad number) into a usage error. */
    private int guarded(Closure<Integer> command) {
        try {
            command.call()
        } catch (IllegalArgumentException e) {
            err.println "error: ${e.message}"
            EXIT_USAGE
        }
    }

    private void usage() {
        err.println '''\
            usage: dbo benchmark list
                   dbo benchmark run <type> [options]        run locally (--help for options)
                   dbo sysinfo                               print this machine's description
                   dbo controller [options]                  start the controller
                   dbo agent --controller <url> [options]    start an agent
                   dbo remote agents                         list registered agents
                   dbo remote runs [--agent a] [--benchmark b] [--experiment e] [--limit n]
                   dbo remote run <type> --agent <id> [--wait] [options]
                   dbo remote show <run-id> [--output file]
                   dbo remote cancel <run-id>
                   dbo remote experiments                    list experiments
                   dbo remote experiment run (--file exp.groovy | <type> --agents a,b) [--mode m] [--repetitions n] [--wait]
                   dbo remote experiment show|report|cancel <experiment-id> [--format text|json|csv] [--output file]
                   dbo remote history <type> --metric <name> [--agent id]   one metric over time
                   dbo remote compare <type> --agents a,b                   devices across all their runs
                   dbo remote metrics <type>                                metric names recorded
            Authentication: set DBO_TOKEN (or --token-file) to the same secret on controller, agents and CLI.'''.stripIndent()
    }

    private int listBenchmarks() {
        def runner = new BenchmarkContext().processRunner
        registry.all().each { out.println "${it.name.padRight(10)} ${it.tool.padRight(10)} ${runner.which(it.tool) ? 'installed' : 'not installed'}" }
        EXIT_OK
    }

    private int runBenchmark(List<String> args) {
        def cli = new CliBuilder(usage: 'dbo benchmark run <type> [options]', stopAtNonOption: false, writer: new PrintWriter(err, true))
        cli.with {
            p longOpt: 'param', args: 1, argName: 'key=value', 'Benchmark parameter (repeatable), e.g. -p pattern=randwrite'
            d longOpt: 'duration', args: 1, argName: 'seconds', 'Shortcut for -p duration=...'
            w longOpt: 'workers', args: 1, argName: 'n|all', 'cpu: shortcut for -p workers=...'
            m longOpt: 'method', args: 1, argName: 'name', 'cpu: shortcut for -p cpuMethod=...'
            _ longOpt: 'storage-dir', args: 1, argName: 'dir', 'storage: allowed test directory (default /var/tmp/dbo-bench)'
            _ longOpt: 'max-storage-size', args: 1, argName: 'size', 'storage: largest test file (default 8G)'
            o longOpt: 'output', args: 1, argName: 'file', 'Write result JSON to file instead of stdout'
            _ longOpt: 'sample-interval', args: 1, argName: 'ms', 'Metrics sampling interval (default 500)'
            _ longOpt: 'no-metrics', 'Disable procfs/sysfs sampling'
            _ longOpt: 'experiment', args: 1, argName: 'id', 'Experiment id to record (default adhoc)'
            _ longOpt: 'no-raw', 'Omit raw tool output from the result'
            h longOpt: 'help', 'Show this help'
        }
        def opts = cli.parse(args)
        if (!opts) return EXIT_USAGE
        if (opts.h || !opts.arguments()) {
            cli.usage()
            return opts.h ? EXIT_OK : EXIT_USAGE
        }

        def benchmark
        try {
            benchmark = registry.get(opts.arguments()[0])
        } catch (IllegalArgumentException e) {
            err.println "error: ${e.message}"
            return EXIT_USAGE
        }

        Map<String, Object> config = CliParams.parse(opts.ps ?: [])
        if (opts.duration) config.duration = opts.duration
        if (opts.workers) config.workers = opts.workers
        if (opts.method) config.cpuMethod = opts.method

        Long interval = null
        if (!opts.'no-metrics') {
            String raw = opts.'sample-interval' ?: '500'
            if (!raw.isLong() || (raw as long) < 50) {
                err.println "error: --sample-interval must be an integer >= 50, got '${raw}'"
                return EXIT_USAGE
            }
            interval = raw as long
        }

        def context = new BenchmarkContext(experimentId: opts.experiment ?: 'adhoc')
        if (opts.'storage-dir') context.storageDirs = [Paths.get(opts.'storage-dir' as String).toAbsolutePath()]
        if (opts.'max-storage-size') {
            Long max = Sizes.parse(opts.'max-storage-size' as String)
            if (!max) { err.println "error: --max-storage-size must be a size like 4G"; return EXIT_USAGE }
            context.maxStorageBytes = max
        }
        BenchmarkResult result
        try {
            err.println "running ${benchmark.name} (${benchmark.tool}) ..."
            result = new BenchmarkRunner(new SystemInfoCollector(), interval).run(benchmark, config, context)
        } catch (BenchmarkValidationException e) {
            e.problems.each { err.println "error: ${it}" }
            return EXIT_USAGE
        }
        if (opts.'no-raw') result.rawOutput = null

        String json = Json.write(result)
        if (opts.output) {
            Paths.get(opts.output as String).toFile().text = json + '\n'
            err.println "wrote ${opts.output}"
        } else {
            out.println json
        }
        printSummary(result)
        result.status == RunStatus.COMPLETED ? EXIT_OK : EXIT_RUN_FAILED
    }

    private void printSummary(BenchmarkResult r) {
        err.println "status: ${r.status}  run: ${r.runId}  duration: ${String.format('%.2f', r.durationSeconds)}s"
        if (r.errorMessage) err.println "error: ${r.errorMessage}"
        r.warnings.each { err.println "warning: ${it}" }
        r.measurements.each { err.println "  ${it.name.padRight(34)} ${String.format('%12.2f', it.value)} ${it.unit}" }
    }
}
