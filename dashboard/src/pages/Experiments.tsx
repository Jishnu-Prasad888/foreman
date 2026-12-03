import { useState } from 'react'
import { api, Experiment } from '../api'
import { AgentFacts, Comparison, Warnings } from '../components/Comparison'
import { Empty, ErrorBox, Kv, Progress, Section, Status, Swatch } from '../components/ui'
import { download, num, params, reportCsv, TERMINAL, time } from '../format'
import { usePoll } from '../hooks'
import { href } from '../router'
import { agentColor } from '../theme'

export function ExperimentsPage() {
  const { data, error } = usePoll(() => api.experiments(100), 3000)
  return (
    <>
      <h1>Experiments <a className="button primary" href={href('experiments', 'new')}>New experiment</a></h1>
      <ErrorBox error={error} />
      <Section title="Newest first">
        {data && !data.length ? <Empty>No experiments yet. <a href={href('experiments', 'new')}>Create one</a>.</Empty> : (
          <div className="scroll">
            <table className="table">
              <thead><tr><th>Experiment</th><th>Name</th><th>Benchmark</th><th>Mode</th><th>Targets</th><th>State</th><th>Runs</th><th>Created</th></tr></thead>
              <tbody>
                {(data ?? []).map((e) => (
                  <tr key={e.experiment_id}>
                    <td><a className="mono" href={href('experiments', e.experiment_id)}>{e.experiment_id}</a></td>
                    <td>{e.name}</td>
                    <td>{e.benchmark} <span className="muted small">{params(e.parameters)}</span></td>
                    <td>{e.mode} ×{e.repetitions}</td>
                    <td>{e.targets.map((t) => <span key={t} className="chip"><Swatch color={agentColor(t)} />{t}</span>)}</td>
                    <td><Status value={e.state} /></td>
                    <td><Progress done={e.runs_completed ?? 0} failed={e.runs_failed ?? 0} total={e.runs_total ?? 0} /></td>
                    <td className="muted">{time(e.created_at)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Section>
    </>
  )
}

/** Rounds as rows, agents as columns: what is running, waiting or done. */
function RoundGrid({ exp }: { exp: Experiment }) {
  const runs = exp.runs ?? []
  const rounds = Array.from(new Set(runs.map((r) => r.round ?? 0))).sort((a, b) => a - b)
  return (
    <div className="scroll">
      <table className="table grid">
        <thead><tr><th>Round</th>{exp.targets.map((t) => <th key={t}><Swatch color={agentColor(t)} />{t}</th>)}</tr></thead>
        <tbody>
          {rounds.map((round) => (
            <tr key={round} className={round === exp.current_round && !TERMINAL.includes(exp.state) ? 'selected' : ''}>
              <td>{round}{round === exp.current_round && !TERMINAL.includes(exp.state) ? ' ◂' : ''}</td>
              {exp.targets.map((t) => {
                const r = runs.find((x) => x.round === round && x.agent_id === t)
                return <td key={t}>{r ? <a href={href('runs', r.run_id)}><StatusLite state={r.state} /></a> : <span className="muted">–</span>}</td>
              })}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

function StatusLite({ state }: { state: string }) {
  return <Status value={state} />
}

export function ExperimentPage({ id }: { id: string }) {
  const [interval, setIntervalMs] = useState(1500)
  const exp = usePoll(async () => {
    const e = await api.experiment(id)
    if (TERMINAL.includes(e.state)) setIntervalMs(0)
    return e
  }, interval, [id, interval])
  const completed = exp.data?.runs?.filter((r) => r.state === 'COMPLETED').length ?? 0
  const finished = exp.data?.runs?.filter((r) => TERMINAL.includes(r.state)).length ?? 0
  // The report is rebuilt whenever another run finishes.
  const report = usePoll(() => api.report(id), 0, [id, finished])
  const [actionError, setActionError] = useState<string | null>(null)
  const e = exp.data
  if (!e) return <><h1 className="mono">{id}</h1><ErrorBox error={exp.error} /></>

  const cancel = async () => {
    if (!confirm(`Cancel experiment ${e.name}? Unfinished runs are cancelled.`)) return
    try { await api.cancelExperiment(id); setActionError(null); exp.reload() } catch (x) { setActionError((x as Error).message) }
  }
  const total = e.runs?.length ?? 0
  const r = report.data

  return (
    <>
      <h1>{e.name} <Status value={e.state} /></h1>
      <ErrorBox error={exp.error ?? actionError} />
      <Section title="Definition" actions={!TERMINAL.includes(e.state) ? <button className="danger" onClick={cancel}>Cancel experiment</button> : null}>
        <Kv items={[
          ['Experiment', <span className="mono">{e.experiment_id}</span>],
          ['Benchmark', e.benchmark],
          ['Parameters', params(e.parameters)],
          ['Mode', `${e.mode} · ${e.repetitions} repetition(s) · cooldown ${e.cooldown_seconds} s`],
          ['Progress', <Progress done={completed} failed={finished - completed} total={total} />],
          ['Created', time(e.created_at)],
          ['Started', time(e.started_at)],
          ['Finished', time(e.finished_at)],
          ['Description', e.description],
        ]} />
      </Section>
      <Section title="Execution">
        <RoundGrid exp={e} />
      </Section>
      {r && (
        <>
          <Section title="Comparison" actions={
            <>
              <button onClick={() => download(`${id}.csv`, reportCsv(r))}>Export CSV</button>
              <button onClick={() => download(`${id}-report.json`, JSON.stringify(r, null, 2), 'application/json')}>Export JSON</button>
            </>
          }>
            <Warnings items={r.warnings} />
            <AgentFacts agents={r.agents} />
            <Comparison agents={r.agents} rows={r.comparison} />
          </Section>
          {r.synchronization.rounds.length > 0 && (
            <Section title="Start synchronization (controller clock)">
              <table className="table narrow">
                <thead><tr><th>Round</th><th className="r">Agents</th><th className="r">Start spread</th><th className="r">Max |start error|</th><th className="r">Clock uncertainty</th></tr></thead>
                <tbody>
                  {r.synchronization.rounds.map((s) => (
                    <tr key={s.round}>
                      <td>{s.round}</td><td className="r">{s.agents}</td>
                      <td className="r num">{num(s.start_spread_ms, 3)} ms</td>
                      <td className="r num">{s.max_abs_start_error_ms != null ? `${num(s.max_abs_start_error_ms, 3)} ms` : '–'}</td>
                      <td className="r num">{s.clock_uncertainty_ms != null ? `± ${num(s.clock_uncertainty_ms, 3)} ms` : '–'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </Section>
          )}
        </>
      )}
      <ErrorBox error={report.error} />
    </>
  )
}
