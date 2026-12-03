package dbo.adapters.memory

import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkValidationException
import dbo.benchmark.testing.ScriptedProcessRunner
import dbo.common.RunStatus
import spock.lang.Specification

class SysbenchMemoryBenchmarkSpec extends Specification {

    def runner = new ScriptedProcessRunner('sysbench')
    def ctx = new BenchmarkContext(processRunner: runner, availableCores: 4)
    def bench = new SysbenchMemoryBenchmark()

    static String fixture(String n) { SysbenchMemoryBenchmarkSpec.getResource("/${n}").text }

    def "parses sysbench memory output"() {
        when:
        def m = SysbenchMemoryBenchmark.parse(fixture('sysbench-memory-read.txt')).collectEntries { [it.name, it.value] }

        then:
        m.total_operations == 101381d
        m.operations_per_second == 101254.46d
        m.throughput_mib_per_second == 101254.46d
        m.tool_total_time_seconds == 1.0001d
        m.latency_avg_ms == 0.02d
        m.latency_max_ms == 0.15d
        m.latency_p95_ms == 0.02d
    }

    def "builds a time-bounded command with resolved threads"() {
        when:
        def c = bench.validate([duration: 10, threads: 'all', blockSize: '4k', operation: 'read', accessMode: 'rnd'], ctx)

        then:
        bench.buildCommand(c) == ['sysbench', 'memory', '--threads=4', '--time=10', '--memory-block-size=4k',
                                  '--memory-total-size=100T', '--memory-oper=read', '--memory-access-mode=rnd', 'run']
    }

    def "defaults to single-threaded sequential 1M writes for 30 s"() {
        expect:
        bench.validate([:], ctx) == [duration: 30, threads: 1, blockSize: '1M', operation: 'write', accessMode: 'seq', resolvedThreads: 1]
    }

    def "rejects bad configuration: #cfg"() {
        when:
        bench.validate(cfg, ctx)

        then:
        def e = thrown(BenchmarkValidationException)
        e.problems.any { it.contains(expected) }

        where:
        cfg                        | expected
        [blockSize: '3x']          | 'blockSize'
        [blockSize: '2G']          | 'blockSize'
        [operation: 'copy']        | 'operation'
        [accessMode: 'random']     | 'accessMode'
        [threads: 0]               | 'threads'
        [size: '1G']               | "unknown parameter 'size'"
    }

    def "runs and reports"() {
        given:
        runner.handler = { cmd -> cmd == ['sysbench', '--version'] ? ScriptedProcessRunner.ok('sysbench 1.0.20\n')
                                                                  : ScriptedProcessRunner.ok(fixture('sysbench-memory-rndwrite.txt')) }

        when:
        def out = bench.execute(ctx, bench.validate([duration: 1], ctx))

        then:
        out.status == RunStatus.COMPLETED
        out.measurements*.name.contains('throughput_mib_per_second')
        bench.detectToolVersion(ctx) == '1.0.20'
    }

    def "missing results fail the run"() {
        given:
        runner.handler = { cmd -> ScriptedProcessRunner.ok('FATAL: something\n') }

        expect:
        bench.execute(ctx, bench.validate([duration: 1], ctx)).status == RunStatus.FAILED
    }
}
