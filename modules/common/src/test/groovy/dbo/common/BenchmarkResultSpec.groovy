package dbo.common

import spock.lang.Specification

import java.time.Instant

class BenchmarkResultSpec extends Specification {

    def "result survives a JSON round trip"() {
        given:
        def original = new BenchmarkResult(
            experimentId: 'exp-001', runId: 'run-001', agentId: 'rpi5-node-01',
            benchmarkType: 'cpu', tool: 'stress-ng', toolVersion: '0.17.06',
            parameters: [duration: 60, workers: 4], command: ['stress-ng', '--cpu', '4'],
            startedAt: Instant.parse('2026-11-08T10:00:00Z'),
            finishedAt: Instant.parse('2026-11-08T10:01:00Z'),
            durationSeconds: 60.02, exitCode: 0,
            measurements: [new Measurement('bogo_ops_per_second', 1234.5d, 'ops/s', 'stress-ng')],
            samples: [[t_ms: 0, cpu_utilization_percent: 99.5d]],
            environment: [architecture: 'aarch64'],
            status: RunStatus.COMPLETED, warnings: ['w'], rawOutput: 'raw')

        when:
        def json = Json.write(original)
        def copy = Json.readResult(json)

        then:
        json.contains('"run_id": "run-001"')
        Json.write(copy) == json
        copy.measurement('bogo_ops_per_second').value == 1234.5d
        copy.startedAt == original.startedAt
        copy.status == RunStatus.COMPLETED
    }

    def "run ids are unique and time-prefixed"() {
        expect:
        Ids.newRunId(Instant.parse('2026-11-08T10:00:00Z')).startsWith('run-20261108-100000-')
        Ids.newRunId() != Ids.newRunId()
    }
}
