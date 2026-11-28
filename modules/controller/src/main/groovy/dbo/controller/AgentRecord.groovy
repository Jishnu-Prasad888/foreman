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
         info          : info,
         last_heartbeat: lastHeartbeat]
    }
}
