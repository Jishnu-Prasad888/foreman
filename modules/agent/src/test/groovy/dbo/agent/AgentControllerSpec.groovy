package dbo.agent

import dbo.benchmark.AdapterOutput
import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkRegistry
import dbo.benchmark.BenchmarkValidationException
import dbo.common.Measurement
import dbo.common.RunStatus
import dbo.common.http.JsonHttpClient
import dbo.controller.ControllerServer
import dbo.controller.ControllerState
import dbo.controller.store.JdbcStore
import spock.lang.Specification
import spock.lang.TempDir
import spock.util.concurrent.PollingConditions

import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration

/** End-to-end over real HTTP: controller and agent in one JVM, a real child process as the workload. */
class AgentControllerSpec extends Specification {

    /** Runs `sleep <seconds>` so cancellation exercises a real process. */
    static class SleepBenchmark implements Benchmark {
        String name = 'sleep'
        String tool = 'sleep'

        Map<String, Object> validate(Map<String, Object> c, BenchmarkContext ctx) {
            if (!(c.seconds instanceof Number) || c.seconds < 0) throw new BenchmarkValidationException(['seconds must be >= 0'])
            c
        }

        String detectToolVersion(BenchmarkContext ctx) { 'test-1.0' }

        AdapterOutput execute(BenchmarkContext ctx, Map<String, Object> c) {
            def p = ctx.processRunner.run(['sleep', c.seconds.toString()], Duration.ofSeconds(60), ctx.cancellation)
            new AdapterOutput(command: ['sleep', c.seconds.toString()], exitCode: p.exitCode,
                status: p.cancelled ? RunStatus.CANCELLED : RunStatus.COMPLETED,
                measurements: [new Measurement('slept_seconds', c.seconds as double, 's', 'test')])
        }
    }

    static final String TOKEN = 'test-token'

    @TempDir
    Path dataDir

    ControllerServer server
    JdbcStore store
    Agent agent
    JsonHttpClient user
    def conditions = new PollingConditions(timeout: 10, delay: 0.05)

    def setup() {
        store = JdbcStore.sqlite(dataDir.resolve('dbo.db'))
        def state = new ControllerState(Clock.systemUTC(), 100, store)
        server = new ControllerServer(state, new InetSocketAddress('127.0.0.1', 0), TOKEN).start()
        String url = "http://127.0.0.1:${server.port}"
        user = new JsonHttpClient(url, TOKEN)
        agent = new Agent('node-1', new JsonHttpClient(url, TOKEN), new BenchmarkRegistry().register(new SleepBenchmark()))
        agent.start()
        conditions.eventually { assert agent.registered }
    }

    def cleanup() {
        agent?.stop()
        server?.stop()
        store?.close()
    }

    Map awaitState(String runId, List<String> states) {
        Map run = null
        conditions.eventually {
            run = user.get("/api/runs/${runId}").body as Map
            assert run.state in states
        }
        run
    }

    def "a run submitted to the controller executes on the agent and its result comes back"() {
        when:
        def submitted = user.post('/api/runs', [agent_id: 'node-1', benchmark: 'sleep', parameters: [seconds: 0],
                                                sample_interval_ms: null]).body
        def run = awaitState(submitted.run_id, ['COMPLETED'])

        then:
        run.result.run_id == submitted.run_id
        run.result.agent_id == 'node-1'
        run.result.measurements.slept_seconds.value == 0
        run.result.environment.hostname
        store.findRun(submitted.run_id).result.measurements.slept_seconds.value == 0

        and: 'the agent advertised itself'
        def agents = user.get('/api/agents').body.agents
        agents*.agent_id == ['node-1']
        agents[0].status == 'ONLINE'
        agents[0].info.capabilities == ['sleep']
        agents[0].info.cpu.cores > 0
    }

    def "cancelling a running run kills its process"() {
        given:
        def id = user.post('/api/runs', [agent_id: 'node-1', benchmark: 'sleep', parameters: [seconds: 30],
                                         sample_interval_ms: null]).body.run_id
        awaitState(id, ['RUNNING'])

        when:
        long t0 = System.nanoTime()
        user.post("/api/runs/${id}/cancel", [:])
        def run = awaitState(id, ['CANCELLED'])

        then:
        run.result.status == 'CANCELLED'
        (System.nanoTime() - t0) < 5_000_000_000L
    }

    def "invalid parameters fail the run on the agent with the validation message"() {
        when:
        def id = user.post('/api/runs', [agent_id: 'node-1', benchmark: 'sleep', parameters: [seconds: -1]]).body.run_id
        def run = awaitState(id, ['FAILED'])

        then:
        run.error_message.contains('seconds must be >= 0')
    }

    def "a benchmark the agent does not have fails cleanly"() {
        when:
        def id = user.post('/api/runs', [agent_id: 'node-1', benchmark: 'gpu']).body.run_id

        then:
        awaitState(id, ['FAILED']).error_message.contains("unknown benchmark 'gpu'")
    }

    def "runs on one agent execute one at a time"() {
        when:
        def ids = (1..3).collect {
            user.post('/api/runs', [agent_id: 'node-1', benchmark: 'sleep', parameters: [seconds: 0.3],
                                    sample_interval_ms: null]).body.run_id
        }
        def runs = ids.collect { awaitState(it, ['COMPLETED']) }

        then: 'each started after the previous finished'
        (0..1).every { i -> runs[i + 1].result.execution.started_at >= runs[i].result.execution.finished_at }
    }

    def "requests without the token are rejected"() {
        given:
        def anon = new JsonHttpClient("http://127.0.0.1:${server.port}", null)
        def wrong = new JsonHttpClient("http://127.0.0.1:${server.port}", 'nope')

        expect:
        anon.get('/api/agents').status == 401
        wrong.post('/api/agent/register', [agent_id: 'evil', session_id: 'x']).status == 401
    }

    def "unknown endpoints and methods get JSON errors"() {
        expect:
        user.get('/api/nope').status == 404
        user.get('/api/runs/x/cancel').status == 405
        user.post('/api/runs', [agent_id: 'ghost', benchmark: 'cpu']).error == "unknown agent 'ghost'"
    }
}
