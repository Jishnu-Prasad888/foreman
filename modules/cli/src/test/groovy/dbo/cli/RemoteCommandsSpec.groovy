package dbo.cli

import dbo.agent.Agent
import dbo.benchmark.AdapterOutput
import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkRegistry
import dbo.common.Json
import dbo.common.Measurement
import dbo.common.http.JsonHttpClient
import dbo.controller.ControllerServer
import dbo.controller.ControllerState
import spock.lang.Specification
import spock.lang.TempDir
import spock.util.concurrent.PollingConditions

import java.nio.file.Path
import java.time.Clock

class RemoteCommandsSpec extends Specification {

    static class NoopBenchmark implements Benchmark {
        String name = 'noop'
        String tool = 'true'
        Map<String, Object> validate(Map<String, Object> c, BenchmarkContext ctx) { c }
        AdapterOutput execute(BenchmarkContext ctx, Map<String, Object> c) {
            new AdapterOutput(exitCode: 0, measurements: [new Measurement('duration_param', (c.duration ?: 0) as double, 's', 'test')])
        }
    }

    @TempDir
    Path tmp

    ControllerServer server
    Agent agent
    String url
    def outBuf = new ByteArrayOutputStream()
    def errBuf = new ByteArrayOutputStream()

    Main cli(Map<String, String> env) {
        outBuf.reset(); errBuf.reset()
        new Main(Main.defaultRegistry(), new PrintStream(outBuf, true), new PrintStream(errBuf, true), env)
    }

    def setup() {
        server = new ControllerServer(new ControllerState(Clock.systemUTC(), 100), new InetSocketAddress('127.0.0.1', 0), 'secret').start()
        url = "http://127.0.0.1:${server.port}"
        agent = new Agent('node-1', new JsonHttpClient(url, 'secret'), new BenchmarkRegistry().register(new NoopBenchmark())).start()
        new PollingConditions(timeout: 5).eventually { assert agent.registered }
    }

    def cleanup() {
        agent?.stop()
        server?.stop()
    }

    def "lists agents"() {
        when:
        int code = cli([DBO_TOKEN: 'secret', DBO_CONTROLLER: url]).run(['remote', 'agents'])

        then:
        code == 0
        outBuf.toString().readLines()[0].startsWith('AGENT')
        outBuf.toString().contains('node-1')
        outBuf.toString().contains('ONLINE')
    }

    def "submits a run, waits, and writes the result"() {
        given:
        def file = tmp.resolve('r.json')

        when:
        def main = cli([DBO_TOKEN: 'secret'])
        int code = main.run(['remote', 'run', 'noop', '--controller', url, '--agent', 'node-1',
                             '--duration', '7', '--no-metrics', '--wait', '--output', file.toString()])

        then:
        code == 0
        errBuf.toString().contains('COMPLETED')
        with(Json.parse(java.nio.file.Files.readString(file)) as Map) {
            agent_id == 'node-1'
            measurements.duration_param.value == 7
            benchmark.parameters == [duration: '7']
        }

        when: 'the run shows up in the run list'
        cli([DBO_TOKEN: 'secret', DBO_CONTROLLER: url]).run(['remote', 'runs'])

        then:
        outBuf.toString().contains('COMPLETED')
    }

    def "a wrong token is reported"() {
        expect:
        cli([DBO_TOKEN: 'wrong', DBO_CONTROLLER: url]).run(['remote', 'agents']) == Main.EXIT_RUN_FAILED
        errBuf.toString().contains('401')
    }

    def "an unreachable controller is reported"() {
        expect:
        cli([DBO_TOKEN: 'secret']).run(['remote', 'agents', '--controller', 'http://127.0.0.1:1']) == Main.EXIT_RUN_FAILED
        errBuf.toString().contains('cannot reach controller')
    }

    def "the controller refuses to start without a token"() {
        expect:
        cli([:]).run(['controller']) == Main.EXIT_USAGE
        errBuf.toString().contains('DBO_TOKEN')
    }

    def "a missing token file is a usage error"() {
        expect:
        cli([:]).run(['remote', 'agents', '--token-file', '/nonexistent']) == Main.EXIT_USAGE
    }
}
