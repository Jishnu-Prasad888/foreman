import { Agent, api } from '../api'
import { Empty, ErrorBox, Section, Status, Swatch } from '../components/ui'
import { ago, num } from '../format'
import { usePoll } from '../hooks'
import { href } from '../router'
import { agentColor, registerAgents } from '../theme'

export function hardware(a: Agent): string {
  return a.info.hardware || a.info.cpu?.model || a.info.architecture || '–'
}

export function AgentsPage() {
  const { data, error } = usePoll(api.agents, 2000)
  if (data) registerAgents(data.map((a) => a.agent_id))
  return (
    <>
      <h1>Agents</h1>
      <ErrorBox error={error} />
      <Section title={`${data?.length ?? 0} registered`}>
        {data && !data.length ? (
          <Empty>
            No agents yet. Start one on each machine with <code>dbo agent --controller {window.location.origin}</code> and the same token.
          </Empty>
        ) : (
          <div className="scroll">
            <table className="table">
              <thead>
                <tr>
                  <th>Agent</th><th>Status</th><th>Hardware</th><th className="r">Cores</th><th className="r">Memory</th>
                  <th>Benchmarks</th><th>Activity</th><th className="r">CPU</th><th className="r">Temp</th><th>Last seen</th>
                </tr>
              </thead>
              <tbody>
                {(data ?? []).map((a) => {
                  const hb = a.last_heartbeat ?? {}
                  return (
                    <tr key={a.agent_id}>
                      <td><a href={href('agents', a.agent_id)}><Swatch color={agentColor(a.agent_id)} />{a.agent_id}</a></td>
                      <td><Status value={a.status} /></td>
                      <td>{hardware(a)} <span className="muted">{a.info.architecture}</span></td>
                      <td className="r">{a.info.cpu?.cores ?? '–'}</td>
                      <td className="r">{a.info.memory?.total_mb ? `${num(a.info.memory.total_mb / 1024, 1)} GiB` : '–'}</td>
                      <td>{(a.info.capabilities ?? []).join(', ') || '–'}</td>
                      <td>
                        {hb.active_run ? <a href={href('runs', hb.active_run)}>running {hb.active_run.slice(-8)}</a> : (hb.status ?? '–').toLowerCase()}
                        {hb.queued_runs ? <span className="muted"> +{hb.queued_runs} queued</span> : null}
                      </td>
                      <td className="r">{hb.cpu_usage != null ? `${num(hb.cpu_usage, 0)}%` : '–'}</td>
                      <td className="r">{hb.cpu_temperature_c != null ? `${num(hb.cpu_temperature_c, 1)} °C` : '–'}</td>
                      <td className="muted" title={a.last_seen}>{ago(a.last_seen)}</td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
      </Section>
    </>
  )
}
