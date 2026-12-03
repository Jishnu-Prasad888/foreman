package dbo.adapters.network

import dbo.benchmark.AdapterOutput
import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.Params
import dbo.benchmark.Sizes
import dbo.common.Json
import dbo.common.Measurement
import dbo.common.RunStatus

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * TCP/UDP throughput via iperf3 (§6.4). This agent is the client; the server
 * is another agent started with --iperf-server (name it with target_agent and
 * the controller fills in its address and port), or any host running
 * `iperf3 -s` (give host and port).
 *
 * Configuration:
 *   target_agent | host  the server
 *   port        default: the target agent's advertised iperf3 port, else 5201
 *   duration    seconds (default 10)
 *   protocol    tcp | udp (default tcp)
 *   streams     parallel streams, 1..64 (default 1)
 *   bitrate     UDP target rate, e.g. 100M (default 100M; UDP only)
 *   direction   upload (client sends) | download (server sends) | bidir (default upload)
 *
 * One iperf3 server serves one test at a time: run tests against the same
 * server in sequential mode.
 */
class IperfNetworkBenchmark implements Benchmark {
    static final String EXECUTABLE = 'iperf3'
    static final int DEFAULT_PORT = 5201
    final String name = 'network'
    final String tool = EXECUTABLE
    NetworkPath path = new NetworkPath()

    @Override
    Map<String, Object> validate(Map<String, Object> configuration, BenchmarkContext context) {
        def p = new Params(configuration, context, ['host', 'port', 'duration', 'protocol', 'streams', 'bitrate', 'direction'], true)
        String host = p.host()
        Integer advertised = Params.asInt(((configuration?.target_services ?: [:]) as Map)?.iperf3?.port)
        p.integer('port', advertised ?: DEFAULT_PORT, 1, 65535)
        p.integer('duration', 10, 1, context.maxDurationSeconds)
        String protocol = p.choice('protocol', 'tcp', ['tcp', 'udp'])
        p.integer('streams', 1, 1, 64)
        if (protocol == 'udp') {
            p.matching('bitrate', '100M', /\d+(\.\d+)?[KMG]?/, 'a bit rate like 100M or 1G')
        } else if (p.has('bitrate')) {
            p.problem('bitrate only applies to protocol udp')
        }
        p.choice('direction', 'upload', ['upload', 'download', 'bidir'])
        p.tool(EXECUTABLE, 'sudo apt install iperf3')
        def c = p.done()
        c.resolvedHost = host
        c
    }

    static Path logFile(BenchmarkContext ctx) {
        ctx.scratchDir.resolve("dbo-iperf3-${(ctx.runId ?: 'run').replaceAll(/[^A-Za-z0-9._-]/, '_')}.json")
    }

    List<String> buildCommand(Map<String, Object> c, BenchmarkContext ctx) {
        List<String> cmd = [EXECUTABLE, '-c', c.resolvedHost as String, '-p', c.port.toString(), '-t', c.duration.toString(),
                            '-P', c.streams.toString(), '-J', '--logfile', logFile(ctx).toString()]
        if (c.protocol == 'udp') cmd += ['-u', '-b', c.bitrate as String]
        if (c.direction == 'download') cmd << '-R'
        if (c.direction == 'bidir') cmd << '--bidir'
        cmd
    }

    @Override
    String detectToolVersion(BenchmarkContext context) {
        def m = context.processRunner.run([EXECUTABLE, '--version'], Duration.ofSeconds(10), context.cancellation).output =~ /iperf\s+(\S+)/
        m.find() ? m.group(1) : null
    }

    @Override
    AdapterOutput execute(BenchmarkContext context, Map<String, Object> c) {
        Files.createDirectories(context.scratchDir)
        Path log = logFile(context)
        def out = new AdapterOutput(command: buildCommand(c, context))
        Map route = path.route(c.resolvedHost as String, context)
        Map<String, Long> before = route.dev ? path.counters(route.dev as String) : [:]
        try {
            def p = context.processRunner.run(out.command,
                Duration.ofSeconds((c.duration as int) + 15 + context.timeoutGraceSeconds), context.cancellation)
            out.exitCode = p.exitCode
            String json = Files.exists(log) ? Files.readString(log) : null
            out.rawOutput = json ?: p.output
            Map doc = null
            try { doc = json ? Json.parse(json) as Map : null } catch (Exception ignored) { }
            out.details = [host: c.resolvedHost, port: c.port, route: route,
                           interface: route.dev ? path.interfaceInfo(route.dev as String) : [:],
                           interface_counter_delta: route.dev ? NetworkPath.delta(before, path.counters(route.dev as String)) : [:]]
            if (doc?.start?.connected) out.details.connection = (doc.start.connected as List)[0]
            if (doc) out.measurements = parse(doc)

            if (p.cancelled) {
                out.status = RunStatus.CANCELLED
                out.errorMessage = 'cancelled while running'
            } else if (p.timedOut) {
                out.status = RunStatus.TIMED_OUT
                out.errorMessage = 'iperf3 did not exit in time and was killed'
            } else if (doc?.error) {
                out.status = RunStatus.FAILED
                out.errorMessage = "iperf3: ${doc.error}${doc.error.toString().contains('busy') ? ' (another test is using that server; run tests against one server sequentially)' : ''}".toString()
            } else if (p.exitCode != 0 || !out.measurements) {
                out.status = RunStatus.FAILED
                out.errorMessage = "iperf3 exited with code ${p.exitCode} and no results".toString()
            }
        } finally {
            Files.deleteIfExists(log)
        }
        out
    }

    static List<Measurement> parse(Map doc) {
        Map end = (doc?.end ?: [:]) as Map
        if (!end) return []
        List<Measurement> m = []
        def add = { String n, Object v, String unit -> if (v != null) m << new Measurement(n, v as double, unit, EXECUTABLE) }
        def mbps = { Object bps -> bps == null ? null : (bps as double) / 1e6d }
        boolean udp = doc.start?.test_start?.protocol == 'UDP'
        if (udp) {
            Map s = (end.sum ?: [:]) as Map
            add('throughput_mbit_per_second', mbps(s.bits_per_second), 'Mbit/s')
            add('jitter_ms', s.jitter_ms, 'ms')
            add('lost_percent', s.lost_percent, '%')
            add('lost_packets', s.lost_packets, 'packets')
            add('packets', s.packets, 'packets')
            add('received_mbit_per_second', mbps(end.sum_received?.bits_per_second), 'Mbit/s')
        } else {
            add('sent_mbit_per_second', mbps(end.sum_sent?.bits_per_second), 'Mbit/s')
            add('received_mbit_per_second', mbps(end.sum_received?.bits_per_second), 'Mbit/s')
            add('retransmits', end.sum_sent?.retransmits, 'segments')
            if (end.sum_sent_bidir_reverse) {
                add('reverse_sent_mbit_per_second', mbps(end.sum_sent_bidir_reverse.bits_per_second), 'Mbit/s')
                add('reverse_received_mbit_per_second', mbps(end.sum_received_bidir_reverse?.bits_per_second), 'Mbit/s')
            }
        }
        add('host_cpu_percent', end.cpu_utilization_percent?.host_total, '%')
        add('remote_cpu_percent', end.cpu_utilization_percent?.remote_total, '%')
        m
    }
}
