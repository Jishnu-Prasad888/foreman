package dbo.agent

import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkRegistry
import dbo.benchmark.BenchmarkRunner
import dbo.benchmark.BenchmarkValidationException
import dbo.benchmark.PreparedRun
import dbo.common.BenchmarkResult
import dbo.common.Json
import dbo.common.RunStatus
import dbo.common.Version
import dbo.common.http.JsonHttpClient
import dbo.metrics.CpuTimes
import dbo.metrics.SystemInfoCollector
import dbo.metrics.SystemProbe

import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Benchmark agent. Pulls work from the controller: it registers, then sends a
 * heartbeat every interval, and each heartbeat response lists runs to start,
 * coordinated start times, and runs to cancel. The agent opens no listening port.
 *
 * Runs execute one at a time so concurrent workloads never skew each other.
 * A synchronized run is prepared first (validated, environment captured), then
 * reported READY, then started at the controller's chosen instant, translated
 * to the local clock through {@link ClockSync}.
 *
 * Results are kept until the controller acknowledges them and are retried on
 * every heartbeat; the controller de-duplicates by run id.
 */
class Agent {
    private static final Logger log = Logger.getLogger(Agent.name)

    final String agentId
    final String sessionId = UUID.randomUUID().toString()
    final JsonHttpClient client
    final BenchmarkRegistry registry
    final SystemInfoCollector systemInfo
    final ClockSync clockSync = new ClockSync()
    /** Builds the per-run context; tests swap in fakes. */
    Closure<BenchmarkContext> contextFactory = { new BenchmarkContext() }
    /** Longest a prepared run waits for its start time before giving up. */
    Duration maxStartWait = Duration.ofMinutes(15)
    /** Optional iperf3 server for other agents' network tests. */
    IperfServer iperfServer
    /** Address other agents should use to reach this one; default: the address the controller sees. */
    String advertiseAddress

