import { useState } from 'react'
import { api, Run } from '../api'
import { TimeLine } from '../components/charts'
import { Empty, ErrorBox, Kv, Section, Status, Swatch } from '../components/ui'
import { csv, download, duration, num, params, TERMINAL, time } from '../format'
import { usePoll } from '../hooks'
import { href } from '../router'
import { agentColor, chrome } from '../theme'

export function RunTable({ runs, hideAgent = false }: { runs: Run[]; hideAgent?: boolean }) {
  if (!runs.length) return <Empty>No runs.</Empty>
  return (
    <div className="scroll">
      <table className="table">
        <thead>
          <tr>
            <th>Run</th>{!hideAgent && <th>Agent</th>}<th>Benchmark</th><th>Parameters</th><th>State</th><th>Experiment</th><th>Started</th><th className="r">Duration</th>
          </tr>
        </thead>
        <tbody>
          {runs.map((r) => (
            <tr key={r.run_id}>
              <td><a href={href('runs', r.run_id)} className="mono">{r.run_id}</a></td>
              {!hideAgent && <td><a href={href('agents', r.agent_id)}><Swatch color={agentColor(r.agent_id)} />{r.agent_id}</a></td>}
              <td>{r.benchmark}</td>
              <td className="muted clip" title={params(r.parameters)}>{params(r.parameters)}</td>
              <td><Status value={r.state} />{r.error_message && <div className="muted small clip" title={r.error_message}>{r.error_message}</div>}</td>
              <td>{r.experiment_id === 'adhoc' ? <span className="muted">ad hoc</span> : <a href={href('experiments', r.experiment_id)} className="mono">{r.experiment_id}</a>}</td>
              <td className="muted">{time(r.started_at ?? r.created_at)}</td>
              <td className="r">{duration(r.started_at, r.finished_at)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

export function RunsPage() {
  const [agent, setAgent] = useState('')
  const [benchmark, setBenchmark] = useState('')
  const agents = usePoll(api.agents, 0)
  const runs = usePoll(() => api.runs({ agent: agent || undefined, benchmark: benchmark || undefined, limit: 200 }), 3000, [agent, benchmark])
  const benchmarks = Array.from(new Set((agents.data ?? []).flatMap((a) => a.info.capabilities ?? []))).sort()
  return (
    <>
      <h1>Runs</h1>
      <div className="filters">
        <label>Agent
          <select value={agent} onChange={(e) => setAgent(e.target.value)}>
            <option value="">all</option>
            {(agents.data ?? []).map((a) => <option key={a.agent_id}>{a.agent_id}</option>)}
          </select>
        </label>
        <label>Benchmark
          <select value={benchmark} onChange={(e) => setBenchmark(e.target.value)}>
            <option value="">all</option>
            {benchmarks.map((b) => <option key={b}>{b}</option>)}
          </select>
        </label>
      </div>
      <ErrorBox error={runs.error} />
      <Section title="Newest first (up to 200)">
        <RunTable runs={runs.data ?? []} />
      </Section>
    </>
  )
}

const SAMPLE_FIELDS: Record<string, { title: string; unit: string; yMin?: number }> = {
  cpu_utilization_percent: { title: 'CPU utilization', unit: '%', yMin: 0 },
  cpu_temperature_c: { title: 'CPU temperature', unit: '°C' },
  cpu_frequency_mhz: { title: 'CPU frequency (average)', unit: 'MHz' },
}

export function RunPage({ id }: { id: string }) {
  const [interval, setIntervalMs] = useState(1500)
  const { data: run, error, reload } = usePoll(async () => {
    const r = await api.run(id)
    if (TERMINAL.includes(r.state)) setIntervalMs(0)
    return r
  }, interval, [id, interval])
  const [actionError, setActionError] = useState<string | null>(null)

  if (!run) return <><h1 className="mono">{id}</h1><ErrorBox error={error} /></>
  const res = run.result
  const ms = Object.entries(res?.measurements ?? {})
  const samples = res?.samples ?? []
  const cancel = async () => {
    try { await api.cancelRun(id); setActionError(null); reload() } catch (e) { setActionError(String((e as Error).message)) }
  }

  return (
    <>
      <h1><span className="mono">{run.run_id}</span> <Status value={run.state} /></h1>
      <ErrorBox error={error ?? actionError} />
      <Section
        title="Run"
        actions={!TERMINAL.includes(run.state) && !run.cancel_requested ? <button className="danger" onClick={cancel}>Cancel run</button> : null}
      >
        <Kv items={[
          ['Agent', <a href={href('agents', run.agent_id)}><Swatch color={agentColor(run.agent_id)} />{run.agent_id}</a>],
          ['Benchmark', `${run.benchmark}${res?.benchmark?.tool ? ` · ${res.benchmark.tool} ${res.benchmark.tool_version ?? ''}` : ''}`],
          ['Parameters', params(res?.benchmark?.parameters ?? run.parameters)],
          ['Experiment', run.experiment_id === 'adhoc' ? 'ad hoc' : <a href={href('experiments', run.experiment_id)}>{run.experiment_id}</a>],
          ['Round / repetition', run.round != null ? `${run.round} / ${run.repetition}` : '–'],
          ['Started', time(run.started_at)],
          ['Duration', res?.execution?.duration_seconds != null ? `${num(res.execution.duration_seconds, 2)} s` : duration(run.started_at, run.finished_at)],
          ['Error', run.error_message],
        ]} />
        {res?.benchmark?.command && <pre className="cmd">{res.benchmark.command.join(' ')}</pre>}
        {(res?.warnings ?? []).map((w) => <div key={w} className="warn">⚠ {w}</div>)}
      </Section>

      {ms.length > 0 && (
        <Section title="Measurements" actions={
          <button onClick={() => download(`${run.run_id}.csv`, csv(['run_id', 'agent_id', 'benchmark', 'metric', 'value', 'unit', 'source'],
            ms.map(([k, m]) => [run.run_id, run.agent_id, run.benchmark, k, m.value, m.unit, m.source])))}>Export CSV</button>
        }>
          <table className="table narrow">
            <thead><tr><th>Metric</th><th className="r">Value</th><th>Unit</th><th>Source</th></tr></thead>
            <tbody>
              {ms.map(([k, m]) => (
                <tr key={k}><td>{k}</td><td className="r num">{num(m.value, 3)}</td><td className="muted">{m.unit}</td><td className="muted">{m.source}</td></tr>
              ))}
            </tbody>
          </table>
        </Section>
      )}

      {samples.length > 1 && (
        <Section title={`Sampled during the run (${samples.length} samples)`}>
          <div className="grid-charts">
            {Object.entries(SAMPLE_FIELDS).filter(([k]) => samples.some((s) => s[k] != null)).map(([k, f]) => (
              <figure key={k} className="mini">
                <figcaption>{f.title}</figcaption>
                <TimeLine elapsed ariaLabel={`${f.title} during the run`} unit={f.unit} yMin={f.yMin} height={150}
                  series={[{ label: f.title, color: chrome().series1, points: samples.map((s) => ({ x: Number(s.t_ms), y: (s[k] as number) ?? null })) }]} />
              </figure>
            ))}
          </div>
        </Section>
      )}

      {res && (
        <Section title="Environment and details">
          <Kv items={Object.entries(res.environment ?? {}).filter(([, v]) => typeof v !== 'object').map(([k, v]) => [k, String(v)])} />
          {res.details && Object.keys(res.details).length > 0 && (
            <details><summary>Adapter details</summary><pre className="json">{JSON.stringify(res.details, null, 2)}</pre></details>
          )}
          {res.synchronization && <details><summary>Synchronization</summary><pre className="json">{JSON.stringify(res.synchronization, null, 2)}</pre></details>}
          {res.raw_output && <details><summary>Raw tool output</summary><pre className="json">{res.raw_output}</pre></details>}
          <button onClick={() => download(`${run.run_id}.json`, JSON.stringify(res, null, 2), 'application/json')}>Download result JSON</button>
        </Section>
      )}
    </>
  )
}
