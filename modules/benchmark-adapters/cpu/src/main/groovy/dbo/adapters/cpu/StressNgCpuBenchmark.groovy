package dbo.adapters.cpu

import dbo.benchmark.AdapterOutput
import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkValidationException
import dbo.benchmark.process.ProcessOutcome
import dbo.common.RunStatus

import java.time.Duration

/**
 * CPU workload via stress-ng's cpu stressor.
 *
 * Configuration:
 *   duration   seconds, 1..context.maxDurationSeconds (default 60)
 *   workers    "all" or 1..cores*maxWorkersPerCore (default "all")
 *   cpuMethod  stress-ng --cpu-method name (default "matrixprod"; a fixed method keeps
 *              runs comparable, unlike stress-ng's default "all" which cycles methods)
 */
class StressNgCpuBenchmark implements Benchmark {
    static final String EXECUTABLE = 'stress-ng'
    static final Set<String> KEYS = ['duration', 'workers', 'cpuMethod'] as Set
    static final Map<String, Object> DEFAULTS = [duration: 60, workers: 'all', cpuMethod: 'matrixprod'].asImmutable()

    final String name = 'cpu'
    final String tool = EXECUTABLE

    @Override
    Map<String, Object> validate(Map<String, Object> configuration, BenchmarkContext context) {
        List<String> problems = []
        Map<String, Object> c = new LinkedHashMap<>(DEFAULTS)
        configuration.each { k, v -> if (v != null) c[k as String] = v }

        (configuration.keySet() - KEYS).each { problems << "unknown parameter '${it}' (allowed: ${KEYS.join(', ')})".toString() }

        Integer duration = asInt(c.duration)
        if (duration == null || duration < 1 || duration > context.maxDurationSeconds) {
            problems << "duration must be an integer between 1 and ${context.maxDurationSeconds} seconds, got '${c.duration}'".toString()
        } else {
            c.duration = duration
        }

        int maxWorkers = context.availableCores * context.maxWorkersPerCore
        if (c.workers != 'all') {
            Integer w = asInt(c.workers)
            if (w == null || w < 1 || w > maxWorkers) {
                problems << "workers must be 'all' or an integer between 1 and ${maxWorkers}, got '${c.workers}'".toString()
            } else {
                c.workers = w
            }
        }

        if (!(c.cpuMethod instanceof String) || !(c.cpuMethod ==~ /[a-z0-9][a-z0-9_-]{0,31}/)) {
            problems << "cpuMethod must be a stress-ng method name such as 'matrixprod', got '${c.cpuMethod}'".toString()
        }

        if (!context.processRunner.which(EXECUTABLE)) {
            problems << "${EXECUTABLE} not found on PATH (install it with: sudo apt install stress-ng)".toString()
        }

        if (problems) throw new BenchmarkValidationException(problems)
        c.resolvedWorkers = c.workers == 'all' ? context.availableCores : c.workers
        c
    }

    List<String> buildCommand(Map<String, Object> c) {
        [EXECUTABLE,
         '--cpu', (c.workers == 'all' ? 0 : c.workers).toString(),
         '--cpu-method', c.cpuMethod as String,
         '--timeout', "${c.duration}s".toString(),
         '--metrics-brief']
    }

    @Override
    AdapterOutput execute(BenchmarkContext context, Map<String, Object> c) {
        def out = new AdapterOutput(command: buildCommand(c))
        out.toolVersion = toolVersion(context)

        Duration timeout = Duration.ofSeconds((c.duration as int) + context.timeoutGraceSeconds)
        ProcessOutcome p = context.processRunner.run(out.command, timeout, context.cancellation)
        out.exitCode = p.exitCode
        out.rawOutput = p.output

        def parsed = StressNgMetricsParser.parse(p.output, 'cpu')
        if (parsed) {
            out.measurements = parsed.measurements
            out.warnings.addAll(parsed.warnings)
        }

        if (p.cancelled) {
            out.status = RunStatus.CANCELLED
            out.errorMessage = 'cancelled while running'
        } else if (p.timedOut) {
            out.status = RunStatus.TIMED_OUT
            out.errorMessage = "stress-ng did not exit within ${timeout.seconds}s and was killed".toString()
        } else if (p.exitCode != 0) {
            out.status = RunStatus.FAILED
            out.errorMessage = "stress-ng exited with code ${p.exitCode}".toString()
        } else if (!parsed) {
            out.status = RunStatus.FAILED
            out.errorMessage = 'stress-ng exited successfully but no metrics table was found in its output'
        }
        out
    }

    private static String toolVersion(BenchmarkContext context) {
        try {
            StressNgMetricsParser.parseVersion(
                context.processRunner.run([EXECUTABLE, '--version'], Duration.ofSeconds(10), context.cancellation).output)
        } catch (Exception ignored) {
            null
        }
    }

    private static Integer asInt(Object v) {
        if (v instanceof Integer || v instanceof Long || v instanceof Short) return v as Integer
        if (v instanceof String && v.isInteger()) return v as Integer
        if (v instanceof BigDecimal) {
            try { return v.intValueExact() } catch (ArithmeticException ignored) { return null }
        }
        null
    }
}
