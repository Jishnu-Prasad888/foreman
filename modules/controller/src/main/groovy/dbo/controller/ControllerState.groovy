package dbo.controller

import dbo.common.Ids
import dbo.common.RunStatus
import dbo.controller.store.Store
import dbo.reporting.DeviceComparison
import dbo.reporting.ExperimentReport
import dbo.reporting.MetricHistory

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.logging.Logger

/**
 * Agent registry, run lifecycle and experiment scheduling. All protocol
 * decisions live here, behind plain method calls, so they can be tested
 * without HTTP or real time. Every method is synchronized: the controller
 * handles a handful of agents, not thousands.
 *
 * Delivery is at-least-once in both directions and made idempotent by run id:
 * an ASSIGNED run is re-sent on each heartbeat until the agent reports it as
 * known, and a duplicate result for a finished run is acknowledged and ignored.
 *
 * {@link #tick} advances experiments and fails runs whose agent went OFFLINE;
 * the server calls it a few times a second.
 *
 * With a {@link Store}, every change is written through before the method
 * returns, and a new instance reloads agents and unfinished work, so a
 * controller restart loses nothing. Finished runs and experiments are then
 * dropped from memory and read back from the store when asked for.
 */
class ControllerState {
    private static final Logger log = Logger.getLogger(ControllerState.name)
    static final String ID_PATTERN = /[A-Za-z0-9][A-Za-z0-9._-]{0,63}/
    static final int MAX_RUNS_PER_EXPERIMENT = 1000

    final Clock clock
    final long heartbeatIntervalMs
    /** Durable storage; null keeps everything in memory (tests, throwaway controllers). */
    final Store store
    /**
     * How far ahead a coordinated start is scheduled. Agents learn it on their
     * next heartbeat, so it must exceed one interval plus network delay.
     */
    long startLeadMs

    private final Map<String, AgentRecord> agents = new LinkedHashMap<>()
    private final Map<String, RunRecord> runs = new LinkedHashMap<>()
    private final Map<String, ExperimentRecord> experiments = new LinkedHashMap<>()

    /** What was last written for each record, to write only what changed. */
    private final Map<String, String> savedPrints = [:]
    private final Map<String, Instant> savedLastSeen = [:]
    private Instant lastStoreWarning

    ControllerState(Clock clock = Clock.systemUTC(), long heartbeatIntervalMs = 2000, Store store = null) {
        this.clock = clock
        this.heartbeatIntervalMs = heartbeatIntervalMs
        this.store = store
        this.startLeadMs = 2 * heartbeatIntervalMs + 1000
        if (store) recover()
    }

    // ---- agent-facing ------------------------------------------------------

    synchronized Map<String, Object> register(Map payload, String remoteAddress = null) {
        String agentId = requireId(payload.agent_id, 'agent_id')
        String sessionId = require(payload.session_id, 'session_id')
        Instant now = clock.instant()

        AgentRecord existing = agents[agentId]
        if (existing && existing.sessionId != sessionId) handleAgentRestart(existing)

        agents[agentId] = new AgentRecord(
            agentId: agentId, sessionId: sessionId,
            info: (payload.findAll { k, v -> !(k in ['agent_id', 'session_id']) }) as Map,
            registeredAt: existing?.sessionId == sessionId ? existing.registeredAt : now,
            lastSeen: now, remoteAddress: remoteAddress)
        log.info("agent ${agentId} registered (session ${sessionId})")
        flush()
        [agent_id: agentId, heartbeat_interval_ms: heartbeatIntervalMs, server_time: now.toString()]
    }

