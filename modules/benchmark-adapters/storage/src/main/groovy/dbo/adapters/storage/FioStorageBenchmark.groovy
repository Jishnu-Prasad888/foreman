package dbo.adapters.storage

import dbo.benchmark.AdapterOutput
import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.Params
import dbo.benchmark.Sizes
import dbo.common.Json
import dbo.common.Measurement
import dbo.common.RunStatus

import java.nio.file.FileStore
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration

/**
 * Storage throughput, IOPS and latency via fio (§6.3).
 *
 * Safety: only file-based tests, never raw block devices. The test file lives
 * in a directory that must resolve (symlinks followed) inside one of the
 * agent's configured storage directories. Its size is capped, free space is
 * checked first, and the file is deleted afterwards whether the run succeeded
 * or not.
 *
 * Configuration:
 *   pattern    seqread | seqwrite | randread | randwrite | randrw (default randread)
 *   blockSize  default 1M for sequential, 4k for random
 *   size       test file size (default 1G, capped by the agent)
 *   duration   seconds, time-based (default 30)
 *   ioDepth    1..256 (default 16)
 *   numJobs    1..cores (default 1)
 *   ioEngine   libaio | io_uring | psync | sync (default libaio)
 *   direct     bypass the page cache, true/false (default true)
 *   rwmixread  read percentage for randrw, 1..99 (default 70)
 *   directory  where to put the test file (default: the agent's first storage directory)
 */
class FioStorageBenchmark implements Benchmark {
    static final String EXECUTABLE = 'fio'
    static final Map<String, String> RW = [seqread: 'read', seqwrite: 'write', randread: 'randread',
                                           randwrite: 'randwrite', randrw: 'randrw']
    /** Headroom left on the filesystem beyond the test file. */
    static final long FREE_SPACE_RESERVE = 512L << 20

    final String name = 'storage'
    final String tool = EXECUTABLE

    @Override
    Map<String, Object> validate(Map<String, Object> configuration, BenchmarkContext context) {
        def p = new Params(configuration, context, ['pattern', 'blockSize', 'size', 'duration', 'ioDepth', 'numJobs',
                                                    'ioEngine', 'direct', 'rwmixread', 'directory'])
        String pattern = p.choice('pattern', 'randread', RW.keySet() as List)
        p.size('blockSize', pattern?.startsWith('seq') ? '1M' : '4k', 512L, 64L << 20)
        Long size = p.size('size', '1G', 1L << 20, context.maxStorageBytes)
        p.integer('duration', 30, 1, context.maxDurationSeconds)
        p.integer('ioDepth', 16, 1, 256)
        p.integer('numJobs', 1, 1, context.availableCores)
        p.choice('ioEngine', 'libaio', ['libaio', 'io_uring', 'psync', 'sync'])
        p.bool('direct', true)
        if (pattern == 'randrw') p.integer('rwmixread', 70, 1, 99)
        else if (p.has('rwmixread')) p.problem('rwmixread only applies to pattern randrw')

        Path dir = resolveDirectory(p.raw('directory') as String, context, p)
        if (dir && size) checkFreeSpace(dir, size, p)
        p.tool(EXECUTABLE, 'sudo apt install fio')
        def c = p.done()
        c.resolvedDirectory = dir.toString()
        c
    }

    /**
     * The directory must be inside an allowed storage directory after
     * resolving symlinks. Missing directories are created only inside one.
     */
    static Path resolveDirectory(String requested, BenchmarkContext context, Params p) {
        if (!context.storageDirs) {
            p.problem('this agent has no storage directories configured')
            return null
        }
        Path dir = requested ? Paths.get(requested) : context.storageDirs[0]
        if (!dir.absolute) {
            p.problem("directory must be an absolute path, got '${requested}'")
            return null
        }
        dir = dir.normalize()
        List<Path> allowed = context.storageDirs.collect { it.toAbsolutePath().normalize() }
        Path base = allowed.find { dir.startsWith(it) }
        if (!base) {
            p.problem("directory ${dir} is outside the allowed storage directories (${allowed.join(', ')})".toString())
            return null
        }
        try {
            Files.createDirectories(dir)
            Path real = dir.toRealPath()
            Path realBase = base.toRealPath()
            if (!real.startsWith(realBase)) {
                p.problem("directory ${dir} resolves to ${real}, outside ${realBase}".toString())
                return null
            }
            if (!Files.isWritable(real)) {
                p.problem("directory ${real} is not writable".toString())
                return null
            }
            return real
        } catch (IOException e) {
            p.problem("cannot use directory ${dir}: ${e.message}".toString())
            return null
        }
    }

    static void checkFreeSpace(Path dir, long size, Params p) {
        long usable = Files.getFileStore(dir).usableSpace
        if (usable < size + FREE_SPACE_RESERVE) {
            p.problem("not enough free space in ${dir}: need ${Sizes.format(size)} + ${Sizes.format(FREE_SPACE_RESERVE)} reserve, have ${usable >> 20} MiB".toString())
        }
    }

