import { FormEvent, useMemo, useState } from 'react'
import { api } from '../api'
import { ErrorBox, Section, Status, Swatch } from '../components/ui'
import { typedValue } from '../format'
import { usePoll } from '../hooks'
import { navigate } from '../router'
import { agentColor } from '../theme'

/** Parameters offered per benchmark, with the adapters' defaults as hints (agents validate). */
export const PRESETS: Record<string, Array<{ key: string; hint: string; choices?: string[] }>> = {
  cpu: [
    { key: 'duration', hint: '60 (seconds)' },
    { key: 'workers', hint: 'all, or a number' },
    { key: 'cpuMethod', hint: 'matrixprod' },
  ],
  memory: [
    { key: 'duration', hint: '30' },
    { key: 'threads', hint: '1, or all' },
    { key: 'blockSize', hint: '1M' },
    { key: 'operation', hint: 'write', choices: ['write', 'read'] },
    { key: 'accessMode', hint: 'seq', choices: ['seq', 'rnd'] },
  ],
  storage: [
    { key: 'pattern', hint: 'randread', choices: ['seqread', 'seqwrite', 'randread', 'randwrite', 'randrw'] },
    { key: 'blockSize', hint: '4k (1M for sequential)' },
    { key: 'size', hint: '1G' },
    { key: 'duration', hint: '30' },
    { key: 'ioDepth', hint: '16' },
    { key: 'numJobs', hint: '1' },
    { key: 'rwmixread', hint: '70 (randrw only)' },
  ],
  network: [
    { key: 'target_agent', hint: 'agent running --iperf-server' },
    { key: 'duration', hint: '10' },
    { key: 'protocol', hint: 'tcp', choices: ['tcp', 'udp'] },
    { key: 'streams', hint: '1' },
    { key: 'bitrate', hint: '100M (udp only)' },
    { key: 'direction', hint: 'upload', choices: ['upload', 'download', 'bidir'] },
  ],
  latency: [
    { key: 'target_agent', hint: 'peer agent' },
    { key: 'count', hint: '20' },
    { key: 'interval', hint: '0.2 (seconds)' },
    { key: 'packetSize', hint: '56' },
  ],
}

const MODES = [
  { value: 'parallel', help: 'all targets at once, one round per repetition' },
  { value: 'sequential', help: 'one target at a time: no shared network or power interference' },
  { value: 'synchronized', help: 'all targets start at the same instant (prepare, then coordinated start)' },
]

