package dbo.controller

import java.time.Duration
import java.time.Instant

class AgentRecord {
    String agentId
    /** Random per agent process; a new value means the agent restarted. */
    String sessionId
    Map<String, Object> info = [:]
    Instant registeredAt
    Instant lastSeen
    Map<String, Object> lastHeartbeat = [:]
    /** Source address of the agent's registration request, as the controller saw it. */
    String remoteAddress

    /** Recent heartbeat readings for live graphs; in memory only, newest last. */
    final Deque<Map<String, Object>> telemetry = new ArrayDeque<>()
    static final int TELEMETRY_POINTS = 1800

    static final List<String> TELEMETRY_FIELDS = ['status', 'active_run', 'cpu_usage', 'memory_usage', 'load_1m',
                                                   'cpu_temperature_c', 'cpu_frequency_mhz']

    void recordTelemetry(Instant at, Map heartbeat) {
        Map<String, Object> point = [t: at.toString()]
        TELEMETRY_FIELDS.each { if (heartbeat[it] != null) point[it] = heartbeat[it] }
        telemetry.addLast(point)
        while (telemetry.size() > TELEMETRY_POINTS) telemetry.removeFirst()
    }

    /** Where other agents should connect to reach this one. */
    String getReachableAddress() { (info.advertise_address ?: remoteAddress) as String }

    AgentStatus status(Instant now, long heartbeatIntervalMs) {
        long age = Duration.between(lastSeen, now).toMillis()
        age <= 3 * heartbeatIntervalMs ? AgentStatus.ONLINE :
            age <= 12 * heartbeatIntervalMs ? AgentStatus.STALE : AgentStatus.OFFLINE
    }

    Map<String, Object> toMap(Instant now, long heartbeatIntervalMs) {
        [agent_id      : agentId,
         status        : status(now, heartbeatIntervalMs).name(),
         registered_at : registeredAt.toString(),
         last_seen     : lastSeen.toString(),
         address       : reachableAddress,
         info          : info,
         last_heartbeat: lastHeartbeat]
    }
}
