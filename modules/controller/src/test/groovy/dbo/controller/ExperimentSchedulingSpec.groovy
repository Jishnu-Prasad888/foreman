package dbo.controller

import spock.lang.Specification

import java.time.Instant

class ExperimentSchedulingSpec extends Specification {

    def clock = new ControllerStateSpec.MutableClock()
    def state = new ControllerState(clock, 1000)

    def setup() {
        ['a', 'b'].each { state.register([agent_id: it, session_id: "s-${it}".toString()]) }
    }

    Map hb(String agent, Map extra = [:]) {
        state.heartbeat([agent_id: agent, session_id: "s-${agent}".toString()] + extra)
    }

    void complete(String agent, String runId, String status = 'COMPLETED') {
        state.acceptResult([agent_id: agent, session_id: "s-${agent}".toString(), result: [run_id: runId, status: status]])
    }

    List<Map> runsOf(Map exp) { state.getExperiment(exp.experiment_id).runs }

    def "parallel mode releases one round per repetition"() {
        when:
        def exp = state.createExperiment([name: 'cmp', benchmark: 'cpu', targets: ['a', 'b'], repetitions: 2, mode: 'parallel'])

        then:
        exp.rounds_total == 2
        runsOf(exp)*.state == ['QUEUED', 'QUEUED', 'PENDING', 'PENDING']

        when: 'both agents pick up round 0'
        def ra = hb('a').assignments
        def rb = hb('b').assignments

        then:
        ra.size() == 1 && rb.size() == 1
        ra[0].experiment_id == exp.experiment_id
        !ra[0].synchronized

        when: 'only one finishes'
        complete('a', ra[0].run_id)
        state.tick()

        then: 'round 1 waits for the whole round'
        hb('a').assignments.empty

        when:
        complete('b', rb[0].run_id)
        state.tick()

        then:
        runsOf(exp)*.state == ['COMPLETED', 'COMPLETED', 'QUEUED', 'QUEUED']
        state.getExperiment(exp.experiment_id).current_round == 1
    }

    def "sequential mode runs one agent at a time"() {
        when:
        def exp = state.createExperiment([benchmark: 'cpu', targets: ['a', 'b'], repetitions: 2, mode: 'sequential'])
        def a1 = hb('a').assignments

        then:
        exp.rounds_total == 4
        a1.size() == 1
        hb('b').assignments.empty

        when:
        complete('a', a1[0].run_id)
        state.tick()

        then:
        hb('b').assignments.size() == 1
        hb('a').assignments.empty
    }

    def "cooldown separates rounds"() {
        given:
        def exp = state.createExperiment([benchmark: 'cpu', targets: ['a'], repetitions: 2, cooldown_seconds: 30])
        complete('a', hb('a').assignments[0].run_id)

        when:
        state.tick()
        clock.advance(29_000)
        state.tick()

        then:
        hb('a').assignments.empty

        when:
        clock.advance(1_000)
        state.tick()

        then:
        hb('a').assignments.size() == 1
    }

    def "an experiment finishes as COMPLETED, PARTIAL or FAILED"() {
        given:
        def exp = state.createExperiment([benchmark: 'cpu', targets: ['a', 'b']])
        complete('a', hb('a').assignments[0].run_id, statusA)
        complete('b', hb('b').assignments[0].run_id, statusB)

        when:
        state.tick()

        then:
        state.getExperiment(exp.experiment_id).state == expected
        state.listExperiments()[0].runs_completed == completed

        where:
        statusA     | statusB     | expected    | completed
        'COMPLETED' | 'COMPLETED' | 'COMPLETED' | 2
        'COMPLETED' | 'FAILED'    | 'PARTIAL'   | 1
        'FAILED'    | 'TIMED_OUT' | 'FAILED'    | 0
    }

    def "synchronized mode schedules a common start once every agent is ready"() {
        given:
        state.startLeadMs = 3000
        def exp = state.createExperiment([benchmark: 'cpu', targets: ['a', 'b'], mode: 'synchronized'])
        String ra = hb('a').assignments[0].run_id
        String rb = hb('b').assignments[0].run_id

        expect: 'assignments ask agents to prepare and wait'
        runsOf(exp).every { it.synchronized }

        when: 'one agent is ready'
        state.reportStatus([agent_id: 'a', session_id: 's-a', run_id: ra, state: 'READY'])
        state.tick()

        then: 'no start time yet'
        hb('a').start.empty

        when: 'the other reports ready through its heartbeat'
        hb('b', [ready_runs: [rb]])
        state.tick()
        def startA = hb('a').start
        def startB = hb('b').start

        then: 'both get the same start time, lead ms ahead'
        startA == [[run_id: ra, start_at: clock.now.plusMillis(3000).toString()]]
        startB[0].start_at == startA[0].start_at
        runsOf(exp)*.state == ['READY', 'READY']

        when: 'agents start'
        hb('a', [active_run: ra])

        then:
        hb('a').start.empty
        state.getRun(ra).state == 'RUNNING'
    }

