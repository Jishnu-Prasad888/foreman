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
