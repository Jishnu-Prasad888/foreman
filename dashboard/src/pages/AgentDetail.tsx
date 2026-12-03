import { useEffect, useRef, useState } from 'react'
import { api, TelemetryPoint } from '../api'
import { TimeLine } from '../components/charts'
import { ErrorBox, Kv, Section, Status } from '../components/ui'
import { ago, num } from '../format'
import { usePoll } from '../hooks'
import { chrome } from '../theme'
import { hardware } from './Agents'
import { RunTable } from './Runs'

const MEASURES: Array<{ key: keyof TelemetryPoint; title: string; unit: string; yMin?: number }> = [
  { key: 'cpu_usage', title: 'CPU utilization', unit: '%', yMin: 0 },
  { key: 'cpu_temperature_c', title: 'CPU temperature', unit: '°C' },
  { key: 'cpu_frequency_mhz', title: 'CPU frequency (average)', unit: 'MHz' },
  { key: 'load_1m', title: 'Load average (1 min)', unit: '', yMin: 0 },
  { key: 'memory_usage', title: 'Memory in use', unit: '%', yMin: 0 },
]

/** Live telemetry: fetches what the controller holds, then only newer points every 2 s. */
function useTelemetry(id: string) {
  const [points, setPoints] = useState<TelemetryPoint[]>([])
  const [error, setError] = useState<string | null>(null)
  const last = useRef<string | undefined>(undefined)
  useEffect(() => {
    setPoints([])
    last.current = undefined
    let alive = true
    let timer: ReturnType<typeof setTimeout>
    const tick = async () => {
      try {
        const r = await api.telemetry(id, last.current)
        if (!alive) return
        if (r.points.length) {
          last.current = r.points[r.points.length - 1].t
          setPoints((p) => [...p, ...r.points].slice(-1800))
        }
        setError(null)
      } catch (e) {
        if (alive) setError(e instanceof Error ? e.message : String(e))
      }
      if (alive) timer = setTimeout(tick, 2000)
    }
    tick()
    return () => {
      alive = false
      clearTimeout(timer)
    }
  }, [id])
  return { points, error }
}

export function AgentPage({ id }: { id: string }) {
  const agents = usePoll(api.agents, 5000)
  const runs = usePoll(() => api.runs({ agent: id, limit: 20 }), 5000, [id])
  const { points, error } = useTelemetry(id)
  const [window_, setWindow] = useState(15)
  const a = agents.data?.find((x) => x.agent_id === id)
  const cutoff = Date.now() - window_ * 60_000
  const shown = points.filter((p) => new Date(p.t).getTime() >= cutoff)

  return (
    <>
      <h1>{id} {a && <Status value={a.status} />}</h1>
      <ErrorBox error={agents.error ?? error} />
      {agents.data && !a && <ErrorBox error={`unknown agent '${id}'`} />}
      {a && (
        <Section title="Machine">
          <Kv items={[
            ['Hardware', hardware(a)],
            ['CPU', `${a.info.cpu?.model ?? '–'} · ${a.info.cpu?.cores ?? '?'} cores`],
            ['Memory', a.info.memory?.total_mb ? `${num(a.info.memory.total_mb / 1024, 1)} GiB` : '–'],
            ['OS / kernel', `${a.info.os ?? '–'} · ${a.info.kernel ?? '–'}`],
            ['Architecture', a.info.architecture],
            ['Address', a.address],
            ['Benchmarks', (a.info.capabilities ?? []).join(', ') || '–'],
            ['Services', Object.entries(a.info.services ?? {}).map(([k, v]) => `${k}:${v.port}${v.running === false ? ' (down)' : ''}`).join(', ') || '–'],
            ['Agent version', a.info.agent_version],
            ['Clock offset', a.last_heartbeat?.clock_offset_ms != null ? `${num(a.last_heartbeat.clock_offset_ms, 2)} ms` : '–'],
            ['Registered', ago(a.registered_at)],
            ['Last heartbeat', ago(a.last_seen)],
          ]} />
        </Section>
      )}
      <Section
        title="Live resources"
        actions={
          <div className="seg">
            {[5, 15, 60].map((m) => (
              <button key={m} className={window_ === m ? 'on' : ''} onClick={() => setWindow(m)}>{m} min</button>
            ))}
          </div>
        }
      >
        {shown.length < 2 ? (
          <p className="muted">Waiting for heartbeats… (readings are kept in the controller's memory for about an hour)</p>
        ) : (
          <div className="grid-charts">
            {MEASURES.filter((m) => shown.some((p) => p[m.key] != null)).map((m) => {
              const latest = [...shown].reverse().find((p) => p[m.key] != null)?.[m.key] as number | undefined
              return (
                <figure key={m.key} className="mini">
                  <figcaption>{m.title} <strong>{num(latest, 1)} {m.unit}</strong></figcaption>
                  <TimeLine
                    ariaLabel={`${m.title} over the last ${window_} minutes`}
                    unit={m.unit || null}
                    yMin={m.yMin}
                    height={150}
                    series={[{ label: m.title, color: chrome().series1, points: shown.map((p) => ({ x: new Date(p.t).getTime(), y: (p[m.key] as number) ?? null })) }]}
                  />
                </figure>
              )
            })}
          </div>
        )}
      </Section>
      <Section title="Recent runs">
        <RunTable runs={runs.data ?? []} hideAgent />
      </Section>
    </>
  )
}