    static Path testFile(Map c, BenchmarkContext ctx) {
        Paths.get(c.resolvedDirectory as String).resolve("dbo-fio-${safe(ctx.runId)}.dat")
    }

    static Path outputFile(Map c, BenchmarkContext ctx) {
        Paths.get(c.resolvedDirectory as String).resolve("dbo-fio-${safe(ctx.runId)}.json")
    }

    private static String safe(String s) { (s ?: 'run').replaceAll(/[^A-Za-z0-9._-]/, '_') }

    List<String> buildCommand(Map<String, Object> c, BenchmarkContext ctx) {
        List<String> cmd = [EXECUTABLE, '--name=dbo',
                            "--filename=${testFile(c, ctx)}".toString(),
                            "--rw=${RW[c.pattern]}".toString(),
                            "--bs=${c.blockSize}".toString(),
                            "--size=${c.size}".toString(),
                            "--runtime=${c.duration}".toString(), '--time_based',
                            "--ioengine=${c.ioEngine}".toString(),
                            "--iodepth=${c.ioDepth}".toString(),
                            "--numjobs=${c.numJobs}".toString(), '--group_reporting',
                            "--direct=${c.direct ? 1 : 0}".toString(),
                            '--unlink=1',
                            '--output-format=json',
                            "--output=${outputFile(c, ctx)}".toString()]
        if (c.pattern == 'randrw') cmd.add(cmd.indexOf('--time_based'), "--rwmixread=${c.rwmixread}".toString())
        cmd
    }

    @Override
    String detectToolVersion(BenchmarkContext context) {
        def m = context.processRunner.run([EXECUTABLE, '--version'], Duration.ofSeconds(10), context.cancellation).output =~ /fio-(\S+)/
        m.find() ? m.group(1) : null
    }

    @Override
    AdapterOutput execute(BenchmarkContext context, Map<String, Object> c) {
        def out = new AdapterOutput(command: buildCommand(c, context))
        Path data = testFile(c, context)
        Path json = outputFile(c, context)
        try {
            // Laying out the file is included in fio's run time; allow for slow SD cards.
            long layoutAllowance = Math.max(60L, Sizes.parse(c.size as String).intdiv(10L << 20))
            def p = context.processRunner.run(out.command,
                Duration.ofSeconds((c.duration as long) + layoutAllowance + context.timeoutGraceSeconds), context.cancellation)
            out.exitCode = p.exitCode
            String report = Files.exists(json) ? Files.readString(json) : null
            out.rawOutput = report ?: p.output
            out.details = details(Paths.get(c.resolvedDirectory as String))
            if (report) out.measurements = parse(report)

            if (p.cancelled) {
                out.status = RunStatus.CANCELLED
                out.errorMessage = 'cancelled while running'
            } else if (p.timedOut) {
                out.status = RunStatus.TIMED_OUT
                out.errorMessage = 'fio did not exit in time and was killed'
            } else if (p.exitCode != 0) {
                out.status = RunStatus.FAILED
                out.errorMessage = "fio exited with code ${p.exitCode}: ${p.output?.readLines()?.find { it.trim() } ?: ''}".toString()
                if (!report) out.rawOutput = p.output
            } else if (!out.measurements) {
                out.status = RunStatus.FAILED
                out.errorMessage = 'fio produced no results'
            }
        } finally {
            Files.deleteIfExists(data)
            Files.deleteIfExists(json)
        }
        out
    }

    static Map<String, Object> details(Path dir) {
        try {
            FileStore store = Files.getFileStore(dir)
            [directory: dir.toString(), filesystem: store.type(), device: store.name(),
             filesystem_total_mb: store.totalSpace >> 20, filesystem_free_mb: store.usableSpace >> 20]
        } catch (IOException ignored) {
            [directory: dir.toString()]
        }
    }

    /** Throughput, IOPS and latency percentiles for each direction that did I/O. */
    static List<Measurement> parse(String json) {
        def doc
        try { doc = Json.parse(json) } catch (Exception ignored) { return [] }
        Map job = (doc?.jobs ?: [])[0] as Map
        if (!job) return []
        List<Measurement> m = []
        ['read', 'write'].each { String dir ->
            Map d = job[dir] as Map
            if (!d || !(d.io_bytes as long)) return
            def add = { String n, Object v, String unit -> if (v != null) m << new Measurement("${dir}_${n}".toString(), v as double, unit, EXECUTABLE) }
            add('bandwidth_mib_per_second', (d.bw as double) / 1024d, 'MiB/s')
            add('iops', d.iops, 'IO/s')
            add('latency_mean_us', d.lat_ns?.mean != null ? (d.lat_ns.mean as double) / 1000d : null, 'us')
            Map pct = (d.clat_ns?.percentile ?: [:]) as Map
            ['50.000000': 'p50', '95.000000': 'p95', '99.000000': 'p99', '99.900000': 'p99_9'].each { k, label ->
                if (pct[k] != null) add("completion_latency_${label}_us", (pct[k] as double) / 1000d, 'us')
            }
            add('io_mib', (d.io_bytes as double) / (1 << 20), 'MiB')
        }
        m
    }
}
