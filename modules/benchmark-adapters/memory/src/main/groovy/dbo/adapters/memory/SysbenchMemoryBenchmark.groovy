package dbo.adapters.memory

import dbo.benchmark.AdapterOutput
import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.Params
import dbo.common.Measurement
import dbo.common.RunStatus

import java.time.Duration

/**
 * Memory throughput via {@code sysbench memory} (§6.2).
 *
 * Configuration:
 *   duration    seconds (default 30)
 *   threads     "all" or a count (default 1)
 *   blockSize   bytes per operation, 1k..1G (default 1M)
 *   operation   read | write (default write)
 *   accessMode  seq | rnd (default seq)
 *
 * Caveat: sysbench's "read" loop is easily optimized and on many CPUs reports
 * cache-level, not DRAM, bandwidth. Writes and random access are more
 * representative; compare like with like.
 */
class SysbenchMemoryBenchmark implements Benchmark {
    static final String EXECUTABLE = 'sysbench'
    final String name = 'memory'
    final String tool = EXECUTABLE

    @Override
    Map<String, Object> validate(Map<String, Object> configuration, BenchmarkContext context) {
        def p = new Params(configuration, context, ['duration', 'threads', 'blockSize', 'operation', 'accessMode'])
        p.integer('duration', 30, 1, context.maxDurationSeconds)
        Integer threads = p.workers('threads', 1)
        p.size('blockSize', '1M', 1L << 10, 1L << 30)
        p.choice('operation', 'write', ['read', 'write'])
        p.choice('accessMode', 'seq', ['seq', 'rnd'])
        p.tool(EXECUTABLE, 'sudo apt install sysbench')
        def c = p.done()
        c.resolvedThreads = threads
        c
    }

    List<String> buildCommand(Map<String, Object> c) {
        [EXECUTABLE, 'memory',
         "--threads=${c.resolvedThreads}".toString(),
         "--time=${c.duration}".toString(),
         "--memory-block-size=${c.blockSize}".toString(),
         // Large enough that --time, not the total, ends the run.
         '--memory-total-size=100T',
         "--memory-oper=${c.operation}".toString(),
         "--memory-access-mode=${c.accessMode}".toString(),
         'run']
    }

    @Override
    String detectToolVersion(BenchmarkContext context) {
        def m = context.processRunner.run([EXECUTABLE, '--version'], Duration.ofSeconds(10), context.cancellation).output =~ /sysbench\s+(\S+)/
        m.find() ? m.group(1) : null
    }

    @Override
    AdapterOutput execute(BenchmarkContext context, Map<String, Object> c) {
        def out = new AdapterOutput(command: buildCommand(c))
        def p = context.processRunner.run(out.command, Duration.ofSeconds((c.duration as int) + context.timeoutGraceSeconds),
                                          context.cancellation)
        out.exitCode = p.exitCode
        out.rawOutput = p.output
        out.measurements = parse(p.output)
        if (p.cancelled) {
            out.status = RunStatus.CANCELLED
            out.errorMessage = 'cancelled while running'
        } else if (p.timedOut) {
            out.status = RunStatus.TIMED_OUT
            out.errorMessage = 'sysbench did not exit in time and was killed'
        } else if (p.exitCode != 0) {
            out.status = RunStatus.FAILED
            out.errorMessage = "sysbench exited with code ${p.exitCode}".toString()
        } else if (!out.measurements) {
            out.status = RunStatus.FAILED
            out.errorMessage = 'sysbench output contained no results'
        }
        out
    }

    static List<Measurement> parse(String output) {
        if (!output) return []
        List<Measurement> m = []
        def add = { String regex, List<List> fields ->
            def x = output =~ regex
            if (x.find()) fields.eachWithIndex { f, i -> m << new Measurement(f[0] as String, x.group(i + 1) as double, f[1] as String, EXECUTABLE) }
        }
        add(/Total operations:\s*(\d+)\s*\(([\d.]+) per second\)/, [['total_operations', 'ops'], ['operations_per_second', 'ops/s']])
        add(/([\d.]+) MiB transferred \(([\d.]+) MiB\/sec\)/, [['transferred_mib', 'MiB'], ['throughput_mib_per_second', 'MiB/s']])
        add(/total time:\s*([\d.]+)s/, [['tool_total_time_seconds', 's']])
        add(/(?s)Latency \(ms\):\s*min:\s*([\d.]+)\s*avg:\s*([\d.]+)\s*max:\s*([\d.]+)\s*95th percentile:\s*([\d.]+)/,
            [['latency_min_ms', 'ms'], ['latency_avg_ms', 'ms'], ['latency_max_ms', 'ms'], ['latency_p95_ms', 'ms']])
        m
    }
}
