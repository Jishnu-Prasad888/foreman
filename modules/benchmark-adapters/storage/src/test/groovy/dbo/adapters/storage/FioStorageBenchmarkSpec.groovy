package dbo.adapters.storage

import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkValidationException
import dbo.benchmark.testing.ScriptedProcessRunner
import dbo.common.RunStatus
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class FioStorageBenchmarkSpec extends Specification {

    @TempDir
    Path tmp

    def runner = new ScriptedProcessRunner('fio')
    BenchmarkContext ctx
    def bench = new FioStorageBenchmark()

    def setup() {
        ctx = new BenchmarkContext(processRunner: runner, availableCores: 4, runId: 'run-1',
                                   storageDirs: [tmp.resolve('bench')], maxStorageBytes: 256L << 20)
    }

    static String fixture(String n) { FioStorageBenchmarkSpec.getResource("/${n}").text }

    def "parses fio JSON for both directions of a mixed workload"() {
        when:
        def m = FioStorageBenchmark.parse(fixture('fio-randrw.json')).collectEntries { [it.name, it.value] }

        then:
        m.read_iops > 0
        m.write_iops > 0
        m.read_bandwidth_mib_per_second == 248423d / 1024d
        m.read_latency_mean_us > 0
        m.read_completion_latency_p99_us >= m.read_completion_latency_p50_us
        m.containsKey('write_completion_latency_p95_us')
    }

    def "a read-only workload reports only reads"() {
        expect:
        FioStorageBenchmark.parse(fixture('fio-seqread.json'))*.name.every { it.startsWith('read_') }
        FioStorageBenchmark.parse('not json') == []
    }

    def "defaults depend on the pattern"() {
        expect:
        bench.validate([pattern: 'seqwrite', size: '64M'], ctx).blockSize == '1M'
        bench.validate([size: '64M'], ctx).with { pattern == 'randread' && blockSize == '4k' && ioDepth == 16 && direct }
    }

    def "builds the fio command with the test file inside the storage directory"() {
        when:
        def c = bench.validate([pattern: 'randrw', rwmixread: 60, size: '64M', duration: 5, ioEngine: 'psync', direct: false], ctx)
        def cmd = bench.buildCommand(c, ctx)

        then:
        cmd[0] == 'fio'
        cmd.contains("--filename=${tmp.resolve('bench').toRealPath()}/dbo-fio-run-1.dat".toString())
        cmd.containsAll(['--rw=randrw', '--rwmixread=60', '--bs=4k', '--size=64M', '--runtime=5', '--time_based',
                         '--ioengine=psync', '--direct=0', '--unlink=1', '--output-format=json'])
        Files.isDirectory(tmp.resolve('bench'))
    }

    def "refuses directories outside the allowed ones"() {
        when:
        bench.validate([directory: dir, size: '64M'], ctx)

        then:
        def e = thrown(BenchmarkValidationException)
        e.problems.any { it.contains(message) }

        where:
        dir                  | message
        '/etc'               | 'outside the allowed storage directories'
        'relative/path'      | 'absolute path'
    }

    def "refuses a symlink that escapes the allowed directory"() {
        given:
        Files.createDirectories(tmp.resolve('bench'))
        Files.createDirectories(tmp.resolve('elsewhere'))
        Files.createSymbolicLink(tmp.resolve('bench/escape'), tmp.resolve('elsewhere'))

        when:
        bench.validate([directory: tmp.resolve('bench/escape').toString(), size: '64M'], ctx)

        then:
        def e = thrown(BenchmarkValidationException)
        e.problems.any { it.contains('resolves to') }
    }

    def "caps the file size and checks free space"() {
        when:
        bench.validate([size: '1G'], ctx)

        then:
        def e = thrown(BenchmarkValidationException)
        e.problems.any { it.startsWith('size must be a size between') }

        when:
        ctx.maxStorageBytes = Long.MAX_VALUE >> 1
        String moreThanFree = "${(Files.getFileStore(tmp).usableSpace >> 40) + 10}T"
        bench.validate([size: moreThanFree], ctx)

        then:
        def e2 = thrown(BenchmarkValidationException)
        e2.problems.any { it.startsWith('not enough free space') }
    }

    def "rwmixread only with randrw"() {
        when:
        bench.validate([pattern: 'randread', rwmixread: 50, size: '64M'], ctx)

        then:
        thrown(BenchmarkValidationException)
    }

    def "runs, parses the output file and always removes its files"() {
        given:
        def c = bench.validate([size: '64M', duration: 1], ctx)
        Path data = FioStorageBenchmark.testFile(c, ctx)
        runner.handler = { List<String> cmd ->
            if ('--version' in cmd) return ScriptedProcessRunner.ok('fio-3.36\n')
            Files.writeString(data, 'x')
            Files.writeString(Path.of(cmd.find { it.startsWith('--output=') }.substring(9)), fixture('fio-randrw.json'))
            ScriptedProcessRunner.ok('')
        }

        when:
        def out = bench.execute(ctx, c)

        then:
        out.status == RunStatus.COMPLETED
        out.measurements*.name.contains('read_iops')
        out.details.filesystem
        !Files.exists(data)
        Files.list(Path.of(c.resolvedDirectory)).count() == 0
        bench.detectToolVersion(ctx) == '3.36'
    }

    def "a fio error fails the run and still cleans up"() {
        given:
        def c = bench.validate([size: '64M', duration: 1], ctx)
        Path data = FioStorageBenchmark.testFile(c, ctx)
        runner.handler = { cmd -> Files.writeString(data, 'x'); ScriptedProcessRunner.exit(1, 'fio: pid=1, err=22/file:engines/libaio.c\n') }

        when:
        def out = bench.execute(ctx, c)

        then:
        out.status == RunStatus.FAILED
        out.errorMessage.startsWith('fio exited with code 1: fio: pid=1')
        !Files.exists(data)
    }
}
