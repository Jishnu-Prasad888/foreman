package dbo.controller

import spock.lang.Specification

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ControllerStateSpec extends Specification {

    static class MutableClock extends Clock {
        Instant now = Instant.parse('2026-11-27T10:00:00Z')
        ZoneOffset getZone() { ZoneOffset.UTC }
        Clock withZone(java.time.ZoneId z) { this }
        Instant instant() { now }
        void advance(long ms) { now = now.plusMillis(ms) }
    }

    def clock = new MutableClock()
    def state = new ControllerState(clock, 1000)

    def register(String id = 'rpi5', String session = 's1') {
        state.register([agent_id: id, session_id: session, architecture: 'aarch64'])
    }

    def hb(String id = 'rpi5', String session = 's1', List known = []) {
        state.heartbeat([agent_id: id, session_id: session, known_runs: known])
    }

    def result(String runId, String status = 'COMPLETED', String id = 'rpi5', String session = 's1') {
        state.acceptResult([agent_id: id, session_id: session, run_id: runId,
                            result: [run_id: runId, status: status,
                                     execution: [started_at: '2026-11-27T10:00:01Z', finished_at: '2026-11-27T10:01:01Z']]])
    }

    def "registration returns the heartbeat interval and stores agent info"() {
        expect:
        register().heartbeat_interval_ms == 1000
        state.listAgents()[0].info.architecture == 'aarch64'
        state.listAgents()[0].status == 'ONLINE'
    }

    def "agent status degrades from ONLINE to STALE to OFFLINE"() {
        given:
        register()

        expect:
        state.agentStatus('rpi5') == AgentStatus.ONLINE

        when: clock.advance(3_001)
        then: state.agentStatus('rpi5') == AgentStatus.STALE

        when: clock.advance(9_000)
        then: state.agentStatus('rpi5') == AgentStatus.OFFLINE

        when: hb()
        then: state.agentStatus('rpi5') == AgentStatus.ONLINE
    }

    def "a submitted run is assigned on the next heartbeat and re-sent until acknowledged"() {
        given:
        register()
        def run = state.submitRun([agent_id: 'rpi5', benchmark: 'cpu', parameters: [duration: 10]])

        expect:
        run.state == 'QUEUED'

        when:
        def first = hb()

        then:
        first.assignments*.run_id == [run.run_id]
        first.assignments[0].parameters == [duration: 10]
        first.assignments[0].sample_interval_ms == 500L
        state.getRun(run.run_id).state == 'ASSIGNED'

        and: 'lost response: re-sent while the agent does not report it as known'
        hb().assignments*.run_id == [run.run_id]

        and: 'not re-sent once known'
        hb('rpi5', 's1', [run.run_id]).assignments.empty
    }

    def "run progresses through RUNNING to COMPLETED and keeps the result"() {
        given:
        register()
        def id = state.submitRun([agent_id: 'rpi5', benchmark: 'cpu']).run_id
        hb()

        when:
        state.reportStatus([agent_id: 'rpi5', session_id: 's1', run_id: id, state: 'RUNNING'])

        then:
        state.getRun(id).state == 'RUNNING'

        when:
        def ack = result(id)

        then:
        !ack.duplicate
        with(state.getRun(id)) {
            state == 'COMPLETED'
            it.result.status == 'COMPLETED'
            started_at == '2026-11-27T10:00:01Z'
        }
    }

    def "result submission is idempotent"() {
        given:
        register()
        def id = state.submitRun([agent_id: 'rpi5', benchmark: 'cpu']).run_id
        hb()
        result(id)

        expect:
        result(id, 'FAILED').duplicate
        state.getRun(id).state == 'COMPLETED'
    }

    def "cancelling a queued run never reaches the agent"() {
        given:
        register()
        def id = state.submitRun([agent_id: 'rpi5', benchmark: 'cpu']).run_id

        when:
        state.cancelRun(id)
        def r = hb()

        then:
        state.getRun(id).state == 'CANCELLED'
        r.assignments.empty
        r.cancel.empty
    }

    def "cancelling an assigned run is relayed in heartbeats until the result arrives"() {
        given:
        register()
        def id = state.submitRun([agent_id: 'rpi5', benchmark: 'cpu']).run_id
        hb()

        when:
        state.cancelRun(id)

        then:
        hb('rpi5', 's1', [id]).cancel == [id]

        when:
        result(id, 'CANCELLED')

        then:
        hb().cancel.empty
        state.getRun(id).state == 'CANCELLED'
    }

    def "an agent restart re-queues unstarted runs and fails running ones"() {
        given:
        register()
        def running = state.submitRun([agent_id: 'rpi5', benchmark: 'cpu']).run_id
        def pending = state.submitRun([agent_id: 'rpi5', benchmark: 'cpu']).run_id
        hb()
        state.reportStatus([agent_id: 'rpi5', session_id: 's1', run_id: running, state: 'RUNNING'])

        when:
        register('rpi5', 's2')

        then:
        state.getRun(running).state == 'FAILED'
        state.getRun(running).error_message.contains('agent restarted')
        state.getRun(pending).state == 'QUEUED'
        hb('rpi5', 's2').assignments*.run_id == [pending]
    }

    def "an old session must re-register"() {
        given:
        register('rpi5', 's1')
        register('rpi5', 's2')

        when:
        hb('rpi5', 's1')

        then:
        def e = thrown(ApiException)
        e.status == 409
    }

    def "runs are private to their agent"() {
        given:
        register('a', 'sa')
        register('b', 'sb')
        def id = state.submitRun([agent_id: 'a', benchmark: 'cpu']).run_id

        when:
        result(id, 'COMPLETED', 'b', 'sb')

        then:
        def e = thrown(ApiException)
        e.status == 403
        hb('b', 'sb').assignments.empty
    }

    def "rejects bad submissions"() {
        given:
        register()

        when:
        state.submitRun(payload)

        then:
        def e = thrown(ApiException)
        e.status == status

        where:
        payload                                                       | status
        [agent_id: 'ghost', benchmark: 'cpu']                         | 404
        [agent_id: 'rpi5']                                            | 400
        [agent_id: 'rpi5', benchmark: '../etc']                       | 400
        [agent_id: 'rpi5', benchmark: 'cpu', parameters: 'x']         | 400
        [agent_id: 'rpi5', benchmark: 'cpu', sample_interval_ms: 10]  | 400
    }

    def "target_agent is resolved to the peer's address and services when the run is handed out"() {
        given:
        state.register([agent_id: 'client', session_id: 'sc'], '10.0.0.2')
        state.register([agent_id: 'server', session_id: 'ss', services: [iperf3: [port: 5301, running: true]]], '10.0.0.9')
        state.register([agent_id: 'nat', session_id: 'sn', advertise_address: 'pi.example.lan'], '172.16.0.1')

        when:
        state.submitRun([agent_id: 'client', benchmark: 'network', parameters: [target_agent: 'server', duration: 5]])
        state.submitRun([agent_id: 'client', benchmark: 'latency', parameters: [target_agent: 'nat']])
        def a = state.heartbeat([agent_id: 'client', session_id: 'sc']).assignments

        then:
        a[0].parameters == [target_agent: 'server', duration: 5, target_host: '10.0.0.9', target_services: [iperf3: [port: 5301, running: true]]]
        a[1].parameters.target_host == 'pi.example.lan'
        state.listAgents().find { it.agent_id == 'server' }.address == '10.0.0.9'
    }

    def "an unknown target agent is rejected up front"() {
        given:
        register()

        when:
        state.submitRun([agent_id: 'rpi5', benchmark: 'network', parameters: params])

        then:
        def e = thrown(ApiException)
        e.status == status

        where:
        params                                        | status
        [target_agent: 'ghost']                       | 404
        [target_agent: 'rpi5', target_host: '1.2.3.4'] | 400
    }
}
