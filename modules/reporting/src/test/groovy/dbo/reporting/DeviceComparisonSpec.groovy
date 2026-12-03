package dbo.reporting

import spock.lang.Specification

class DeviceComparisonSpec extends Specification {

    static Map run(String agent, double ops, Map params, String tool = '0.17.06') {
        [run_id: "r-${agent}-${ops}", agent_id: agent, experiment_id: 'adhoc', state: 'COMPLETED', parameters: params,
         started_at: '2026-12-01T00:00:00Z',
         result: [benchmark   : [tool_version: tool],
                  environment : [hardware_model: agent == 'rpi5' ? 'Raspberry Pi 5' : 'Raspberry Pi 4'],
                  measurements: [ops: [value: ops, unit: 'ops/s']]]]
    }

    def "groups runs by parameters and compares agents within each group"() {
        given:
        def p4 = [workers: 4, duration: 30]
        def p1 = [duration: 30, workers: 1]
        def runs = [run('rpi4', 100, p4), run('rpi4', 102, p4), run('rpi4', 98, p4),
                    run('rpi5', 250, p4 + [target_host: 'x']), run('rpi5', 250, p4), run('rpi5', 254, p4),
                    run('rpi4', 30, p1), run('rpi5', 70, [workers: 1, duration: 30]),
                    run('other', 1, p4), [agent_id: 'rpi4', state: 'FAILED', parameters: p4]]

        when:
        def c = DeviceComparison.build('cpu', ['rpi4', 'rpi5'], runs)

        then:
        c.runs_used == 8
        c.groups.size() == 2
        with(c.groups[0]) {
            parameters == [duration: 30, workers: 4]
            comparison.find { it.metric == 'ops' }.agents.rpi4.mean == 100d
            Math.abs(comparison.find { it.metric == 'ops' }.agents.rpi5.relative_to_first - 2.5133d) < 0.001
            warnings.isEmpty()
        }
        with(c.groups[1]) {
            parameters == [duration: 30, workers: 1]
            warnings.any { it.contains('only 1 run(s)') }
        }
    }

    def "flags tool version differences and missing agents"() {
        when:
        def c = DeviceComparison.build('cpu', ['rpi4', 'rpi5', 'x86'],
            [run('rpi4', 1, [:], '0.13.12'), run('rpi5', 2, [:], '0.17.06')])

        then:
        c.groups[0].warnings.any { it.startsWith('tool_version differs') }
        c.groups[0].warnings.contains('x86: no completed runs with these parameters')
    }

    def "metric history summarizes per agent and tool version"() {
        when:
        def h = MetricHistory.build('cpu', 'ops', [
            [agent_id: 'a', value: 10d, unit: 'ops/s', tool_version: '1'],
            [agent_id: 'a', value: 20d, unit: 'ops/s', tool_version: '2'],
            [agent_id: 'b', value: 5d, unit: 'ops/s', tool_version: '2']])

        then:
        h.unit == 'ops/s'
        h.agents.a.stats.mean == 15d
        h.agents.a.tool_versions.'2'.mean == 20d
        h.agents.b.stats.n == 1
    }
}
