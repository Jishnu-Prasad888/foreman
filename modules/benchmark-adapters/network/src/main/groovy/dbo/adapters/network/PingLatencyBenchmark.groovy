package dbo.adapters.network

import dbo.benchmark.AdapterOutput
import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.Params
import dbo.common.Measurement
import dbo.common.RunStatus

import java.time.Duration

/**
 * Round-trip latency, jitter and loss via ICMP ping (§6.4).
 *
 * Configuration:
 *   target_agent | host  the peer
 *   count        echo requests, 1..10000 (default 20)
 *   interval     seconds between requests, 0.2..60 (default 0.2; lower needs root)
 *   packetSize   payload bytes, 16..65000 (default 56)
 *   timeout      seconds to wait for each reply, 1..60 (default 1)
 *
 * Reported jitter is ping's mdev (mean deviation of RTT). Total loss is a
 * valid measurement, not an error: the run completes with 100% loss.
 */
class PingLatencyBenchmark implements Benchmark {
    static final String EXECUTABLE = 'ping'
    final String name = 'latency'
    final String tool = EXECUTABLE
    NetworkPath path = new NetworkPath()

    @Override
    Map<String, Object> validate(Map<String, Object> configuration, BenchmarkContext context) {
        def p = new Params(configuration, context, ['host', 'count', 'interval', 'packetSize', 'timeout'], true)
        String host = p.host()
        Integer count = p.integer('count', 20, 1, 10000)
        BigDecimal interval = p.decimal('interval', 0.2, 0.2, 60)
        p.integer('packetSize', 56, 16, 65000)
        p.integer('timeout', 1, 1, 60)
        if (count && interval && count * interval > context.maxDurationSeconds) {
            p.problem("count x interval exceeds the ${context.maxDurationSeconds}s limit".toString())
        }
        p.tool(EXECUTABLE, 'sudo apt install iputils-ping')
        def c = p.done()
        c.resolvedHost = host
        c
    }

    List<String> buildCommand(Map<String, Object> c) {
        [EXECUTABLE, '-n', '-q', '-c', c.count.toString(), '-i', c.interval.toString(), '-s', c.packetSize.toString(),
         '-W', c.timeout.toString(), c.resolvedHost as String]
    }

    @Override
    String detectToolVersion(BenchmarkContext context) {
        def m = context.processRunner.run([EXECUTABLE, '-V'], Duration.ofSeconds(10), context.cancellation).output =~ /(iputils[- ]\S+|ping utility, iputils-\S+|from iputils \S+)/
        m.find() ? m.group(1).replace('from ', '') : null
    }

    @Override
    AdapterOutput execute(BenchmarkContext context, Map<String, Object> c) {
        def out = new AdapterOutput(command: buildCommand(c))
        Map route = path.route(c.resolvedHost as String, context)
        long budget = Math.ceil((c.count as int) * (c.interval as BigDecimal) as double) as long + (c.timeout as int) + context.timeoutGraceSeconds
        def p = context.processRunner.run(out.command, Duration.ofSeconds(budget), context.cancellation)
        out.exitCode = p.exitCode
        out.rawOutput = p.output
        out.measurements = parse(p.output)
        out.details = [host: c.resolvedHost, route: route, interface: route.dev ? path.interfaceInfo(route.dev as String) : [:]]

        boolean summary = out.measurements.any { it.name == 'packet_loss_percent' }
        if (p.cancelled) {
            out.status = RunStatus.CANCELLED
            out.errorMessage = 'cancelled while running'
        } else if (p.timedOut) {
            out.status = RunStatus.TIMED_OUT
            out.errorMessage = 'ping did not exit in time and was killed'
        } else if (!summary) {
            // Exit code 2: bad host, no route, permission problem.
            out.status = RunStatus.FAILED
            out.errorMessage = "ping failed (exit ${p.exitCode}): ${p.output?.readLines()?.find { it.trim() } ?: 'no output'}".toString()
        } else if (out.measurements.find { it.name == 'packet_loss_percent' }.value == 100d) {
            out.warnings << "no replies from ${c.resolvedHost}".toString()
        }
        out
    }

    static List<Measurement> parse(String output) {
        if (!output) return []
        List<Measurement> m = []
        def stats = output =~ /(\d+) packets transmitted, (\d+) (?:packets )?received.*?([\d.]+)% packet loss/
        if (stats.find()) {
            m << new Measurement('packets_transmitted', stats.group(1) as double, 'packets', EXECUTABLE)
            m << new Measurement('packets_received', stats.group(2) as double, 'packets', EXECUTABLE)
            m << new Measurement('packet_loss_percent', stats.group(3) as double, '%', EXECUTABLE)
        }
        def rtt = output =~ /(?:rtt|round-trip) min\/avg\/max\/(?:mdev|stddev) = ([\d.]+)\/([\d.]+)\/([\d.]+)\/([\d.]+) ms/
        if (rtt.find()) {
            m << new Measurement('rtt_min_ms', rtt.group(1) as double, 'ms', EXECUTABLE)
            m << new Measurement('rtt_avg_ms', rtt.group(2) as double, 'ms', EXECUTABLE)
            m << new Measurement('rtt_max_ms', rtt.group(3) as double, 'ms', EXECUTABLE)
            m << new Measurement('jitter_mdev_ms', rtt.group(4) as double, 'ms', EXECUTABLE)
        }
        m
    }
}
