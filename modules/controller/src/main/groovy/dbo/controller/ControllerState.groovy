package dbo.controller

import dbo.common.Ids
import dbo.common.RunStatus

import java.time.Clock
import java.time.Instant
import java.util.logging.Logger

/**
 * Agent registry and run lifecycle. All protocol decisions live here, behind
 * plain method calls, so they can be tested without HTTP. Every method is
 * synchronized: the controller handles a handful of agents, not thousands.
 *
 * Delivery is at-least-once in both directions and made idempotent by run id:
 * an ASSIGNED run is re-sent on each heartbeat until the agent reports it as
 * known, and a duplicate result for a finished run is acknowledged and ignored.
 */
class ControllerState {
    private static final Logger log = Logger.getLogger(ControllerState.name)
    static final String ID_PATTERN = /[A-Za-z0-9][A-Za-z0-9._-]{0,63}/

    final Clock clock
    final long heartbeatIntervalMs
    final ResultStore resultStore

    private final Map<String, AgentRecord> agents = new LinkedHashMap<>()
    private final Map<String, RunRecord> runs = new LinkedHashMap<>()

    ControllerState(Clock clock = Clock.systemUTC(), long heartbeatIntervalMs = 2000, ResultStore resultStore = null) {
        this.clock = clock
        this.heartbeatIntervalMs = heartbeatIntervalMs
        this.resultStore = resultStore
    }

    // ---- agent-facing ------------------------------------------------------

    synchronized Map<String, Object> register(Map payload) {
        String agentId = requireId(payload.agent_id, 'agent_id')
        String sessionId = require(payload.session_id, 'session_id')
        Instant now = clock.instant()

        AgentRecord existing = agents[agentId]
        if (existing && existing.sessionId != sessionId) handleAgentRestart(existing)

        agents[agentId] = new AgentRecord(
            agentId: agentId, sessionId: sessionId,
            info: (payload.findAll { k, v -> !(k in ['agent_id', 'session_id']) }) as Map,
            registeredAt: existing?.sessionId == sessionId ? existing.registeredAt : now,
            lastSeen: now)
        log.info("agent ${agentId} registered (session ${sessionId})")
        [agent_id: agentId, heartbeat_interval_ms: heartbeatIntervalMs, server_time: now.toString()]
    }

    /**
     * Records a heartbeat and returns work for the agent: runs to start and runs to cancel.
     * @throws ApiException 409 if the agent must re-register (unknown, or a different session)
     */
    synchronized Map<String, Object> heartbeat(Map payload) {
        AgentRecord agent = sessionAgent(payload)
        agent.lastSeen = clock.instant()
        agent.lastHeartbeat = payload.findAll { k, v -> !(k in ['agent_id', 'session_id', 'known_runs']) } as Map

        Set<String> known = ((payload.known_runs ?: []) as List).collect { it as String } as Set
        List<RunRecord> mine = runs.values().findAll { it.agentId == agent.agentId }

        List<Map> assignments = []
        mine.findAll { it.state == RunState.QUEUED || (it.state == RunState.ASSIGNED && !(it.runId in known)) }
            .findAll { !it.cancelRequested }
            .each { r ->
                if (r.state == RunState.QUEUED) {
                    r.state = RunState.ASSIGNED
                    r.assignedAt = clock.instant()
                }
                assignments << r.assignment()
            }

        List<String> cancel = mine.findAll { it.cancelRequested && !it.state.terminal }*.runId
        [assignments: assignments, cancel: cancel]
    }

    synchronized Map<String, Object> reportStatus(Map payload) {
        AgentRecord agent = sessionAgent(payload)
        agent.lastSeen = clock.instant()
        RunRecord run = agentRun(agent, payload.run_id)
        if (payload.state == 'RUNNING' && run.state in [RunState.QUEUED, RunState.ASSIGNED]) {
            run.state = RunState.RUNNING
            run.startedAt = payload.started_at ? Instant.parse(payload.started_at as String) : clock.instant()
        }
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
        run.result = result
        run.state = RunState.valueOf(status.name())
        run.errorMessage = result.error_message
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

    // ---- user-facing -------------------------------------------------------

    synchronized Map<String, Object> submitRun(Map payload) {
        String agentId = requireId(payload.agent_id, 'agent_id')
        if (!agents.containsKey(agentId)) throw new ApiException(404, "unknown agent '${agentId}'")
        String benchmark = requireId(payload.benchmark, 'benchmark')
        def params = payload.parameters ?: [:]
        if (!(params instanceof Map)) throw new ApiException(400, 'parameters must be an object')
        def interval = payload.sample_interval_ms
        if (interval != null && !(interval instanceof Number && interval >= 50)) {
            throw new ApiException(400, 'sample_interval_ms must be a number >= 50 or null')
        }
        String experimentId = payload.experiment_id ? requireId(payload.experiment_id, 'experiment_id') : 'adhoc'

        // Agents validate parameters themselves: the controller doesn't know adapters (§19.3).
        def run = new RunRecord(
            runId: Ids.newRunId(clock.instant()), experimentId: experimentId, agentId: agentId,
            benchmark: benchmark, parameters: params as Map,
            sampleIntervalMs: payload.containsKey('sample_interval_ms') ? (interval as Long) : 500L,
            createdAt: clock.instant())
        runs[run.runId] = run
        run.toMap()
    }

    synchronized Map<String, Object> cancelRun(String runId) {
        RunRecord run = runs[runId]
        if (!run) throw new ApiException(404, "unknown run '${runId}'")
        if (run.state.terminal) return run.toMap()
        if (run.state == RunState.QUEUED) {
            // Never handed out, so no agent needs to be told.
            run.state = RunState.CANCELLED
            run.finishedAt = clock.instant()
            run.errorMessage = 'cancelled before assignment'
        } else {
            run.cancelRequested = true
        }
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

    // ---- internals ---------------------------------------------------------

    /**
     * A new session means the agent process restarted and lost its in-memory
     * queue. Runs it never started go back to the queue; runs that were
     * executing are failed, since their outcome is unknown.
     */
    private void handleAgentRestart(AgentRecord old) {
        runs.values().findAll { it.agentId == old.agentId && !it.state.terminal }.each { r ->
            if (r.state == RunState.ASSIGNED && !r.cancelRequested) {
                r.state = RunState.QUEUED
                r.assignedAt = null
            } else if (r.cancelRequested && r.state == RunState.ASSIGNED) {
                r.state = RunState.CANCELLED
                r.finishedAt = clock.instant()
                r.errorMessage = 'cancelled; agent restarted before starting it'
            } else {
                r.state = RunState.FAILED
                r.finishedAt = clock.instant()
                r.errorMessage = 'agent restarted while the run was in progress; outcome unknown'
            }
        }
        log.warning("agent ${old.agentId} restarted (session ${old.sessionId} replaced)")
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