    volatile long heartbeatIntervalMs = 2000
    private volatile boolean registered
    private volatile String activeRunId

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        def t = new Thread(r, 'dbo-agent-heartbeat'); t.daemon = true; t
    }
    private final ExecutorService worker = Executors.newSingleThreadExecutor { r ->
        def t = new Thread(r, 'dbo-agent-worker'); t.daemon = true; t
    }
    /** Every run id ever assigned, so re-sent assignments are ignored. */
    private final Set<String> seenRuns = ConcurrentHashMap.newKeySet()
    /** Queued or running, by run id. */
    private final Map<String, BenchmarkContext> liveRuns = new ConcurrentHashMap<>()
    /** Prepared synchronized runs waiting for a start time, completed by the heartbeat thread. */
    private final Map<String, CompletableFuture<Instant>> startSignals = new ConcurrentHashMap<>()
    /** Finished but not yet acknowledged by the controller, by run id. */
    private final Map<String, BenchmarkResult> unsentResults = new ConcurrentHashMap<>()

    private final SystemProbe probe = new SystemProbe()
    private CpuTimes lastCpu

    Agent(String agentId, JsonHttpClient client, BenchmarkRegistry registry,
          SystemInfoCollector systemInfo = new SystemInfoCollector()) {
        this.agentId = agentId
        this.client = client
        this.registry = registry
        this.systemInfo = systemInfo
    }

    Agent start() {
        lastCpu = probe.cpuTimes()
        // Queued ahead of any real run on the single worker thread.
        worker.submit({ warmUp() } as Runnable)
        scheduleTick(0)
        this
    }

    /**
     * Runs a no-op benchmark through prepare, a timed wait and execute, so the
     * first real run's start is not delayed by class loading and call-site
     * linking (measured at ~40-60 ms on a cold JVM, versus ~1 ms warm).
     */
    private void warmUp() {
        try {
            def ctx = new BenchmarkContext(runId: 'warmup', agentId: agentId, experimentId: 'warmup')
            def runner = new BenchmarkRunner(systemInfo, 50L)
            def prepared = runner.prepare(new WarmupBenchmark(), [:], ctx)
            clockSync.toLocal(Instant.now())
            sleepUntil(Instant.now().plusMillis(5), ctx)
            def result = runner.execute(prepared)
            synchronization(Instant.now(), result.startedAt)
            result.toMap()
        } catch (Exception e) {
            log.log(Level.FINE, 'warm-up run failed (harmless)', e)
        }
    }

    void stop() {
        iperfServer?.stop()
        liveRuns.values()*.cancel()
        scheduler.shutdownNow()
        worker.shutdown()
        worker.awaitTermination(15, TimeUnit.SECONDS)
        flushResults()
    }

    boolean isRegistered() { registered }

    private void scheduleTick(long delayMs) {
        if (scheduler.isShutdown()) return
        scheduler.schedule({ tick() } as Runnable, delayMs, TimeUnit.MILLISECONDS)
    }

    /** One loop iteration: (re-)register if needed, heartbeat, flush results. */
    private void tick() {
        boolean failed = false
        try {
            iperfServer?.ensureRunning()
            if (!registered) register()
            heartbeat()
            flushResults()
        } catch (IOException e) {
            log.warning("controller unreachable at ${client.base}: ${e.message ?: e.class.simpleName}")
            failed = true
        } catch (Exception e) {
            log.log(Level.WARNING, 'agent loop error', e)
        } finally {
            // Back off while the controller is unreachable; the interval may have just changed on registration.
            scheduleTick(failed ? Math.min(heartbeatIntervalMs * 2, 30_000L) : heartbeatIntervalMs)
        }
    }

    Map<String, Object> registrationPayload() {
        Map<String, Object> env = systemInfo.collect()
        def runner = new BenchmarkContext().processRunner
        [agent_id     : agentId,
         session_id   : sessionId,
         agent_version: Version.DBO,
         protocol     : Version.PROTOCOL,
         hostname     : env.hostname,
         os           : env.os,
         kernel       : env.kernel,
         architecture : env.architecture,
         hardware     : env.hardware_model,
         cpu          : [model: env.cpu_model, cores: env.cpu_cores, governor: env.cpu_governor],
         memory       : env.memory,
         capabilities : registry.all().findAll { runner.which(it.tool) }*.name,
         benchmarks   : registry.all().collectEntries { [(it.name): [tool: it.tool, available: runner.which(it.tool) != null]] },
         services     : iperfServer ? [iperf3: iperfServer.describe()] : [:],
         advertise_address: advertiseAddress,
         environment  : env]
    }

    /** POST that also feeds the clock-offset estimate from the response's server_time. */
    private JsonHttpClient.Response timedPost(String path, Map body) {
        Instant sent = Instant.now()
        def r = client.post(path, body)
        Instant received = Instant.now()
        if (r.ok && r.body instanceof Map && r.body.server_time) {
            clockSync.record(sent, received, Instant.parse(r.body.server_time as String))
        }
        r
    }

    private void register() {
        def r = timedPost('/api/agent/register', registrationPayload())
        if (!r.ok) throw new IllegalStateException("registration rejected (${r.status}): ${r.error}")
        heartbeatIntervalMs = (r.body.heartbeat_interval_ms ?: heartbeatIntervalMs) as long
        registered = true
        log.info("registered with ${client.base} as ${agentId}; heartbeat every ${heartbeatIntervalMs} ms")
    }

    private void heartbeat() {
        CpuTimes now = probe.cpuTimes()
        Double cpu = now && lastCpu ? now.utilizationSince(lastCpu) : null
        lastCpu = now
        Map mem = probe.memoryMb()
        Double memUsed = mem.total_mb ? 100d * (mem.total_mb - (mem.available_mb ?: 0)) / mem.total_mb : null
        def clock = clockSync.best()

        def r = timedPost('/api/agent/heartbeat', [
            agent_id          : agentId,
            session_id        : sessionId,
            timestamp         : Instant.now().toString(),
            status            : activeRunId ? 'BUSY' : (startSignals ? 'READY' : 'IDLE'),
            active_run        : activeRunId,
            queued_runs       : liveRuns.size() - (activeRunId ? 1 : 0),
            cpu_usage         : cpu,
            memory_usage      : memUsed,
            load_1m           : probe.loadAverage().load_1m,
            cpu_temperature_c : probe.cpuTemperatureC(),
            cpu_frequency_mhz : probe.averageFrequencyMhz(),
            clock_offset_ms   : clock?.offsetMs,
            clock_rtt_ms      : clock?.rttMs,
            services          : iperfServer ? [iperf3: iperfServer.describe()] : [:],
            known_runs        : (liveRuns.keySet() + unsentResults.keySet()) as List,
            ready_runs        : startSignals.keySet() as List,
        ])
        if (r.status == 409) {
            log.warning('controller asked us to re-register')
            registered = false
            return
        }
        if (!r.ok) throw new IllegalStateException("heartbeat rejected (${r.status}): ${r.error}")

        ((r.body.assignments ?: []) as List<Map>).each { accept(it) }
        ((r.body.start ?: []) as List<Map>).each { s ->
            startSignals[s.run_id as String]?.complete(Instant.parse(s.start_at as String))
        }
        ((r.body.cancel ?: []) as List<String>).each { id -> liveRuns[id]?.cancel() }
    }

    private void accept(Map a) {
        String runId = a.run_id
        if (!seenRuns.add(runId)) return
        BenchmarkContext ctx = contextFactory.call()
        ctx.runId = runId
        ctx.experimentId = a.experiment_id ?: 'adhoc'
        ctx.agentId = agentId
        liveRuns[runId] = ctx
        log.info("accepted run ${runId}: ${a.benchmark} ${a.parameters}${a.synchronized ? ' (synchronized)' : ''}")
        worker.submit({ execute(a, ctx) } as Runnable)
    }

    private void execute(Map a, BenchmarkContext ctx) {
        BenchmarkResult result = null
        Map params = (a.parameters ?: [:]) as Map
        try {
            Benchmark benchmark
            try {
                benchmark = registry.get(a.benchmark as String)
            } catch (IllegalArgumentException e) {
                result = BenchmarkRunner.notRun(a.benchmark as String, null, params, ctx, RunStatus.FAILED, e.message)
                return
            }
            def runner = new BenchmarkRunner(systemInfo, a.sample_interval_ms as Long)
            PreparedRun prepared
            try {
                prepared = runner.prepare(benchmark, params, ctx)
            } catch (BenchmarkValidationException e) {
                result = BenchmarkRunner.notRun(benchmark, params, ctx, RunStatus.FAILED, e.message)
                return
            }

            Instant scheduled = null
            if (a.synchronized) {
                scheduled = awaitStart(ctx)
                if (scheduled == null && !ctx.cancelled) {
                    result = BenchmarkRunner.notRun(benchmark, params, ctx, RunStatus.FAILED,
                        "no start time received within ${maxStartWait.toMinutes()} min of being ready")
                    return
                }
            }
            activeRunId = ctx.runId
            if (!ctx.cancelled) reportAsync(ctx.runId, 'RUNNING')
            result = runner.execute(prepared)
            if (scheduled) result.synchronization = synchronization(scheduled, result.startedAt)
        } catch (Exception e) {
            log.log(Level.WARNING, "run ${ctx.runId} crashed", e)
            result = BenchmarkRunner.notRun(a.benchmark as String, null, params, ctx, RunStatus.FAILED,
                "agent error: ${e.class.simpleName}: ${e.message}")
        } finally {
            activeRunId = null
            startSignals.remove(ctx.runId)
            if (result) unsentResults[ctx.runId] = result
            liveRuns.remove(ctx.runId)
            log.info("run ${ctx.runId} finished: ${result?.status}")
            if (!scheduler.isShutdown()) scheduler.execute { flushResults() }
        }
    }

    /**
     * Reports READY, waits for the controller's start time, then sleeps until
     * that instant on the local clock. Returns the scheduled start (controller
     * clock), or null if cancelled or no start time arrived in time.
     */
    private Instant awaitStart(BenchmarkContext ctx) {
        def signal = new CompletableFuture<Instant>()
        startSignals[ctx.runId] = signal
        reportAsync(ctx.runId, 'READY')
        long giveUp = System.nanoTime() + maxStartWait.toNanos()
        Instant startAt = null
        while (startAt == null) {
            if (ctx.cancelled || System.nanoTime() - giveUp > 0) return null
            try { startAt = signal.get(50, TimeUnit.MILLISECONDS) } catch (java.util.concurrent.TimeoutException ignored) { }
        }
        startSignals.remove(ctx.runId)
        sleepUntil(clockSync.toLocal(startAt), ctx)
        startAt
    }

    /** Coarse sleep, then a short spin, so the start lands within a few hundred microseconds. */
    private static void sleepUntil(Instant localTarget, BenchmarkContext ctx) {
        long remainingNanos = Math.round((ClockSync.epochMs(localTarget) - ClockSync.epochMs(Instant.now())) * 1e6d)
        long deadline = System.nanoTime() + remainingNanos
        while (!ctx.cancelled) {
            long left = deadline - System.nanoTime()
            if (left <= 0) return
            if (left > 2_000_000L) {
                LockSupport.parkNanos(Math.min(left - 1_000_000L, 50_000_000L))
            } else {
                Thread.onSpinWait()
            }
        }
    }

    private Map<String, Object> synchronization(Instant scheduled, Instant localStart) {
        def clock = clockSync.best()
        Instant actual = clockSync.toController(localStart)
        [scheduled_start_at  : scheduled.toString(),
         actual_start_at     : actual.toString(),
         start_error_ms      : ClockSync.epochMs(actual) - ClockSync.epochMs(scheduled),
         clock_offset_ms     : clock?.offsetMs,
         clock_uncertainty_ms: clock ? clock.rttMs / 2d : null,
         local_start_at      : localStart.toString()]
    }

    /** Status reports are best-effort and off the worker thread; heartbeats carry the same state. */
    private void reportAsync(String runId, String state) {
        if (scheduler.isShutdown()) return
        Instant at = Instant.now()
        scheduler.execute {
            try {
                client.post('/api/agent/status', [agent_id: agentId, session_id: sessionId, run_id: runId,
                                                  state: state, started_at: state == 'RUNNING' ? at.toString() : null])
            } catch (IOException e) {
                log.fine("could not report ${state} for ${runId}: ${e.message}")
            }
        }
    }

    /** Sends unacknowledged results. Safe to call repeatedly; the controller de-duplicates. */
    synchronized void flushResults() {
        if (!registered) return
        unsentResults.each { String runId, BenchmarkResult result ->
            try {
                def r = client.post('/api/agent/result', [agent_id: agentId, session_id: sessionId,
                                                          run_id: runId, result: result.toMap()])
                if (r.ok) {
                    unsentResults.remove(runId)
                } else if (r.status == 409) {
                    registered = false
                } else if (r.status in [400, 403, 404]) {
                    // The controller will never accept it (e.g. it restarted and forgot the run).
                    log.warning("controller rejected result for ${runId} (${r.status}: ${r.error}); dropping it:\n${Json.write(result)}")
                    unsentResults.remove(runId)
                }
            } catch (IOException e) {
                log.fine("result for ${runId} not sent yet: ${e.message}")
            }
        }
    }
}
