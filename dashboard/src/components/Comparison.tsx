import { useEffect, useState } from 'react'
import type { ComparisonRow, ReportAgent } from '../api'
import { num, ratio } from '../format'
import { agentColor } from '../theme'
import { AgentBars } from './charts'
import { Swatch } from './ui'

/** Prefer a throughput score ("…/s") as the first metric shown. */
function defaultMetric(rows: ComparisonRow[]): string | undefined {
  return (rows.find((r) => r.unit?.endsWith('/s')) ?? rows[0])?.metric
}

/**
 * Agents side by side: a bar chart (mean ± sd) of the selected metric, and
 * the table of every metric. Clicking a table row charts that metric.
 */
export function Comparison({ agents, rows }: { agents: ReportAgent[]; rows: ComparisonRow[] }) {
  const [metric, setMetric] = useState(defaultMetric(rows))
  useEffect(() => {
    if (!rows.some((r) => r.metric === metric)) setMetric(defaultMetric(rows))
  }, [rows, metric])
  const ids = agents.map((a) => a.agent_id)
  const base = agents.find((a) => a.runs_completed > 0)?.agent_id
  const row = rows.find((r) => r.metric === metric)
  if (!rows.length) return <p className="muted">No completed runs to compare yet.</p>
  const bars = row ? ids.flatMap((id) => (row.agents[id] ? [{ agent: id, ...row.agents[id]! }] : [])) : []

  return (
    <div className="comparison">
      <div className="filters">
        <label>Metric
          <select value={metric} onChange={(e) => setMetric(e.target.value)}>
            {rows.map((r) => <option key={r.metric} value={r.metric}>{r.metric}{r.unit ? ` (${r.unit})` : ''}</option>)}
          </select>
        </label>
        <span className="muted small">Bars: mean; whiskers: ±1 standard deviation across repetitions.</span>
      </div>
      {row && <AgentBars rows={bars} unit={row.unit} ariaLabel={`${row.metric} by agent`} />}
      <div className="scroll">
        <table className="table">
          <thead>
            <tr>
              <th>Metric</th><th>Unit</th>
              {ids.map((id) => <th key={id} className="r"><Swatch color={agentColor(id)} />{id} <span className="muted">mean ± sd (n)</span></th>)}
              {ids.filter((id) => id !== base).map((id) => <th key={`rel-${id}`} className="r">{id} / {base}</th>)}
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <tr key={r.metric} className={r.metric === metric ? 'selected' : 'clickable'} onClick={() => setMetric(r.metric)}>
                <td>{r.metric}</td>
                <td className="muted">{r.unit}</td>
                {ids.map((id) => {
                  const a = r.agents[id]
                  return <td key={id} className="r num">{a ? <>{num(a.mean)} <span className="muted">± {num(a.stddev)} ({a.n})</span></> : '–'}</td>
                })}
                {ids.filter((id) => id !== base).map((id) => <td key={`rel-${id}`} className="r num">{ratio(r.agents[id]?.relative_to_first)}</td>)}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  )
}

export function AgentFacts({ agents }: { agents: ReportAgent[] }) {
  return (
    <div className="scroll">
      <table className="table">
        <thead><tr><th>Agent</th><th>Hardware</th><th>CPU</th><th>Kernel</th><th>Governor</th><th>Tool</th><th className="r">Runs OK</th></tr></thead>
        <tbody>
          {agents.map((a) => (
            <tr key={a.agent_id}>
              <td><Swatch color={agentColor(a.agent_id)} />{a.agent_id}</td>
              <td>{a.hardware ?? '–'}</td>
              <td>{a.cpu_model ?? '–'}{a.cpu_cores ? ` · ${a.cpu_cores} cores` : ''}</td>
              <td className="muted">{a.kernel ?? '–'}</td>
              <td className="muted">{a.cpu_governor ?? '–'}</td>
              <td>{a.tool_version ?? '–'}</td>
              <td className="r">{a.runs_completed}/{a.runs_total}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

export function Warnings({ items }: { items: string[] }) {
  if (!items.length) return null
  return (
    <ul className="warnings">
      {items.map((w) => <li key={w}><span aria-hidden="true">⚠</span> {w}</li>)}
    </ul>
  )
}