    /**
     * Records a heartbeat and returns work for the agent: runs to start
     * (assignments), coordinated start times, and runs to cancel. Also carries
     * the controller's time so the agent can estimate its clock offset.
     * @throws ApiException 409 if the agent must re-register (unknown, or a different session)
     */
    synchronized Map<String, Object> heartbeat(Map payload) {
        AgentRecord agent = sessionAgent(payload)
        Instant now = clock.instant()
        agent.lastSeen = now
        agent.lastHeartbeat = payload.findAll { k, v -> !(k in ['agent_id', 'session_id', 'known_runs', 'ready_runs']) } as Map
        agent.recordTelemetry(now, agent.lastHeartbeat)

        List<RunRecord> mine = runs.values().findAll { it.agentId == agent.agentId }
        // State the agent reports in its heartbeat backs up the separate status calls, which may be lost.
        ((payload.ready_runs ?: []) as List).each { id -> markReady(mine.find { it.runId == id }) }
        if (payload.active_run) markRunning(mine.find { it.runId == payload.active_run }, null)

        Set<String> known = ((payload.known_runs ?: []) as List).collect { it as String } as Set
        List<Map> assignments = []
        mine.findAll { it.state == RunState.QUEUED || (it.state == RunState.ASSIGNED && !(it.runId in known)) }
            .findAll { !it.cancelRequested }
            .each { r ->
                if (r.state == RunState.QUEUED) {
                    r.state = RunState.ASSIGNED
                    r.assignedAt = now
                }
                assignments << withTarget(r)
            }

        List<Map> start = mine.findAll { it.state == RunState.READY && it.scheduledStartAt && !it.cancelRequested }
                              .collect { [run_id: it.runId, start_at: it.scheduledStartAt.toString()] }
        List<String> cancel = mine.findAll { it.cancelRequested && !it.state.terminal }*.runId
        flush()
        [assignments: assignments, start: start, cancel: cancel, server_time: now.toString()]
    }

    synchronized Map<String, Object> reportStatus(Map payload) {
        AgentRecord agent = sessionAgent(payload)
        agent.lastSeen = clock.instant()
        RunRecord run = agentRun(agent, payload.run_id)
        if (payload.state == 'READY') markReady(run)
        if (payload.state == 'RUNNING') markRunning(run, payload.started_at ? Instant.parse(payload.started_at as String) : null)
        flush()
        [run_id: run.runId, state: run.state.name()]
    }

    /** Idempotent: a repeated result for a finished run is acknowledged without changes. */
    synchronized Map<String, Object> acceptResult(Map payload) {
        AgentRecord agent = sessionAgent(payload)
        agent.lastSeen = clock.instant()
        Map result = payload.result as Map
        if (!result) throw new ApiException(400, 'missing result')
        RunRecord run = agentRun(agent, result.run_id ?: payload.run_id, true)

        if (run.state.terminal && run.result != null) {
            return [run_id: run.runId, state: run.state.name(), duplicate: true]
        }

        RunStatus status
        try {
            status = RunStatus.valueOf(result.status as String)
        } catch (Exception ignored) {
            throw new ApiException(400, "invalid result status '${result.status}'")
        }
        // A result can arrive after the controller gave up on the agent; the real outcome wins.
        run.result = result
        run.state = RunState.valueOf(status.name())
        // Keep the controller's reason when it asked for the cancellation.
        run.errorMessage = run.cancelRequested && run.errorMessage ? run.errorMessage : result.error_message
        Map exec = (result.execution ?: [:]) as Map
        run.startedAt = exec.started_at ? Instant.parse(exec.started_at as String) : run.startedAt
        run.finishedAt = exec.finished_at ? Instant.parse(exec.finished_at as String) : clock.instant()
        log.info("run ${run.runId} on ${agent.agentId}: ${run.state}")
        flush()
        [run_id: run.runId, state: run.state.name(), duplicate: false]
    }

    // ---- user-facing: runs -------------------------------------------------

