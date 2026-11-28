package dbo.adapters.cpu

import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkRunner
import dbo.benchmark.BenchmarkValidationException
import dbo.benchmark.process.ProcessOutcome
import dbo.common.Json
import dbo.common.RunStatus
import dbo.metrics.SystemFiles
import dbo.metrics.SystemInfoCollector
import spock.lang.Specification
import spock.lang.TempDir
import spock.lang.Unroll

import java.nio.file.Path

class StressNgCpuBenchmarkSpec extends Specification {

    @TempDir
    Path emptyRoot

    def runner = new FakeProcessRunner()
    def context = new BenchmarkContext(processRunner: runner, availableCores: 4, agentId: 'test-node')
    def benchmark = new StressNgCpuBenchmark()

    static String fixture(String name) {
        StressNgCpuBenchmarkSpec.getResource("/${name}").text
    }

    @Unroll
    def "parses the metrics table from #file"() {
        when:
        def parsed = StressNgMetricsParser.parse(fixture(file))
        def m = parsed.measurements.collectEntries { [it.name, it.value] }

        then:
        m.bogo_ops == ops
        m.bogo_ops_per_second_real_time == real
        m.bogo_ops_per_second_cpu_time == cpu
        m.tool_real_time_seconds == 60d
        parsed.warnings.empty

        where:
        file                | ops     | real    | cpu
        'stress-ng-0.17.txt' | 123045d | 2050.75d | 512.96d
        'stress-ng-0.13.txt' | 98765d  | 1646.08d | 412.07d
    }

    def "returns null when no metrics table is present"() {
        expect:
        StressNgMetricsParser.parse('stress-ng: info:  [1] dispatching hogs: 4 cpu\n') == null
        StressNgMetricsParser.parse(null) == null
    }

    def "flags untrustworthy metrics"() {
        given:
        def out = fixture('stress-ng-0.17.txt').replace('metrics untrustworthy: 0', 'metrics untrustworthy: 2')

        expect:
        StressNgMetricsParser.parse(out).warnings == ['stress-ng reported 2 untrustworthy metric(s)']
    }

    def "parses tool version"() {
        expect:
        StressNgMetricsParser.parseVersion('stress-ng, version 0.17.06 (gcc 13.2, x86_64 Linux 6.8.0) 💻') == '0.17.06'
        StressNgMetricsParser.parseVersion('garbage') == null
    }

    def "applies defaults and normalizes numeric strings"() {
        when:
        def c = benchmark.validate([duration: '30', workers: '2'], context)

        then:
        c == [duration: 30, workers: 2, cpuMethod: 'matrixprod', resolvedWorkers: 2]
        benchmark.buildCommand(c) ==
            ['stress-ng', '--cpu', '2', '--cpu-method', 'matrixprod', '--timeout', '30s', '--metrics-brief']
    }

    def "'all' workers maps to stress-ng's --cpu 0"() {
        when:
        def c = benchmark.validate([:], context)

        then:
        c.resolvedWorkers == 4
        benchmark.buildCommand(c)[1..2] == ['--cpu', '0']
    }

    @Unroll
    def "rejects #config"() {
        when:
        benchmark.validate(config, context)

        then:
        def e = thrown(BenchmarkValidationException)
        e.problems.any { it.contains(expected) }

        where:
        config                              | expected
        [duration: 0]                       | 'duration'
        [duration: 3601]                    | 'duration'
        [duration: 1.5]                     | 'duration'
        [workers: 17]                       | 'workers'
        [workers: 'many']                   | 'workers'
        [cpuMethod: 'x; rm -rf /']          | 'cpuMethod'
        [cpuMethod: '--timeout']            | 'cpuMethod'
        [durration: 10]                     | "unknown parameter 'durration'"
    }

    def "reports a missing stress-ng as a validation problem"() {
        given:
        runner.installed = false

        when:
        benchmark.validate([:], context)

        then:
        def e = thrown(BenchmarkValidationException)
        e.problems.any { it.contains('not found on PATH') }
    }

    def "a successful run produces a normalized result"() {
        given:
        runner.workload = new ProcessOutcome(0, fixture('stress-ng-0.17.txt'), false, 60_000_000_000L, false)
        def br = new BenchmarkRunner(new SystemInfoCollector(new SystemFiles(emptyRoot)), null)

        when:
        def result = br.run(benchmark, [duration: 60, workers: 4], context)

        then:
        result.status == RunStatus.COMPLETED
        result.agentId == 'test-node'
        result.runId.startsWith('run-')
        result.toolVersion == '0.17.06'
        result.exitCode == 0
        result.measurement('bogo_ops_per_second_real_time').value == 2050.75d
        result.measurement('bogo_ops_per_second_real_time').unit == 'ops/s'
        result.rawOutput.contains('successful run')
        runner.timeouts.last().seconds == 90

        and: 'it serializes'
        Json.readResult(Json.write(result)).measurement('bogo_ops').value == 123045d
    }

    def "the default runner samples metrics while the workload runs"() {
        given:
        runner.workload = new ProcessOutcome(0, fixture('stress-ng-0.17.txt'), false, 1, false)
        runner.delayMs = 300

        when:
        def result = new BenchmarkRunner(new SystemInfoCollector(), 50L).run(benchmark, [duration: 5], context)

        then:
        result.status == RunStatus.COMPLETED
        result.samples.size() >= 2
        result.environment.sample_interval_ms == 50L
        result.measurement('cpu_utilization_percent_avg') != null
    }

    def "a non-zero exit is recorded as FAILED with output kept"() {
        given:
        runner.workload = new ProcessOutcome(2, 'stress-ng: fail: [1] cpu: something broke\n', false, 1, false)
        def br = new BenchmarkRunner(new SystemInfoCollector(new SystemFiles(emptyRoot)), null)

        when:
        def result = br.run(benchmark, [duration: 5], context)

        then:
        result.status == RunStatus.FAILED
        result.errorMessage == 'stress-ng exited with code 2'
        result.rawOutput.contains('something broke')
        result.measurements.empty
    }

    def "a killed process is recorded as TIMED_OUT"() {
        given:
        runner.workload = new ProcessOutcome(143, '', true, 1, false)
        def br = new BenchmarkRunner(new SystemInfoCollector(new SystemFiles(emptyRoot)), null)

        expect:
        br.run(benchmark, [duration: 5], context).status == RunStatus.TIMED_OUT
    }

    def "a cancelled process is recorded as CANCELLED"() {
        given:
        runner.workload = new ProcessOutcome(143, '', false, 1, true)
        def br = new BenchmarkRunner(new SystemInfoCollector(new SystemFiles(emptyRoot)), null)

        expect:
        br.run(benchmark, [duration: 5], context).status == RunStatus.CANCELLED
    }

    def "a run cancelled before it starts never executes"() {
        given:
        context.cancel()
        def br = new BenchmarkRunner(new SystemInfoCollector(new SystemFiles(emptyRoot)), null)

        when:
        def result = br.run(benchmark, [duration: 5], context)

        then:
        result.status == RunStatus.CANCELLED
        runner.invocations.empty
    }
}
