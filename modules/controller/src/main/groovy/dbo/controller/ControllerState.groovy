package dbo.controller

import dbo.common.Ids
import dbo.common.RunStatus
import dbo.reporting.ExperimentReport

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
 */
class ControllerState {
    private static final Logger log = Logger.getLogger(ControllerState.name)
    static final String ID_PATTERN = /[A-Za-z0-9][A-Za-z0-9._-]{0,63}/
    static final int MAX_RUNS_PER_EXPERIMENT = 1000

    final Clock clock
    final long heartbeatIntervalMs
    final ResultStore resultStore
    /**
     * How far ahead a coordinated start is scheduled. Agents learn it on their
     * next heartbeat, so it must exceed one interval plus network delay.
     */
    long startLeadMs

    private final Map<String, AgentRecord> agents = new LinkedHashMap<>()
    private final Map<String, RunRecord> runs = new LinkedHashMap<>()
    private final Map<String, ExperimentRecord> experiments = new LinkedHashMap<>()

    ControllerState(Clock clock = Clock.systemUTC(), long heartbeatIntervalMs = 2000, ResultStore resultStore = null) {
        this.clock = clock
        this.heartbeatIntervalMs = heartbeatIntervalMs
        this.resultStore = resultStore
        this.startLeadMs = 2 * heartbeatIntervalMs + 1000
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
        [assignments: assignments, start: start, cancel: cancel, server_time: now.toString()]
    }

    synchronized Map<String, Object> reportStatus(Map payload) {
        AgentRecord agent = sessionAgent(payload)
        agent.lastSeen = clock.instant()
        RunRecord run = agentRun(agent, payload.run_id)
        if (payload.state == 'READY') markReady(run)
        if (payload.state == 'RUNNING') markRunning(run, payload.started_at ? Instant.parse(payload.started_at as String) : null)
        [run_id: run.runId, state: run.state.name()]
    }

    /** Idempotent: a repeated result for a finished run is acknowledged without changes. */
    synchronized Map<String, Object> acceptResult(Map payload) {
        AgentRecord agent = sessionAgent(payload)
        agent.lastSeen = clock.instant()
        Map result = payload.result as Map
        if (!result) throw new ApiException(400, 'missing result')
        RunRecord run = agentRun(agent, result.run_id ?: payload.run_id)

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
        try {
            resultStore?.save(run.runId, result)
        } catch (Exception e) {
            // Keep the in-memory copy; the run still finished.
            log.warning("could not persist result for ${run.runId}: ${e.message}")
        }
        log.info("run ${run.runId} on ${agent.agentId}: ${run.state}")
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
        run.toMap()
    }

    synchronized Map<String, Object> cancelRun(String runId) {
        RunRecord run = runs[runId]
        if (!run) throw new ApiException(404, "unknown run '${runId}'")
        cancel(run, 'cancelled by user')
        run.toMap()
    }

    synchronized List<Map<String, Object>> listAgents() {
        Instant now = clock.instant()
        agents.values().collect { it.toMap(now, heartbeatIntervalMs) }
    }

    synchronized List<Map<String, Object>> listRuns() {
        runs.values().collect { it.toMap() }.reverse()
    }

    synchronized Map<String, Object> getRun(String runId) {
        RunRecord run = runs[runId]
        if (!run) throw new ApiException(404, "unknown run '${runId}'")
        run.toMap(true)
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
        experimentMap(exp)
    }

    synchronized List<Map<String, Object>> listExperiments() {
        experiments.values().collect { e ->
            List<RunRecord> rs = experimentRuns(e)
            e.toMap().findAll { k, v -> k != 'definition' } +
                [runs_total: rs.size(), runs_completed: rs.count { it.state == RunState.COMPLETED },
                 runs_failed: rs.count { it.state.terminal && it.state != RunState.COMPLETED }]
        }.reverse()
    }

    synchronized Map<String, Object> getExperiment(String id) {
        experimentMap(experiment(id))
    }

    synchronized Map<String, Object> experimentReport(String id) {
        ExperimentRecord exp = experiment(id)
        ExperimentReport.build(exp.toMap(), experimentRuns(exp).collect { it.toMap(true) })
    }

    // ---- scheduling --------------------------------------------------------

    synchronized void tick() {
        Instant now = clock.instant()
        failRunsOfOfflineAgents(now)
        experiments.values().findAll { !it.state.terminal }.each { advance(it, now) }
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
        exp.rounds.flatten().collect { runs[it as String] }
    }

    private ExperimentRecord experiment(String id) {
        ExperimentRecord exp = experiments[id]
        if (!exp) throw new ApiException(404, "unknown experiment '${id}'")
        exp
    }

    private AgentRecord sessionAgent(Map payload) {
        String agentId = require(payload.agent_id, 'agent_id')
        AgentRecord agent = agents[agentId]
        if (!agent || agent.sessionId != payload.session_id) {
            throw new ApiException(409, 're-register: unknown agent or stale session')
        }
        agent
    }

    private RunRecord agentRun(AgentRecord agent, Object runId) {
        RunRecord run = runs[require(runId, 'run_id')]
        if (!run) throw new ApiException(404, "unknown run '${runId}'")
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