    synchronized Map<String, Object> submitRun(Map payload) {
        String agentId = requireId(payload.agent_id, 'agent_id')
        if (!agents.containsKey(agentId)) throw new ApiException(404, "unknown agent '${agentId}'")
        String benchmark = requireId(payload.benchmark, 'benchmark')
        Map params = parameters(payload)
        Long interval = sampleInterval(payload)
        checkTargetAgent(params)
        String experimentId = payload.experiment_id ? requireId(payload.experiment_id, 'experiment_id') : 'adhoc'

        // Agents validate parameters themselves: the controller doesn't know adapters (§19.3).
        def run = new RunRecord(
            runId: Ids.newRunId(clock.instant()), experimentId: experimentId, agentId: agentId,
            benchmark: benchmark, parameters: params, sampleIntervalMs: interval, createdAt: clock.instant())
        runs[run.runId] = run
        flush()
        run.toMap()
    }

    synchronized Map<String, Object> cancelRun(String runId) {
        RunRecord run = findRun(runId)
        cancel(run, 'cancelled by user')
        flush()
        run.toMap()
    }

    synchronized List<Map<String, Object>> listAgents() {
        Instant now = clock.instant()
        agents.values().collect { it.toMap(now, heartbeatIntervalMs) }
    }

    /** Newest first; any filter may be null. */
    synchronized List<Map<String, Object>> listRuns(String agentId = null, String benchmark = null, String experimentId = null,
                                                    int limit = 200) {
        if (store) return store.listRuns(agentId, benchmark, experimentId, limit)*.toMap()
        runs.values().findAll { r ->
            (!agentId || r.agentId == agentId) && (!benchmark || r.benchmark == benchmark) && (!experimentId || r.experimentId == experimentId)
        }.reverse().take(limit)*.toMap()
    }

    synchronized Map<String, Object> getRun(String runId) {
        findRun(runId).toMap(true)
    }

    /**
     * The agent's recent heartbeat readings (about an hour at the default
     * interval), oldest first; only points after {@code since} if given.
     */
    synchronized Map<String, Object> agentTelemetry(String agentId, String since) {
        AgentRecord a = agents[agentId]
        if (!a) throw new ApiException(404, "unknown agent '${agentId}'")
        Instant after
        try {
            after = since ? Instant.parse(since) : null
        } catch (Exception ignored) {
            throw new ApiException(400, 'since must be an ISO-8601 instant')
        }
        [agent_id: agentId, heartbeat_interval_ms: heartbeatIntervalMs,
         points: (after ? a.telemetry.findAll { Instant.parse(it.t as String).isAfter(after) } : a.telemetry) as List]
    }

    synchronized AgentStatus agentStatus(String agentId) {
        agents[agentId]?.status(clock.instant(), heartbeatIntervalMs)
    }

    // ---- user-facing: experiments ------------------------------------------

