package dbo.controller.store

import dbo.controller.ControllerState
import dbo.controller.ControllerStateSpec
import spock.lang.Specification


/**
 * Controller state written through to a database and recovered after a
 * restart. Runs against SQLite here and against PostgreSQL in
 * {@link PostgresPersistenceSpec} when one is configured.
 */
abstract class PersistenceSpec extends Specification {

    def clock = new ControllerStateSpec.MutableClock()
    List<Store> opened = []

    abstract Store openStore()

    Store store() {
        Store s = openStore()
        opened << s
        s
    }

    def cleanup() {
        opened*.close()
    }

    ControllerState controller(Store s = store()) {
        new ControllerState(clock, 1000, s)
    }

    static Map hb(ControllerState c, String agent, Map extra = [:]) {
        c.heartbeat([agent_id: agent, session_id: "s-${agent}".toString()] + extra)
    }

    static void complete(ControllerState c, String agent, String runId, double ops, String status = 'COMPLETED') {
        c.acceptResult([agent_id: agent, session_id: "s-${agent}".toString(),
                        result: [run_id: runId, status: status,
                                 benchmark: [tool_version: '0.17.06'],
                                 execution: [started_at: '2026-12-01T10:00:00Z', finished_at: '2026-12-01T10:00:30Z'],
                                 measurements: [bogo_ops_per_second_real: [value: ops, unit: 'bogo-ops/s', source: 'stress-ng']]]])
    }

    static void register(ControllerState c, String... agents) {
        agents.each { c.register([agent_id: it, session_id: "s-${it}".toString(), architecture: 'aarch64', cpu: [cores: 4]], '10.0.0.1') }
    }

    def "an experiment survives a controller restart mid-way and finishes"() {
        given:
        Store s1 = store()
        def c1 = controller(s1)
        register(c1, 'rpi4', 'rpi5')
        def exp = c1.createExperiment([name: 'cmp', benchmark: 'cpu', targets: ['rpi4', 'rpi5'], repetitions: 2, mode: 'parallel',
                                       parameters: [duration: 30]])
        def a4 = hb(c1, 'rpi4').assignments[0]
        def a5 = hb(c1, 'rpi5').assignments[0]
        complete(c1, 'rpi4', a4.run_id, 100)
        complete(c1, 'rpi5', a5.run_id, 250)
        c1.tick()
        def round1 = hb(c1, 'rpi4').assignments[0]

        when: 'the controller restarts 30 s later, longer than an agent takes to go OFFLINE'
        s1.close()
        clock.advance(30_000)
        def c2 = controller()
        c2.tick()

        then: 'agents are back as STALE, not OFFLINE, and no run was failed'
        c2.listAgents()*.status == ['STALE', 'STALE']
        c2.getExperiment(exp.experiment_id).with { state == 'RUNNING' && current_round == 1 }
        c2.getExperiment(exp.experiment_id).runs*.state == ['COMPLETED', 'COMPLETED', 'ASSIGNED', 'QUEUED']

        when: 'agents keep their sessions: the assigned run is not re-sent once known, the queued one is handed out'
        def again4 = hb(c2, 'rpi4', [known_runs: [round1.run_id]]).assignments
        def r5 = hb(c2, 'rpi5').assignments

        then:
        again4.empty
        r5.size() == 1

        when:
        complete(c2, 'rpi4', round1.run_id, 104)
        complete(c2, 'rpi5', r5[0].run_id, 254)
        c2.tick()

        then:
        def done = c2.getExperiment(exp.experiment_id)
        done.state == 'COMPLETED'
        done.runs*.state.every { it == 'COMPLETED' }
        c2.listExperiments()[0].with { runs_total == 4 && runs_completed == 4 && runs_failed == 0 }

        and: 'the report is built from stored results'
        def report = c2.experimentReport(exp.experiment_id)
        report.comparison.find { it.metric == 'bogo_ops_per_second_real' }.agents.rpi4.mean == 102d
        report.agents*.tool_version == ['0.17.06', '0.17.06']

        and: 'a third controller sees the finished history'
        def c3 = controller()
        c3.getExperiment(exp.experiment_id).state == 'COMPLETED'
        c3.getRun(round1.run_id).result.measurements.bogo_ops_per_second_real.value == 104d
        c3.listRuns('rpi4', 'cpu', null, 10).size() == 2
        c3.listRuns(null, null, exp.experiment_id, 3).size() == 3
    }

    def "a run still unfinished after the grace period fails as before"() {
        given:
        def c1 = controller()
        register(c1, 'rpi4')
        def run = c1.submitRun([agent_id: 'rpi4', benchmark: 'cpu'])
        hb(c1, 'rpi4')

        when:
        clock.advance(300_000)
        def c2 = controller()
        clock.advance(10_000)
        c2.tick()

        then:
        c2.getRun(run.run_id).state == 'FAILED'
        c2.getRun(run.run_id).error_message.startsWith('agent offline')
    }

    def "a late result for a run already failed and stored still wins"() {
        given:
        def c = controller()
        register(c, 'rpi4')
        def run = c.submitRun([agent_id: 'rpi4', benchmark: 'cpu'])
        hb(c, 'rpi4')
        clock.advance(13_000)
        c.tick()

        expect:
        c.getRun(run.run_id).state == 'FAILED'

        when:
        c.register([agent_id: 'rpi4', session_id: 's-rpi4'])
        complete(c, 'rpi4', run.run_id, 99)

        then:
        controller().getRun(run.run_id).with { state == 'COMPLETED' && result.measurements.bogo_ops_per_second_real.value == 99d }
    }

    def "history and device comparison across experiments"() {
        given:
        def c = controller()
        register(c, 'rpi4', 'rpi5')
        [[100, 250], [102, 254], [98, 246]].each { pair ->
            def exp = c.createExperiment([benchmark: 'cpu', targets: ['rpi4', 'rpi5'], parameters: [duration: 30, workers: 'all']])
            def a = hb(c, 'rpi4').assignments[0]
            def b = hb(c, 'rpi5').assignments[0]
            complete(c, 'rpi4', a.run_id, pair[0])
            complete(c, 'rpi5', b.run_id, pair[1])
            c.tick()
            clock.advance(1_000)
        }
        def other = c.submitRun([agent_id: 'rpi4', benchmark: 'cpu', parameters: [duration: 10]])
        complete(c, 'rpi4', hb(c, 'rpi4').assignments[0].run_id, 50)

        when:
        def history = c.metricHistory('cpu', 'bogo_ops_per_second_real', 'rpi4', 100)
        def cmp = c.compareAgents('cpu', ['rpi4', 'rpi5'], 500)

        then:
        history.points.size() == 4
        history.agents.rpi4.stats.n == 4
        history.unit == 'bogo-ops/s'
        c.metricNames('cpu', null) == ['bogo_ops_per_second_real']

        cmp.groups.size() == 2
        cmp.groups[0].parameters == [duration: 30, workers: 'all']
        cmp.groups[0].comparison[0].agents.rpi5.relative_to_first == 2.5d
        cmp.groups[1].warnings.contains('rpi5: no completed runs with these parameters')
    }

    def "reopening applies no migration twice"() {
        given:
        def a = store() as JdbcStore

        expect:
        a.schemaVersion == JdbcStore.MIGRATIONS.size()
        (store() as JdbcStore).schemaVersion == JdbcStore.MIGRATIONS.size()
    }
}
