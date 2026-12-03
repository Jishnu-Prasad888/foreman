package dbo.agent

import dbo.benchmark.BenchmarkRegistry
import dbo.common.http.JsonHttpClient
import dbo.controller.ControllerServer
import dbo.controller.ControllerState
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Two agents and a controller over real HTTP, running multi-agent experiments. */
class ExperimentIntegrationSpec extends Specification {

    ControllerServer server
    JsonHttpClient user
    Map<String, Agent> agents = [:]
    def conditions = new PollingConditions(timeout: 20, delay: 0.1)

    def setup() {
        server = new ControllerServer(new ControllerState(Clock.systemUTC(), 100), new InetSocketAddress('127.0.0.1', 0), 't').start()
        String url = "http://127.0.0.1:${server.port}"
        user = new JsonHttpClient(url, 't')
        ['node-a', 'node-b'].each { id ->
            agents[id] = new Agent(id, new JsonHttpClient(url, 't'),
                new BenchmarkRegistry().register(new AgentControllerSpec.SleepBenchmark())).start()
        }
        conditions.eventually { assert agents.values().every { it.registered } }
    }

    def cleanup() {
        agents.values()*.stop()
        server?.stop()
    }

    Map awaitExperiment(String id) {
        Map exp = null
        conditions.eventually {
            exp = user.get("/api/experiments/${id}").body as Map
            assert exp.state in ['COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED']
        }
        exp
    }

    def "a synchronized experiment starts both agents together and reports the spread"() {
        when:
        def exp = user.post('/api/experiments', [
            name: 'sync-test', benchmark: 'sleep', parameters: [seconds: 0.2], targets: ['node-a', 'node-b'],
            mode: 'synchronized', repetitions: 2, sample_interval_ms: null]).body
        def done = awaitExperiment(exp.experiment_id)
        def results = done.runs.collect { user.get("/api/runs/${it.run_id}").body.result }

        then:
        done.state == 'COMPLETED'
        results.size() == 4
        results.every { it.synchronization.scheduled_start_at && it.synchronization.actual_start_at }

        and: 'each round has one scheduled start shared by both agents'
        done.runs.groupBy { it.round }.every { round, rs -> rs*.scheduled_start_at.unique().size() == 1 }

        and: 'agents on one machine start within a few milliseconds of the target'
        results.every { Math.abs(it.synchronization.start_error_ms as double) < 25 }

        when:
        def report = user.get("/api/experiments/${exp.experiment_id}/report").body

        then:
        report.agents*.agent_id == ['node-a', 'node-b']
        report.agents.every { it.runs_completed == 2 }
        report.comparison.find { it.metric == 'slept_seconds' }.agents.'node-b'.relative_to_first == 1
        report.synchronization.rounds.size() == 2
        report.synchronization.start_spread_ms.max < 25
    }

    def "parallel experiment rounds run concurrently across agents and in order"() {
        when:
        def exp = user.post('/api/experiments', [
            benchmark: 'sleep', parameters: [seconds: 0.5], targets: ['node-a', 'node-b'],
            mode: 'parallel', repetitions: 2, sample_interval_ms: null]).body
        def done = awaitExperiment(exp.experiment_id)
        def results = done.runs.collect { user.get("/api/runs/${it.run_id}").body.result }
        def r0 = results.findAll { it.run_id in done.runs.findAll { it.round == 0 }*.run_id }
        def r1 = results.findAll { it.run_id in done.runs.findAll { it.round == 1 }*.run_id }

        then:
        done.state == 'COMPLETED'
        and: 'round 0 runs overlap'
        Instant.parse(r0[0].execution.started_at) < Instant.parse(r0[1].execution.finished_at)
        Instant.parse(r0[1].execution.started_at) < Instant.parse(r0[0].execution.finished_at)
        and: 'round 1 starts after round 0 ends'
        r1.every { b -> r0.every { a -> Instant.parse(b.execution.started_at) >= Instant.parse(a.execution.finished_at) } }
    }

    def "an agent that disappears fails its runs and the experiment finishes PARTIAL"() {
        given:
        agents['node-b'].stop()

        when:
        def exp = user.post('/api/experiments', [
            benchmark: 'sleep', parameters: [seconds: 0.1], targets: ['node-a', 'node-b'],
            mode: 'synchronized', repetitions: 1, prepare_timeout_seconds: 5, sample_interval_ms: null]).body
        def done = awaitExperiment(exp.experiment_id)

        then:
        done.state == 'PARTIAL'
        done.runs.find { it.agent_id == 'node-a' }.state == 'COMPLETED'
        done.runs.find { it.agent_id == 'node-b' }.state == 'FAILED'
        done.runs.find { it.agent_id == 'node-b' }.error_message.startsWith('agent offline')
    }

    def "cancelling a running experiment stops its workload"() {
        given:
        def exp = user.post('/api/experiments', [
            benchmark: 'sleep', parameters: [seconds: 30], targets: ['node-a', 'node-b'],
            mode: 'parallel', repetitions: 3, sample_interval_ms: null]).body
        conditions.eventually {
            assert user.get("/api/experiments/${exp.experiment_id}").body.runs.count { it.state == 'RUNNING' } == 2
        }

        when:
        long t0 = System.nanoTime()
        user.post("/api/experiments/${exp.experiment_id}/cancel", [:])

        then:
        conditions.eventually {
            def runs = user.get("/api/experiments/${exp.experiment_id}").body.runs
            assert runs.every { it.state == 'CANCELLED' }
        }
        Duration.ofNanos(System.nanoTime() - t0).seconds < 10
    }
}