    /**
     * Creates an experiment and all its runs (PENDING). Rounds:
     * sequential = one run per round (each repetition visits every agent in turn);
     * parallel / synchronized = one round per repetition with every target.
     */
    synchronized Map<String, Object> createExperiment(Map payload) {
        List<String> problems = []
        String name = payload.name ? requireId(payload.name, 'name') : 'experiment'
        String benchmark = requireId(payload.benchmark, 'benchmark')
        Map params = parameters(payload)
        Long interval = sampleInterval(payload)
        checkTargetAgent(params)

        def targets = payload.targets
        if (!(targets instanceof List) || !targets) {
            throw new ApiException(400, 'targets must be a non-empty list of agent ids')
        }
        targets.each { if (!(it instanceof String) || !agents.containsKey(it)) problems << "unknown agent '${it}'".toString() }
        if (targets.unique(false).size() != targets.size()) problems << 'targets contains duplicates'

        String mode = payload.mode ?: 'parallel'
        if (!(mode in ExperimentRecord.MODES)) problems << "mode must be one of ${ExperimentRecord.MODES.join(', ')}".toString()
        int reps = intField(payload, 'repetitions', 1, 1, 100, problems)
        int cooldown = intField(payload, 'cooldown_seconds', 0, 0, 3600, problems)
        int prepareTimeout = intField(payload, 'prepare_timeout_seconds', 60, 5, 3600, problems)
        if (!problems && targets.size() * reps > MAX_RUNS_PER_EXPERIMENT) {
            problems << "experiment would create more than ${MAX_RUNS_PER_EXPERIMENT} runs".toString()
        }
        if (problems) throw new ApiException(problems.any { it.startsWith('unknown agent') } ? 404 : 400, problems.join('; '))

        Instant now = clock.instant()
        String id = "exp-${Ids.newRunId(now).substring(4)}"
        def exp = new ExperimentRecord(
            experimentId: id, name: name, description: payload.description as String, benchmark: benchmark,
            parameters: params, targets: targets as List<String>, mode: mode, repetitions: reps,
            cooldownSeconds: cooldown, sampleIntervalMs: interval, prepareTimeoutSeconds: prepareTimeout,
            definition: new LinkedHashMap(payload), createdAt: now)

        Closure<RunRecord> newRun = { String agentId, int rep, int round ->
            def r = new RunRecord(
                runId: Ids.newRunId(now), experimentId: id, agentId: agentId, benchmark: benchmark,
                parameters: params, sampleIntervalMs: interval, repetition: rep, round: round,
                coordinated: mode == 'synchronized', state: RunState.PENDING, createdAt: now)
            runs[r.runId] = r
            r
        }
        if (mode == 'sequential') {
            (0..<reps).each { rep ->
                targets.each { agentId -> exp.rounds << [newRun(agentId as String, rep, exp.rounds.size()).runId] }
            }
        } else {
            (0..<reps).each { rep ->
                int round = exp.rounds.size()
                exp.rounds << targets.collect { newRun(it as String, rep, round).runId }
            }
        }
        experiments[id] = exp
        flush()
        log.info("experiment ${id} (${name}): ${benchmark} on ${targets.join(', ')}, ${mode}, ${reps} repetition(s)")
        tick()
        experimentMap(exp)
    }

    synchronized Map<String, Object> cancelExperiment(String id) {
        ExperimentRecord exp = experiment(id)
        if (exp.state.terminal) return experimentMap(exp)
        exp.rounds.flatten().each { cancel(runs[it as String], 'experiment cancelled') }
        exp.state = ExperimentState.CANCELLED
        exp.finishedAt = clock.instant()
        Map<String, Object> m = experimentMap(exp)
        flush()
        m
    }

    /** Newest first. */
    synchronized List<Map<String, Object>> listExperiments(int limit = 200) {
        if (store) {
            List<ExperimentRecord> list = store.listExperiments(limit)
            Map<String, Map<String, Integer>> counts = store.runCounts(list*.experimentId)
            return list.collect { e ->
                Map c = counts[e.experimentId]
                e.toMap().findAll { k, v -> k != 'definition' } +
                    [runs_total: c.total, runs_completed: c.completed, runs_failed: c.failed]
            }
        }
        experiments.values().collect { e ->
            List<RunRecord> rs = experimentRuns(e)
            e.toMap().findAll { k, v -> k != 'definition' } +
                [runs_total: rs.size(), runs_completed: rs.count { it.state == RunState.COMPLETED },
                 runs_failed: rs.count { it.state.terminal && it.state != RunState.COMPLETED }]
        }.reverse().take(limit)
    }

    synchronized Map<String, Object> getExperiment(String id) {
        experimentMap(experiment(id))
    }

    synchronized Map<String, Object> experimentReport(String id) {
        ExperimentRecord exp = experiment(id)
        ExperimentReport.build(exp.toMap(), experimentRuns(exp).collect { it.toMap(true) })
    }

    // ---- history and comparisons ---------------------------------------------