export function NewExperimentPage() {
  const agents = usePoll(api.agents, 5000)
  const all = agents.data ?? []
  const benchmarks = useMemo(() => Array.from(new Set(all.flatMap((a) => a.info.capabilities ?? []))).sort(), [all])

  const [name, setName] = useState('')
  const [description, setDescription] = useState('')
  const [benchmark, setBenchmark] = useState('')
  const [targets, setTargets] = useState<string[]>([])
  const [mode, setMode] = useState('parallel')
  const [repetitions, setRepetitions] = useState(3)
  const [cooldown, setCooldown] = useState(10)
  const [metrics, setMetrics] = useState(true)
  const [values, setValues] = useState<Record<string, string>>({})
  const [extra, setExtra] = useState<Array<{ key: string; value: string }>>([])
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const bench = benchmark || benchmarks[0] || ''
  const preset = PRESETS[bench] ?? []
  const capable = (id: string) => all.find((a) => a.agent_id === id)?.info.capabilities?.includes(bench) ?? false
  const chosen = targets.filter(capable)

  const parameters = (): Record<string, unknown> => {
    const p: Record<string, unknown> = {}
    for (const { key } of preset) if (values[key]?.trim()) p[key] = typedValue(values[key])
    for (const { key, value } of extra) if (key.trim() && value.trim()) p[key.trim()] = typedValue(value)
    return p
  }

  const submit = async (e: FormEvent) => {
    e.preventDefault()
    if (!chosen.length) { setError('choose at least one target agent that has this benchmark'); return }
    setBusy(true)
    try {
      const exp = await api.createExperiment({
        name: name.trim() || `${bench}-${chosen.join('-')}`.replace(/[^A-Za-z0-9._-]/g, '-').slice(0, 64),
        description: description.trim() || undefined,
        benchmark: bench,
        parameters: parameters(),
        targets: chosen,
        mode,
        repetitions,
        cooldown_seconds: cooldown,
        sample_interval_ms: metrics ? 500 : null,
      })
      navigate('experiments', exp.experiment_id)
    } catch (x) {
      setError((x as Error).message)
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      <h1>New experiment</h1>
      <ErrorBox error={agents.error} />
      <form onSubmit={submit} className="form">
        <Section title="What to run">
          <div className="fields">
            <label>Benchmark
              <select value={bench} onChange={(e) => { setBenchmark(e.target.value); setValues({}) }}>
                {benchmarks.map((b) => <option key={b}>{b}</option>)}
              </select>
            </label>
            <label>Name
              <input value={name} onChange={(e) => setName(e.target.value)} placeholder={`${bench}-comparison`} pattern="[A-Za-z0-9][A-Za-z0-9._\-]{0,63}" title="letters, digits, . _ -" />
            </label>
            <label className="wide">Description
              <input value={description} onChange={(e) => setDescription(e.target.value)} placeholder="optional" />
            </label>
          </div>
          <h3>Parameters <span className="muted small">leave blank for the default</span></h3>
          <div className="fields">
            {preset.map((p) => (
              <label key={p.key}>{p.key}
                {p.key === 'target_agent' ? (
                  <select value={values[p.key] ?? ''} onChange={(e) => setValues({ ...values, [p.key]: e.target.value })}>
                    <option value="">–</option>
                    {all.map((a) => <option key={a.agent_id}>{a.agent_id}</option>)}
                  </select>
                ) : p.choices ? (
                  <select value={values[p.key] ?? ''} onChange={(e) => setValues({ ...values, [p.key]: e.target.value })}>
                    <option value="">default ({p.hint})</option>
                    {p.choices.map((c) => <option key={c}>{c}</option>)}
                  </select>
                ) : (
                  <input value={values[p.key] ?? ''} placeholder={p.hint} onChange={(e) => setValues({ ...values, [p.key]: e.target.value })} />
                )}
              </label>
            ))}
          </div>
          {extra.map((row, i) => (
            <div key={i} className="fields">
              <label>Other parameter<input value={row.key} onChange={(e) => setExtra(extra.map((r, j) => (j === i ? { ...r, key: e.target.value } : r)))} /></label>
              <label>Value<input value={row.value} onChange={(e) => setExtra(extra.map((r, j) => (j === i ? { ...r, value: e.target.value } : r)))} /></label>
              <button type="button" className="link" onClick={() => setExtra(extra.filter((_, j) => j !== i))}>remove</button>
            </div>
          ))}
          <button type="button" className="link" onClick={() => setExtra([...extra, { key: '', value: '' }])}>+ another parameter</button>
        </Section>

        <Section title="Where">
          {!all.length && <p className="muted">No agents registered.</p>}
          <div className="targets">
            {all.map((a) => {
              const ok = a.info.capabilities?.includes(bench)
              return (
                <label key={a.agent_id} className={`target ${ok ? '' : 'disabled'}`}>
                  <input type="checkbox" disabled={!ok} checked={targets.includes(a.agent_id) && !!ok}
                    onChange={(e) => setTargets(e.target.checked ? [...targets, a.agent_id] : targets.filter((t) => t !== a.agent_id))} />
                  <Swatch color={agentColor(a.agent_id)} />
                  <span>{a.agent_id}</span>
                  <Status value={a.status} />
                  <span className="muted small">{ok ? (a.info.hardware ?? a.info.architecture) : `no ${bench}`}</span>
                </label>
              )
            })}
          </div>
        </Section>

        <Section title="How">
          <div className="fields">
            <fieldset className="wide">
              <legend>Mode</legend>
              {MODES.map((m) => (
                <label key={m.value} className="radio">
                  <input type="radio" name="mode" value={m.value} checked={mode === m.value} onChange={() => setMode(m.value)} />
                  <strong>{m.value}</strong> <span className="muted">{m.help}</span>
                </label>
              ))}
            </fieldset>
            <label>Repetitions<input type="number" min={1} max={100} value={repetitions} onChange={(e) => setRepetitions(Number(e.target.value))} /></label>
            <label>Cooldown between rounds (s)<input type="number" min={0} max={3600} value={cooldown} onChange={(e) => setCooldown(Number(e.target.value))} /></label>
            <label className="check"><input type="checkbox" checked={metrics} onChange={(e) => setMetrics(e.target.checked)} /> Sample CPU, temperature and frequency every 500 ms</label>
          </div>
        </Section>

        <ErrorBox error={error} />
        <div className="actions">
          <button type="submit" className="primary" disabled={busy || !bench}>
            {busy ? 'Starting…' : `Start: ${chosen.length} agent(s) × ${repetitions} = ${chosen.length * repetitions} runs`}
          </button>
        </div>
      </form>
    </>
  )
}
