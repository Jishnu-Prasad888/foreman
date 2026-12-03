import { useEffect, useMemo, useState } from 'react'
import { api } from '../api'
import { TimeLine } from '../components/charts'
import { AgentFacts, Comparison, Warnings } from '../components/Comparison'
import { ChartOrTable, Empty, ErrorBox, Section, Swatch } from '../components/ui'
import { csv, download, num, params, time } from '../format'
import { usePoll } from '../hooks'
import { href } from '../router'
import { agentColor, registerAgents } from '../theme'

/**
 * Results across all runs and experiments: one metric over time per agent,
 * and devices compared over everything recorded, grouped by parameters.
 */
export function HistoryPage() {
  const agents = usePoll(api.agents, 0)
  const all = agents.data ?? []
  if (agents.data) registerAgents(all.map((a) => a.agent_id))
  const benchmarks = useMemo(() => Array.from(new Set(all.flatMap((a) => a.info.capabilities ?? []))).sort(), [all])
  const [benchmark, setBenchmark] = useState('')
  const [metric, setMetric] = useState('')
  const [picked, setPicked] = useState<string[] | null>(null)
  const bench = benchmark || benchmarks[0] || ''
  const selected = picked ?? all.map((a) => a.agent_id)

  const metrics = usePoll(() => (bench ? api.metrics(bench) : Promise.resolve([])), 0, [bench])
  const metricNames = metrics.data ?? []
  const m = metricNames.includes(metric) ? metric : (metricNames.find((x) => x.includes('per_second_real')) ?? metricNames.find((x) => x.includes('per_second')) ?? metricNames[0] ?? '')
  useEffect(() => { if (m !== metric) setMetric(m) }, [m, metric])

  const history = usePoll(() => (bench && m ? api.history(bench, m, undefined, 2000) : Promise.resolve(null)), 0, [bench, m])
  const compare = usePoll(() => (bench && selected.length ? api.compare(bench, selected, 1000) : Promise.resolve(null)), 0, [bench, selected.join(',')])

  const points = (history.data?.points ?? []).filter((p) => selected.includes(p.agent_id) && p.started_at)
  const series = selected
    .filter((id) => points.some((p) => p.agent_id === id))
    .map((id) => ({
      label: id,
      color: agentColor(id),
      points: points.filter((p) => p.agent_id === id).map((p) => ({ x: new Date(p.started_at!).getTime(), y: p.value })).sort((a, b) => a.x - b.x),
    }))
  const unit = history.data?.unit

  const exportHistory = () => download(`${bench}-${m}-history.csv`, csv(
    ['started_at', 'agent_id', 'benchmark', 'metric', 'value', 'unit', 'tool_version', 'run_id', 'experiment_id', 'parameters'],
    points.map((p) => [p.started_at, p.agent_id, bench, m, p.value, p.unit, p.tool_version, p.run_id, p.experiment_id, p.parameters])))

  const exportCompare = () => {
    const c = compare.data
    if (!c) return
    const rows: unknown[][] = []
    for (const g of c.groups) for (const r of g.comparison) for (const [a, v] of Object.entries(r.agents)) if (v) rows.push([c.benchmark, g.parameters, r.metric, r.unit, a, v.n, v.mean, v.stddev, v.relative_to_first])
    download(`${bench}-comparison.csv`, csv(['benchmark', 'parameters', 'metric', 'unit', 'agent_id', 'n', 'mean', 'stddev', 'relative_to_first'], rows))
  }

  return (
    <>
      <h1>History &amp; comparison</h1>
      <ErrorBox error={agents.error ?? metrics.error ?? history.error ?? compare.error} />
      <div className="filters">
        <label>Benchmark
          <select value={bench} onChange={(e) => { setBenchmark(e.target.value); setMetric('') }}>
            {benchmarks.map((b) => <option key={b}>{b}</option>)}
          </select>
        </label>
        <label>Metric
          <select value={m} onChange={(e) => setMetric(e.target.value)} disabled={!metricNames.length}>
            {metricNames.map((x) => <option key={x}>{x}</option>)}
          </select>
        </label>
        <fieldset className="agent-pick">
          <legend>Agents</legend>
          {all.map((a) => (
            <label key={a.agent_id} className="check">
              <input type="checkbox" checked={selected.includes(a.agent_id)}
                onChange={(e) => setPicked(e.target.checked ? [...selected, a.agent_id] : selected.filter((x) => x !== a.agent_id))} />
              <Swatch color={agentColor(a.agent_id)} />{a.agent_id}
            </label>
          ))}
        </fieldset>
      </div>

      <Section title={`${m || 'metric'} over time${unit ? ` (${unit})` : ''}`} actions={points.length ? <button onClick={exportHistory}>Export CSV</button> : null}>
        {!points.length ? <Empty>No completed {bench} runs recorded {m || 'any metric'} for these agents yet.</Empty> : (
          <ChartOrTable
            chart={<TimeLine series={series} unit={unit} height={300} ariaLabel={`${m} per agent over time`} />}
            table={
              <div className="scroll tall">
                <table className="table">
                  <thead><tr><th>Started</th><th>Agent</th><th className="r">Value</th><th>Tool</th><th>Parameters</th><th>Run</th></tr></thead>
                  <tbody>
                    {points.map((p) => (
                      <tr key={p.run_id}>
                        <td className="muted">{time(p.started_at)}</td>
                        <td><Swatch color={agentColor(p.agent_id)} />{p.agent_id}</td>
                        <td className="r num">{num(p.value, 3)}</td>
                        <td>{p.tool_version ?? '–'}</td>
                        <td className="muted small">{params(p.parameters)}</td>
                        <td><a className="mono" href={href('runs', p.run_id)}>{p.run_id.slice(-8)}</a></td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            }
          />
        )}
        {history.data && Object.keys(history.data.agents).length > 0 && (
          <table className="table narrow">
            <thead><tr><th>Agent</th><th className="r">n</th><th className="r">Mean</th><th className="r">SD</th><th className="r">CV</th><th className="r">Min</th><th className="r">Max</th><th>By tool version</th></tr></thead>
            <tbody>
              {selected.filter((id) => history.data!.agents[id]).map((id) => [id, history.data!.agents[id]] as const).map(([id, a]) => (
                <tr key={id}>
                  <td><Swatch color={agentColor(id)} />{id}</td>
                  <td className="r">{a.stats?.n}</td>
                  <td className="r num">{num(a.stats?.mean)}</td>
                  <td className="r num">{num(a.stats?.stddev)}</td>
                  <td className="r num">{num(a.stats?.cv_percent, 1)}%</td>
                  <td className="r num">{num(a.stats?.min)}</td>
                  <td className="r num">{num(a.stats?.max)}</td>
                  <td className="muted small">{Object.entries(a.tool_versions).map(([v, s]) => `${v}: ${num(s?.mean)} (n=${s?.n})`).join(' · ')}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Section>

      <Section title="Devices compared across all runs" actions={compare.data?.groups.length ? <button onClick={exportCompare}>Export CSV</button> : null}>
        <p className="muted small">Runs are only compared with identical parameters, so each parameter set is its own comparison.</p>
        {compare.data && !compare.data.groups.length && <Empty>No completed {bench} runs for the selected agents.</Empty>}
        {compare.data?.groups.map((g) => (
          <div key={JSON.stringify(g.parameters)} className="group">
            <h3>{params(g.parameters)} <span className="muted small">{g.runs.length} runs</span></h3>
            <Warnings items={g.warnings} />
            <AgentFacts agents={g.agents} />
            <Comparison agents={g.agents} rows={g.comparison} />
          </div>
        ))}
      </Section>
    </>
  )
}