    /** One metric across completed runs, newest first, with per-agent statistics. */
    synchronized Map<String, Object> metricHistory(String benchmark, String metric, String agentId, int limit) {
        requireId(benchmark, 'benchmark')
        require(metric, 'metric')
        List<Map> points
        if (store) {
            points = store.metricHistory(agentId, benchmark, metric, limit)
        } else {
            points = runs.values().findAll { r ->
                r.state == RunState.COMPLETED && r.benchmark == benchmark && (!agentId || r.agentId == agentId) && r.result?.measurements?.get(metric)
            }.sort { it.startedAt }.reverse().take(limit).collect { r ->
                Map m = r.result.measurements[metric] as Map
                [run_id: r.runId, experiment_id: r.experimentId, agent_id: r.agentId, benchmark: r.benchmark, parameters: r.parameters,
                 started_at: r.startedAt?.toString(), tool_version: r.result.benchmark?.tool_version, value: m.value as Double, unit: m.unit]
            } as List<Map>
        }
        MetricHistory.build(benchmark, metric, points)
    }

    /** Metrics recorded for a benchmark, for choosing what to chart. */
    synchronized List<String> metricNames(String benchmark, String agentId) {
        if (store) return store.metricNames(benchmark, agentId)
        runs.values().findAll { (!benchmark || it.benchmark == benchmark) && (!agentId || it.agentId == agentId) }
            .collectMany { ((it.result?.measurements ?: [:]) as Map).keySet() as List<String> }.unique().sort()
    }

    /** Devices compared across all their completed runs of a benchmark, grouped by parameters. */
    synchronized Map<String, Object> compareAgents(String benchmark, List<String> agentIds, int limit) {
        requireId(benchmark, 'benchmark')
        if (!agentIds) throw new ApiException(400, 'agents is required (comma-separated agent ids)')
        agentIds.each { requireId(it, 'agents') }
        List<RunRecord> completed = store ? store.completedRuns(benchmark, agentIds, limit) :
            runs.values().findAll { it.state == RunState.COMPLETED && it.benchmark == benchmark && it.agentId in agentIds }
                .sort { it.startedAt }.reverse().take(limit)
        DeviceComparison.build(benchmark, agentIds, completed.collect { it.toMap(true) })
    }

    // ---- scheduling --------------------------------------------------------

    synchronized void tick() {
        Instant now = clock.instant()
        failRunsOfOfflineAgents(now)
        experiments.values().findAll { !it.state.terminal }.each { advance(it, now) }
        flush()
    }

    /**
     * A run cannot finish while its agent is OFFLINE (12 missed heartbeats), so
     * fail it rather than block its experiment forever. A late result still wins.
     */
    private void failRunsOfOfflineAgents(Instant now) {
        runs.values().findAll { r ->
            (r.state.withAgent || (r.state == RunState.QUEUED && r.round != null)) &&
                agents[r.agentId]?.status(now, heartbeatIntervalMs) == AgentStatus.OFFLINE
        }.each { r ->
            r.state = RunState.FAILED
            r.finishedAt = now
            r.errorMessage = "agent offline: no heartbeat since ${agents[r.agentId].lastSeen}".toString()
            log.warning("run ${r.runId}: ${r.errorMessage}")
        }
    }

    private void advance(ExperimentRecord exp, Instant now) {
        if (exp.state == ExperimentState.QUEUED) {
            exp.state = ExperimentState.RUNNING
            exp.startedAt = now
            releaseRound(exp, 0, now)
        }
        while (true) {
            List<RunRecord> round = exp.rounds[exp.currentRound].collect { runs[it] }
            if (exp.mode == 'synchronized' && !exp.roundStartScheduled) coordinateStart(exp, round, now)
            if (!round.every { it.state.terminal }) return

            if (exp.currentRound == exp.rounds.size() - 1) {
                finish(exp, now)
                return
            }
            if (exp.nextRoundNotBefore == null) exp.nextRoundNotBefore = now.plusSeconds(exp.cooldownSeconds)
            if (now.isBefore(exp.nextRoundNotBefore)) return
            releaseRound(exp, exp.currentRound + 1, now)
        }
    }

    private void releaseRound(ExperimentRecord exp, int index, Instant now) {
        exp.currentRound = index
        exp.roundReleasedAt = now
        exp.nextRoundNotBefore = null
        exp.roundStartScheduled = false
        exp.rounds[index].each { id ->
            RunRecord r = runs[id]
            if (r.state == RunState.PENDING) r.state = RunState.QUEUED
        }
        failRunsOfOfflineAgents(now)
    }

