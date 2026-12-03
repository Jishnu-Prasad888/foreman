package dbo.metrics

import dbo.common.Measurement

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * Samples CPU utilization, temperature and frequency on a fixed interval while
 * a workload runs. Sampling is not free: the interval is recorded with the
 * results so its overhead can be accounted for.
 */
class MetricsSampler {
    final SystemProbe probe
    final long intervalMs

    private final List<Map<String, Object>> samples = Collections.synchronizedList([])
    private ScheduledExecutorService executor
    private CpuTimes lastCpu
    private long startNanos

    MetricsSampler(SystemProbe probe = new SystemProbe(), long intervalMs = 500) {
        if (intervalMs < 50) throw new IllegalArgumentException("sample interval must be >= 50 ms, got ${intervalMs}")
        this.probe = probe
        this.intervalMs = intervalMs
    }

    /**
     * Creates the sampling thread and reads every sensor once, so that
     * {@link #start} is cheap. Call it before a timed start; optional otherwise.
     */
    synchronized void warmUp() {
        if (executor) return
        executor = Executors.newSingleThreadScheduledExecutor({ Runnable r ->
            Thread t = new Thread(r, 'dbo-metrics-sampler')
            t.daemon = true
            t
        } as ThreadFactory)
        executor.submit({ probe.cpuTimes(); probe.cpuTemperatureC(); probe.averageFrequencyMhz() } as Runnable).get()
    }

    synchronized void start() {
        if (startNanos) throw new IllegalStateException('sampler already started')
        warmUp()
        startNanos = System.nanoTime()
        lastCpu = probe.cpuTimes()
        executor.scheduleAtFixedRate(this.&sampleOnce, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
    }

    /** Stops sampling and returns the collected time series. */
    synchronized List<Map<String, Object>> stop() {
        if (executor) {
            executor.shutdownNow()
            executor.awaitTermination(2, TimeUnit.SECONDS)
            executor = null
        }
        new ArrayList<>(samples)
    }

    void sampleOnce() {
        try {
            CpuTimes now = probe.cpuTimes()
            Map<String, Object> s = [t_ms: (System.nanoTime() - startNanos).intdiv(1_000_000L) as long]
            if (now && lastCpu) s.cpu_utilization_percent = now.utilizationSince(lastCpu)
            lastCpu = now
            s.cpu_temperature_c = probe.cpuTemperatureC()
            s.cpu_frequency_mhz = probe.averageFrequencyMhz()
            samples << s
        } catch (Exception ignored) {
            // A failed sample must never kill the sampler thread.
        }
    }

    /** avg/max/min summaries of a sample series, skipping missing readings. */
    static List<Measurement> summarize(List<Map<String, Object>> samples) {
        List<Measurement> out = []
        def add = { String key, String prefix, String unit, List<String> stats ->
            List<Double> vals = samples.collect { it[key] }.findAll { it != null }.collect { it as double }
            if (!vals) return
            if ('avg' in stats) out << new Measurement("${prefix}_avg", (vals.sum() as double) / vals.size(), unit, 'procfs')
            if ('max' in stats) out << new Measurement("${prefix}_max", vals.max(), unit, 'procfs')
            if ('min' in stats) out << new Measurement("${prefix}_min", vals.min(), unit, 'procfs')
        }
        add('cpu_utilization_percent', 'cpu_utilization_percent', '%', ['avg'])
        add('cpu_temperature_c', 'cpu_temperature_c', '°C', ['avg', 'max'])
        add('cpu_frequency_mhz', 'cpu_frequency_mhz', 'MHz', ['avg', 'min'])
        out
    }
}
