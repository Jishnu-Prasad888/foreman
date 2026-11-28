package dbo.agent

import dbo.benchmark.Benchmark
import dbo.benchmark.BenchmarkContext
import dbo.benchmark.BenchmarkRegistry
import dbo.benchmark.BenchmarkRunner
import dbo.benchmark.BenchmarkValidationException
import dbo.common.BenchmarkResult
import dbo.common.Json
import dbo.common.RunStatus
import dbo.common.Version
import dbo.common.http.JsonHttpClient
import dbo.metrics.CpuTimes
import dbo.metrics.SystemInfoCollector
import dbo.metrics.SystemProbe

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Benchmark agent. Pulls work from the controller: it registers, then sends a
 * heartbeat every interval, and each heartbeat response lists runs to start and
 * runs to cancel. The agent opens no listening port.
 *
 * Runs execute one at a time so concurrent workloads never skew each other.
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
    /** Builds the per-run context; tests swap in fakes. */
    Closure<BenchmarkContext> contextFactory = { new BenchmarkContext() }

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
        scheduleTick(0)
        this
    }

    void stop() {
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
         environment  : env]
    }

    private void register() {
        def r = client.post('/api/agent/register', registrationPayload())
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

        def r = client.post('/api/agent/heartbeat', [
            agent_id          : agentId,
            session_id        : sessionId,
            timestamp         : Instant.now().toString(),
            status            : activeRunId ? 'BUSY' : 'IDLE',
            active_run        : activeRunId,
            queued_runs       : liveRuns.size() - (activeRunId ? 1 : 0),
            cpu_usage         : cpu,
            memory_usage      : memUsed,
            load_1m           : probe.loadAverage().load_1m,
            cpu_temperature_c : probe.cpuTemperatureC(),
            known_runs        : (liveRuns.keySet() + unsentResults.keySet()) as List,
        ])
        if (r.status == 409) {
            log.warning('controller asked us to re-register')
            registered = false
            return
        }
        if (!r.ok) throw new IllegalStateException("heartbeat rejected (${r.status}): ${r.error}")

        ((r.body.assignments ?: []) as List<Map>).each { accept(it) }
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
        log.info("accepted run ${runId}: ${a.benchmark} ${a.parameters}")
        worker.submit({ execute(a, ctx) } as Runnable)
    }

    private void execute(Map a, BenchmarkContext ctx) {
        BenchmarkResult result
        activeRunId = ctx.runId
        try {
            Benchmark benchmark
            try {
                benchmark = registry.get(a.benchmark as String)
            } catch (IllegalArgumentException e) {
                result = BenchmarkRunner.notRun(a.benchmark as String, null, a.parameters as Map, ctx, RunStatus.FAILED, e.message)
                return
            }
            if (!ctx.cancelled) reportRunning(ctx.runId)
            Long interval = a.sample_interval_ms as Long
            try {
                result = new BenchmarkRunner(systemInfo, interval).run(benchmark, (a.parameters ?: [:]) as Map, ctx)
            } catch (BenchmarkValidationException e) {
                result = BenchmarkRunner.notRun(benchmark, a.parameters as Map, ctx, RunStatus.FAILED, e.message)
            }
        } catch (Exception e) {
            log.log(Level.WARNING, "run ${ctx.runId} crashed", e)
            result = BenchmarkRunner.notRun(a.benchmark as String, null, a.parameters as Map, ctx, RunStatus.FAILED,
                "agent error: ${e.class.simpleName}: ${e.message}")
        } finally {
            activeRunId = null
            if (result) unsentResults[ctx.runId] = result
            liveRuns.remove(ctx.runId)
            log.info("run ${ctx.runId} finished: ${result?.status}")
            if (!scheduler.isShutdown()) scheduler.execute { flushResults() }
        }
    }

    private void reportRunning(String runId) {
        try {
            client.post('/api/agent/status', [agent_id: agentId, session_id: sessionId, run_id: runId,
                                              state: 'RUNNING', started_at: Instant.now().toString()])
        } catch (IOException e) {
            log.fine("could not report RUNNING for ${runId}: ${e.message}")  // the result will follow anyway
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