    /**
     * Prepare-and-start (§8.2): once every live run in the round is READY, pick
     * a start time far enough ahead for all agents to hear about it. Agents
     * that are not READY within the prepare timeout are dropped from the round.
     */
    private void coordinateStart(ExperimentRecord exp, List<RunRecord> round, Instant now) {
        List<RunRecord> live = round.findAll { !it.state.terminal && !it.cancelRequested }
        if (!live) return
        if (!live.every { it.state == RunState.READY }) {
            if (Duration.between(exp.roundReleasedAt, now).seconds < exp.prepareTimeoutSeconds) return
            live.findAll { it.state != RunState.READY }.each {
                cancel(it, "not ready within ${exp.prepareTimeoutSeconds}s; dropped from round ${exp.currentRound}".toString())
            }
            live = live.findAll { it.state == RunState.READY }
            if (!live) return
        }
        Instant startAt = now.plusMillis(startLeadMs)
        live.each { it.scheduledStartAt = startAt }
        exp.roundStartScheduled = true
        log.info("experiment ${exp.experimentId} round ${exp.currentRound}: ${live.size()} agent(s) start at ${startAt}")
    }

    private void finish(ExperimentRecord exp, Instant now) {
        List<RunRecord> rs = experimentRuns(exp)
        int completed = rs.count { it.state == RunState.COMPLETED }
        exp.state = completed == rs.size() ? ExperimentState.COMPLETED :
            completed == 0 ? ExperimentState.FAILED : ExperimentState.PARTIAL
        exp.finishedAt = now
        log.info("experiment ${exp.experimentId}: ${exp.state} (${completed}/${rs.size()} runs completed)")
    }

    // ---- persistence -------------------------------------------------------

    /**
     * Reloads agents, unfinished experiments and unfinished runs. Agents get a
     * grace period: they count as STALE, not OFFLINE, until they have had
     * time to heartbeat again, so their runs aren't failed because the
     * controller itself was down.
     */
    private void recover() {
        Instant now = clock.instant()
        Instant graceFloor = now.minusMillis(3 * heartbeatIntervalMs + 1)
        store.loadAgents().each { a ->
            agents[a.agentId] = a
            savedPrints[key(a)] = fingerprint(a)
            savedLastSeen[a.agentId] = a.lastSeen
            if (a.lastSeen == null || a.lastSeen.isBefore(graceFloor)) a.lastSeen = graceFloor
        }
        store.loadUnfinishedExperiments().each { e -> experiments[e.experimentId] = e; savedPrints[key(e)] = fingerprint(e) }
        store.loadUnfinishedRuns().each { r -> runs[r.runId] = r; savedPrints[key(r)] = fingerprint(r) }
        if (agents || runs) {
            log.info("recovered ${agents.size()} agent(s), ${experiments.size()} unfinished experiment(s), ${runs.size()} unfinished run(s)")
        }
    }

