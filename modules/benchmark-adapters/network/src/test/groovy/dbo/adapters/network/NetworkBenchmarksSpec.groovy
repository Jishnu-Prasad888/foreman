package dbo.adapters.network

import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkValidationException
import dbo.benchmark.testing.ScriptedProcessRunner
import dbo.common.Json
import dbo.common.RunStatus
import dbo.metrics.SystemFiles
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class NetworkBenchmarksSpec extends Specification {

    @TempDir
    Path tmp

    def runner = new ScriptedProcessRunner('iperf3', 'ping', 'ip')
    BenchmarkContext ctx
    def iperf = new IperfNetworkBenchmark()
    def ping = new PingLatencyBenchmark()

    def setup() {
        ctx = new BenchmarkContext(processRunner: runner, runId: 'run-9', scratchDir: tmp.resolve('scratch'))
        Path sys = tmp.resolve('sys')
        write(sys, 'sys/class/net/eth0/operstate', 'up')
        write(sys, 'sys/class/net/eth0/speed', '1000')
        write(sys, 'sys/class/net/eth0/duplex', 'full')
        write(sys, 'sys/class/net/eth0/mtu', '1500')
        write(sys, 'sys/class/net/eth0/device/vendor', '0x14e4')
        write(sys, 'sys/class/net/eth0/statistics/rx_errors', '3')
        write(sys, 'sys/class/net/eth0/statistics/tx_dropped', '0')
        iperf.path = new NetworkPath(new SystemFiles(sys))
        ping.path = iperf.path
    }

    static void write(Path root, String rel, String content) {
        Path p = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, content)
    }

    static String fixture(String n) { NetworkBenchmarksSpec.getResource("/${n}").text }

    def "parses TCP results"() {
        when:
        def m = IperfNetworkBenchmark.parse(Json.parse(fixture('iperf3-tcp.json')) as Map).collectEntries { [it.name, it.value] }

        then:
        Math.abs(m.sent_mbit_per_second - 126964.405d) < 0.01
        m.received_mbit_per_second > 0
        m.retransmits == 1d
        m.containsKey('host_cpu_percent')
        !m.containsKey('jitter_ms')
    }

    def "parses UDP results"() {
        when:
        def m = IperfNetworkBenchmark.parse(Json.parse(fixture('iperf3-udp.json')) as Map).collectEntries { [it.name, it.value] }

        then:
        Math.abs(m.throughput_mbit_per_second - 100.107d) < 0.01
        m.jitter_ms > 0
        m.lost_percent == 0d
        m.packets == 382d
    }

    def "port comes from the target agent's advertised service, then the default"() {
        expect:
        iperf.validate([target_agent: 'srv', target_host: '10.0.0.5', target_services: [iperf3: [port: 5301]]], ctx).with {
            resolvedHost == '10.0.0.5' && port == 5301 && target_agent == 'srv'
        }
        iperf.validate([host: '10.0.0.7'], ctx).port == 5201
        iperf.validate([host: '10.0.0.7', port: 6000, target_services: [iperf3: [port: 5301]]], ctx).port == 6000
    }

    def "builds iperf3 commands"() {
        when:
        def c = iperf.validate([host: 'pi5.local', protocol: 'udp', bitrate: '500M', streams: 4, direction: 'download', duration: 5], ctx)

        then:
        iperf.buildCommand(c, ctx) == ['iperf3', '-c', 'pi5.local', '-p', '5201', '-t', '5', '-P', '4', '-J',
                                       '--logfile', tmp.resolve('scratch/dbo-iperf3-run-9.json').toString(), '-u', '-b', '500M', '-R']
    }

    def "rejects bad network configuration: #cfg"() {
        when:
        iperf.validate(cfg, ctx)

        then:
        def e = thrown(BenchmarkValidationException)
        e.problems.any { it.contains(expected) }

        where:
        cfg                                     | expected
        [:]                                     | 'host (or target_agent) is required'
        [target_agent: 'srv']                   | 'was not resolved'
        [host: 'bad host; rm -rf']              | 'hostname or IP'
        [host: 'x', bitrate: '10M']             | 'only applies to protocol udp'
        [host: 'x', protocol: 'sctp']           | 'protocol'
        [host: 'x', streams: 65]                | 'streams'
    }

    def "a run records the path and fails cleanly when the server is unreachable"() {
        given:
        runner.handler = { List<String> cmd ->
            if (cmd[0] == 'ip') return ScriptedProcessRunner.ok('10.0.0.5 dev eth0 src 10.0.0.2 uid 1000 \\    cache \n')
            Files.writeString(Path.of(cmd[cmd.indexOf('--logfile') + 1]), fixture(serverUp ? 'iperf3-tcp.json' : 'iperf3-refused.json'))
            ScriptedProcessRunner.exit(serverUp ? 0 : 1, '')
        }

        when:
        def out = iperf.execute(ctx, iperf.validate([host: '10.0.0.5', duration: 1], ctx))

        then:
        out.status == status
        out.details.route == [dev: 'eth0', src: '10.0.0.2']
        out.details.interface.speed_mbps == 1000
        out.details.interface.duplex == 'full'
        out.details.interface.type == 'physical'
        out.details.interface_counter_delta.rx_errors == 0
        (out.errorMessage ?: '').contains(error)
        !Files.exists(IperfNetworkBenchmark.logFile(ctx))

        where:
        serverUp | status              | error
        true     | RunStatus.COMPLETED | ''
        false    | RunStatus.FAILED    | 'unable to connect to server'
    }

    def "parses ping summaries"() {
        when:
        def ok = PingLatencyBenchmark.parse(fixture('ping-ok.txt')).collectEntries { [it.name, it.value] }
        def lost = PingLatencyBenchmark.parse(fixture('ping-loss.txt')).collectEntries { [it.name, it.value] }

        then:
        ok == [packets_transmitted: 5d, packets_received: 5d, packet_loss_percent: 0d,
               rtt_min_ms: 0.034d, rtt_avg_ms: 0.046d, rtt_max_ms: 0.060d, jitter_mdev_ms: 0.010d]
        lost == [packets_transmitted: 2d, packets_received: 0d, packet_loss_percent: 100d]
    }

    def "total loss completes with a warning; a bad host fails"() {
        given:
        runner.handler = { List<String> cmd -> cmd[0] == 'ip' ? ScriptedProcessRunner.ok('') : ScriptedProcessRunner.exit(code, output) }

        when:
        def out = ping.execute(ctx, ping.validate([host: '192.0.2.1', count: 2], ctx))

        then:
        out.status == status
        out.warnings == warnings

        where:
        code | output                                            | status              | warnings
        1    | fixture('ping-loss.txt')                          | RunStatus.COMPLETED | ['no replies from 192.0.2.1']
        2    | 'ping: nosuchhost: Name or service not known\n'   | RunStatus.FAILED    | []
    }

    def "ping validation"() {
        expect:
        ping.buildCommand(ping.validate([host: 'h', count: 5, interval: '0.5'], ctx)) ==
            ['ping', '-n', '-q', '-c', '5', '-i', '0.5', '-s', '56', '-W', '1', 'h']

        when:
        ping.validate([host: 'h', interval: 0.01], ctx)

        then:
        def e = thrown(BenchmarkValidationException)
        e.problems.any { it.startsWith('interval') }
    }

    def "parses routes"() {
        expect:
        NetworkPath.parseRoute('192.168.1.10 via 192.168.1.1 dev wlan0 src 192.168.1.20 uid 1000') ==
            [dev: 'wlan0', src: '192.168.1.20', via: '192.168.1.1']
    }
}
