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
import dbo.controller.store.JdbcStore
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
        String detectToolVersion(BenchmarkContext ctx) { 'test-1.0' }

        AdapterOutput execute(BenchmarkContext ctx, Map<String, Object> c) {
            new AdapterOutput(exitCode: 0, measurements: [new Measurement('duration_param', (c.duration ?: 0) as double, 's', 'test')])
        }
    }

    @TempDir
    Path tmp

    ControllerServer server
    JdbcStore store
    Agent agent
    Agent agent2
    String url
    def outBuf = new ByteArrayOutputStream()
    def errBuf = new ByteArrayOutputStream()

    Main cli(Map<String, String> env) {
        outBuf.reset(); errBuf.reset()
        new Main(Main.defaultRegistry(), new PrintStream(outBuf, true), new PrintStream(errBuf, true), env)
    }

    def setup() {
        store = JdbcStore.sqlite(tmp.resolve('dbo.db'))
        server = new ControllerServer(new ControllerState(Clock.systemUTC(), 100, store), new InetSocketAddress('127.0.0.1', 0), 'secret').start()
        url = "http://127.0.0.1:${server.port}"
        agent = new Agent('node-1', new JsonHttpClient(url, 'secret'), new BenchmarkRegistry().register(new NoopBenchmark())).start()
        agent2 = new Agent('node-2', new JsonHttpClient(url, 'secret'), new BenchmarkRegistry().register(new NoopBenchmark())).start()
        new PollingConditions(timeout: 5).eventually { assert agent.registered && agent2.registered }
    }

    def cleanup() {
        agent?.stop()
        agent2?.stop()
        server?.stop()
        store?.close()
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

    def "runs a synchronized experiment from flags and prints a comparison report"() {
        when:
        int code = cli([DBO_TOKEN: 'secret', DBO_CONTROLLER: url]).run(
            ['remote', 'experiment', 'run', 'noop', '--agents', 'node-1,node-2', '--mode', 'synchronized',
             '--repetitions', '2', '--duration', '3', '--no-metrics', '--wait'])
        String out = outBuf.toString()

        then:
        code == 0
        out.readLines()[0] ==~ /exp-\S+/
        out.contains('Comparison')
        out.contains('duration_param')
        out.contains('node-2/node-1')
        out.contains('1.00x')
        out.contains('Start synchronization')
        errBuf.toString().contains('COMPLETED')
    }

    def "runs an experiment from a DSL file and exports CSV"() {
        given:
        def file = tmp.resolve('exp.groovy')
        java.nio.file.Files.writeString(file, '''
            experiment("dsl-test") {
                benchmark { type = "noop"; duration = 4 }
                targets { agent("node-1"); agent("node-2") }
                execution { mode = "parallel"; repetitions = 2 }
                metrics { sampleInterval = 100 }
            }
        ''')
        def csv = tmp.resolve('r.csv')

        when:
        int code = cli([DBO_TOKEN: 'secret', DBO_CONTROLLER: url]).run(
            ['remote', 'experiment', 'run', '--file', file.toString(), '--no-metrics', '--wait', '--format', 'csv',
             '--output', csv.toString()])
        def lines = java.nio.file.Files.readAllLines(csv)

        then:
        code == 0
        lines[0].startsWith('experiment_id,round,repetition,agent_id')
        lines.size() == 1 + 4
        lines.drop(1).every { it.contains(',duration_param,4.0,s') }

        when: 'the experiment is listed with its name'
        cli([DBO_TOKEN: 'secret', DBO_CONTROLLER: url]).run(['remote', 'experiments'])

        then:
        outBuf.toString().contains('dsl-test')
        outBuf.toString().contains('COMPLETED')
    }

    def "a DSL mistake is a usage error that names the problem"() {
        given:
        def file = tmp.resolve('bad.groovy')
        java.nio.file.Files.writeString(file, 'experiment("x") { benchmark { type = "noop"; duraton = 4 }; targets { agent("node-1") } }')

        expect:
        cli([DBO_TOKEN: 'secret', DBO_CONTROLLER: url]).run(['remote', 'experiment', 'run', '--file', file.toString()]) == Main.EXIT_USAGE
        errBuf.toString().contains("unknown setting 'duraton'")
    }

    def "the example experiment files parse"() {
        given:
        def dir = java.nio.file.Paths.get(System.getProperty('user.dir')).resolve('../../experiments').normalize()

        def files = java.nio.file.Files.list(dir).filter { it.toString().endsWith('.groovy') }.toList()

        expect:
        files.size() >= 5
        files.every { f ->
            def p = dbo.dsl.ExperimentDsl.parse(java.nio.file.Files.readString(f), f.fileName.toString())
            p.benchmark in Main.defaultRegistry().all()*.name && p.targets.size() == 2
        }
    }

    def "history, compare and filtered runs come from the database"() {
        given:
        def env = [DBO_TOKEN: 'secret', DBO_CONTROLLER: url]
        [5, 7].each { d ->
            assert cli(env).run(['remote', 'experiment', 'run', 'noop', '--agents', 'node-1,node-2', '-p', "duration=${d}".toString(),
                                 '-r', '2', '--no-metrics', '--wait']) == 0
        }

        when:
        int code = cli(env).run(['remote', 'compare', 'noop', '--agents', 'node-1,node-2'])
        String text = outBuf.toString()

        then:
        code == 0
        text.contains('over 8 completed run(s)')
        text.contains('Parameters [duration:5]')
        text.contains('node-2/node-1')

        when:
        code = cli(env).run(['remote', 'compare', 'noop', '--agents', 'node-1,node-2', '--format', 'csv'])
        def csv = outBuf.toString().readLines()

        then:
        code == 0
        csv[0] == 'benchmark,parameters,metric,unit,agent_id,n,mean,stddev,relative_to_first'
        csv.count { it.contains('duration_param') } == 4

        when:
        code = cli(env).run(['remote', 'history', 'noop', '--metric', 'duration_param', '--agent', 'node-2', '--format', 'csv'])
        def hist = outBuf.toString().readLines()

        then:
        code == 0
        hist.size() == 5
        hist.drop(1).every { it.contains(',node-2,noop,duration_param,') && it.contains('test-1.0') }

        when:
        code = cli(env).run(['remote', 'runs', '--agent', 'node-1', '--limit', '3'])

        then:
        code == 0
        outBuf.toString().readLines().size() == 4

        when:
        code = cli(env).run(['remote', 'metrics', 'noop'])

        then:
        code == 0
        outBuf.toString().trim() == 'duration_param'
    }
}