    /**
     * Writes every record that changed since it was last written, in one
     * transaction, then drops finished work from memory. A failed write is
     * logged and retried on the next call; the controller keeps running.
     */
    private void flush() {
        if (!store) return
        Instant now = clock.instant()
        List<AgentRecord> a = agents.values().findAll { r ->
            savedPrints[key(r)] != fingerprint(r) ||
                (r.lastSeen != savedLastSeen[r.agentId] && (!savedLastSeen[r.agentId] || Duration.between(savedLastSeen[r.agentId], r.lastSeen).seconds >= 30))
        }
        List<ExperimentRecord> e = experiments.values().findAll { savedPrints[key(it)] != fingerprint(it) }
        List<RunRecord> r = runs.values().findAll { savedPrints[key(it)] != fingerprint(it) }
        try {
            store.saveAll(a, e, r)
        } catch (Exception ex) {
            if (!lastStoreWarning || Duration.between(lastStoreWarning, now).seconds >= 60) {
                log.warning("cannot write to the database (will retry): ${ex.message}")
                lastStoreWarning = now
            }
            return
        }
        a.each { savedPrints[key(it)] = fingerprint(it); savedLastSeen[it.agentId] = it.lastSeen }
        e.each { savedPrints[key(it)] = fingerprint(it) }
        r.each { savedPrints[key(it)] = fingerprint(it) }

        experiments.values().findAll { it.state.terminal }.collect().each { exp ->
            experiments.remove(exp.experimentId)
            savedPrints.remove(key(exp))
        }
        runs.values().findAll { it.state.terminal && !experiments.containsKey(it.experimentId) }.collect().each { run ->
            runs.remove(run.runId)
            savedPrints.remove(key(run))
        }
    }

    private static String key(AgentRecord a) { "a:${a.agentId}" }
    private static String key(ExperimentRecord e) { "e:${e.experimentId}" }
    private static String key(RunRecord r) { "r:${r.runId}" }

    private static String fingerprint(AgentRecord a) {
        [a.sessionId, a.remoteAddress, a.registeredAt, a.info?.hashCode()].join('|')
    }

    private static String fingerprint(ExperimentRecord e) {
        [e.state, e.currentRound, e.roundReleasedAt, e.nextRoundNotBefore, e.roundStartScheduled, e.startedAt, e.finishedAt].join('|')
    }

    private static String fingerprint(RunRecord r) {
        [r.state, r.cancelRequested, r.errorMessage, r.assignedAt, r.startedAt, r.finishedAt, r.readyAt, r.scheduledStartAt,
         r.result != null].join('|')
    }

    // ---- internals ---------------------------------------------------------

    /**
     * A run may name another agent as its peer with the parameter
     * {@code target_agent} (e.g. the iperf3 server for a network test). The
     * controller resolves it when handing the run out, adding
     * {@code target_host} and the peer's advertised {@code target_services};
     * what they mean is up to the adapter.
     */
    private Map<String, Object> withTarget(RunRecord r) {
        Map<String, Object> a = r.assignment()
        String target = r.parameters.target_agent as String
        if (!target) return a
        AgentRecord peer = agents[target]
        Map<String, Object> params = new LinkedHashMap<>(r.parameters)
        if (peer?.reachableAddress) {
            params.target_host = peer.reachableAddress
            params.target_services = (peer.info.services ?: [:])
        }
        a.parameters = params
        a
    }

    private void checkTargetAgent(Map params) {
        if (!params.containsKey('target_agent')) return
        def t = params.target_agent
        if (!(t instanceof String) || !agents.containsKey(t)) throw new ApiException(404, "unknown target agent '${t}'")
        if (params.containsKey('target_host') || params.containsKey('target_services')) {
            throw new ApiException(400, 'target_host and target_services are filled in by the controller')
        }
    }

    private void cancel(RunRecord run, String reason) {
        if (run.state.terminal) return
        if (run.state in [RunState.PENDING, RunState.QUEUED]) {
            // Never handed out, so no agent needs to be told.
            run.state = RunState.CANCELLED
            run.finishedAt = clock.instant()
            run.errorMessage = reason
        } else {
            run.cancelRequested = true
            run.errorMessage = reason
        }
    }

    private void markReady(RunRecord run) {
        if (run && run.coordinated && run.state in [RunState.QUEUED, RunState.ASSIGNED]) {
            run.state = RunState.READY
            run.readyAt = clock.instant()
        }
    }

    private void markRunning(RunRecord run, Instant startedAt) {
        if (run && run.state in [RunState.QUEUED, RunState.ASSIGNED, RunState.READY]) {
            run.state = RunState.RUNNING
            run.startedAt = startedAt ?: clock.instant()
        }
    }

