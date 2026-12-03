package dbo.reporting

import spock.lang.Specification

class ExperimentReportSpec extends Specification {

    static Map run(String agent, int round, double ops, Map extra = [:]) {
        [run_id: "r-${agent}-${round}", agent_id: agent, round: round, state: extra.state ?: 'COMPLETED',
         error_message: extra.error,
         result: extra.state && extra.state != 'COMPLETED' ? null : [
             benchmark   : [tool_version: extra.tool ?: '0.17.06'],
             environment : [hardware_model: "${agent}-hw", cpu_governor: extra.governor ?: 'ondemand', kernel: '6.6'],
             measurements: [bogo_ops_per_second_real_time: [value: ops, unit: 'ops/s'],
                            cpu_frequency_mhz_min: [value: extra.fmin ?: 2400d, unit: 'MHz'],
                            cpu_frequency_mhz_avg: [value: 2400d, unit: 'MHz']],
             warnings    : [],
             synchronization: extra.start ? [actual_start_at: extra.start, start_error_ms: extra.err ?: 0d,
                                             clock_uncertainty_ms: 0.5d] : [:]]]
    }

    def "compares agents metric by metric"() {
        given:
        def exp = [experiment_id: 'exp-1', targets: ['rpi4', 'rpi5']]
        def runs = [run('rpi4', 0, 1000), run('rpi4', 1, 1010), run('rpi5', 0, 2500), run('rpi5', 1, 2490)]

        when:
        def r = ExperimentReport.build(exp, runs)
        def row = r.comparison.find { it.metric == 'bogo_ops_per_second_real_time' }

        then:
        r.agents*.agent_id == ['rpi4', 'rpi5']
        r.agents[0].metrics.bogo_ops_per_second_real_time.stats.mean == 1005d
        row.unit == 'ops/s'
        row.agents.rpi4.relative_to_first == 1d
        row.agents.rpi5.relative_to_first == 2495d / 1005d
        r.warnings.empty
    }

    def "flags differences that make a comparison suspect"() {
        given:
        def runs = [run('a', 0, 1000, [governor: 'performance', tool: '0.17.06']),
                    run('b', 0, 1000, [governor: 'ondemand', tool: '0.15.06', fmin: 1500d]),
                    run('b', 1, 0, [state: 'FAILED', error: 'boom'])]

        when:
        def r = ExperimentReport.build([targets: ['a', 'b']], runs)

        then:
        r.warnings.any { it.startsWith('tool_version differs') }
        r.warnings.any { it.startsWith('cpu_governor differs') }
        r.warnings.any { it.contains('possible throttling') }
        r.agents[1].runs_failed == 1
        r.agents[1].failures[0].error == 'boom'
    }

    def "warns when repetitions are noisy"() {
        when:
        def r = ExperimentReport.build([targets: ['a']], [run('a', 0, 1000), run('a', 1, 1300)])

        then:
        r.warnings.any { it.contains('bogo_ops_per_second_real_time varies') }
    }

    def "computes start-time spread per synchronized round"() {
        given:
        def runs = [run('a', 0, 1, [start: '2026-12-01T10:00:00.000Z', err: 0.4d]),
                    run('b', 0, 1, [start: '2026-12-01T10:00:00.003Z', err: -2.5d]),
                    run('a', 1, 1, [start: '2026-12-01T10:01:00.001Z']),
                    run('b', 1, 1, [start: '2026-12-01T10:01:00.002Z'])]

        when:
        def s = ExperimentReport.build([targets: ['a', 'b']], runs).synchronization

        then:
        s.rounds*.start_spread_ms == [3d, 1d]
        s.rounds[0].max_abs_start_error_ms == 2.5d
        s.start_spread_ms.max == 3d
    }
}