    def "an agent that is not ready in time is dropped from the round"() {
        given:
        def exp = state.createExperiment([benchmark: 'cpu', targets: ['a', 'b'], mode: 'synchronized', prepare_timeout_seconds: 10])
        String ra = hb('a').assignments[0].run_id
        String rb = hb('b').assignments[0].run_id
        hb('a', [ready_runs: [ra]])

        when:
        clock.advance(10_000)
        state.tick()

        then:
        hb('a').start*.run_id == [ra]
        hb('b').cancel == [rb]
        state.getRun(rb).error_message.startsWith('not ready within 10s')

        when: 'the dropped agent acknowledges the cancel'
        complete('b', rb, 'CANCELLED')

        then: 'the controller keeps its own reason'
        state.getRun(rb).error_message.startsWith('not ready within 10s')
    }

    def "runs of an agent that goes offline fail instead of blocking the experiment"() {
        given:
        def exp = state.createExperiment([benchmark: 'cpu', targets: ['a', 'b'], repetitions: 2])
        String ra = hb('a').assignments[0].run_id
        String rb = hb('b').assignments[0].run_id

        when: 'b goes silent; a keeps heartbeating and finishes'
        complete('a', ra)
        (1..13).each { clock.advance(1000); hb('a'); state.tick() }

        then:
        state.agentStatus('b') == AgentStatus.OFFLINE
        state.getRun(rb).state == 'FAILED'
        state.getRun(rb).error_message.startsWith('agent offline')

        and: 'the next round was released; its run on b fails too while b stays offline'
        state.getExperiment(exp.experiment_id).current_round == 1
        runsOf(exp).findAll { it.round == 1 && it.agent_id == 'b' }*.state == ['FAILED']

        when: 'b comes back and delivers its late result for round 0'
        complete('b', rb)

        then: 'the real outcome wins'
        state.getRun(rb).state == 'COMPLETED'
    }

    def "cancelling an experiment cancels pending and running runs"() {
        given:
        def exp = state.createExperiment([benchmark: 'cpu', targets: ['a', 'b'], repetitions: 3])
        String ra = hb('a').assignments[0].run_id

        when:
        def cancelled = state.cancelExperiment(exp.experiment_id)

        then:
        cancelled.state == 'CANCELLED'
        hb('a').cancel == [ra]
        cancelled.runs.count { it.state == 'CANCELLED' } == 5
    }

    def "rejects invalid experiments"() {
        when:
        state.createExperiment([benchmark: 'cpu'] + payload)

        then:
        def e = thrown(ApiException)
        e.status == status
        e.message.contains(message)

        where:
        payload                                       | status | message
        [targets: []]                                 | 400    | 'targets'
        [targets: ['a', 'ghost']]                     | 404    | "unknown agent 'ghost'"
        [targets: ['a', 'a']]                         | 400    | 'duplicates'
        [targets: ['a'], mode: 'random']              | 400    | 'mode'
        [targets: ['a'], repetitions: 0]              | 400    | 'repetitions'
        [targets: ['a'], repetitions: 1.5]            | 400    | 'repetitions'
        [targets: ['a'], cooldown_seconds: -1]        | 400    | 'cooldown_seconds'
        [targets: ['a', 'b'], repetitions: 100, name: 'x y'] | 400 | 'name'
    }

    def "report summarizes completed runs per agent"() {
        given:
        def exp = state.createExperiment([benchmark: 'cpu', targets: ['a', 'b']])
        ['a': 1000d, 'b': 2000d].each { agent, ops ->
            String id = hb(agent).assignments[0].run_id
            state.acceptResult([agent_id: agent, session_id: "s-${agent}".toString(), result: [
                run_id: id, status: 'COMPLETED', benchmark: [tool_version: '1'], environment: [:],
                measurements: [ops: [value: ops, unit: 'ops/s']]]])
        }
        state.tick()

        when:
        def report = state.experimentReport(exp.experiment_id)

        then:
        report.experiment.state == 'COMPLETED'
        report.comparison.find { it.metric == 'ops' }.agents.b.relative_to_first == 2d
    }
}