    /**
     * A new session means the agent process restarted and lost its in-memory
     * queue. Runs it never started go back to the queue; runs that were
     * executing are failed, since their outcome is unknown.
     */
    private void handleAgentRestart(AgentRecord old) {
        runs.values().findAll { it.agentId == old.agentId && it.state.withAgent }.each { r ->
            if (r.cancelRequested) {
                r.state = RunState.CANCELLED
                r.finishedAt = clock.instant()
            } else if (r.state == RunState.ASSIGNED || (r.state == RunState.READY && !r.scheduledStartAt)) {
                r.state = RunState.QUEUED
                r.assignedAt = null
                r.readyAt = null
            } else {
                r.state = RunState.FAILED
                r.finishedAt = clock.instant()
                r.errorMessage = 'agent restarted while the run was in progress; outcome unknown'
            }
        }
        log.warning("agent ${old.agentId} restarted (session ${old.sessionId} replaced)")
    }

    private Map<String, Object> experimentMap(ExperimentRecord exp) {
        exp.toMap() + [runs: experimentRuns(exp).collect { it.toMap() }]
    }

    private List<RunRecord> experimentRuns(ExperimentRecord exp) {
        if (store && !experiments.containsKey(exp.experimentId)) return store.runsOfExperiment(exp.experimentId)
        exp.rounds.flatten().collect { runs[it as String] }
    }

    private ExperimentRecord experiment(String id) {
        ExperimentRecord exp = experiments[id] ?: store?.findExperiment(id)
        if (!exp) throw new ApiException(404, "unknown experiment '${id}'")
        exp
    }

    /**
     * A live run, or a finished one from the store. With {@code reload}, a
     * stored run is put back in memory so it can change (a late result).
     */
    private RunRecord findRun(String runId, boolean reload = false) {
        RunRecord run = runs[runId]
        if (!run && store) {
            run = store.findRun(runId)
            if (run && reload) runs[runId] = run
        }
        if (!run) throw new ApiException(404, "unknown run '${runId}'")
        run
    }

    private AgentRecord sessionAgent(Map payload) {
        String agentId = require(payload.agent_id, 'agent_id')
        AgentRecord agent = agents[agentId]
        if (!agent || agent.sessionId != payload.session_id) {
            throw new ApiException(409, 're-register: unknown agent or stale session')
        }
        agent
    }

    private RunRecord agentRun(AgentRecord agent, Object runId, boolean reload = false) {
        RunRecord run = findRun(require(runId, 'run_id'), reload)
        if (run.agentId != agent.agentId) throw new ApiException(403, "run ${runId} belongs to another agent")
        run
    }

    private static Map parameters(Map payload) {
        def params = payload.parameters ?: [:]
        if (!(params instanceof Map)) throw new ApiException(400, 'parameters must be an object')
        params as Map
    }

    /** Defaults to 500 ms; an explicit null disables sampling. */
    private static Long sampleInterval(Map payload) {
        if (!payload.containsKey('sample_interval_ms')) return 500L
        def v = payload.sample_interval_ms
        if (v != null && !(v instanceof Number && v >= 50)) {
            throw new ApiException(400, 'sample_interval_ms must be a number >= 50 or null')
        }
        v as Long
    }

    private static int intField(Map payload, String field, int dflt, int min, int max, List<String> problems) {
        if (!payload.containsKey(field) || payload[field] == null) return dflt
        def v = payload[field]
        if (!(v instanceof Integer || v instanceof Long || (v instanceof BigDecimal && v.scale() <= 0)) || v < min || v > max) {
            problems << "${field} must be an integer between ${min} and ${max}".toString()
            return dflt
        }
        v as int
    }

    private static String require(Object v, String field) {
        if (!(v instanceof String) || !v) throw new ApiException(400, "missing or invalid ${field}")
        v
    }

    private static String requireId(Object v, String field) {
        String s = require(v, field)
        if (!(s ==~ ID_PATTERN)) throw new ApiException(400, "${field} must match ${ID_PATTERN}")
        s
    }
}
