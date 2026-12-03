/** Number, time and CSV formatting shared by pages and exports. */

export function num(v: number | null | undefined, digits = 2): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '–'
  const abs = Math.abs(v)
  if (abs !== 0 && (abs >= 1e7 || abs < 10 ** -digits)) return v.toExponential(2)
  return v.toLocaleString(undefined, { minimumFractionDigits: 0, maximumFractionDigits: digits })
}

export function ratio(v: number | null | undefined): string {
  return v === null || v === undefined ? '–' : `${v.toFixed(2)}×`
}

export function time(iso: string | null | undefined): string {
  if (!iso) return '–'
  const d = new Date(iso)
  return d.toLocaleString(undefined, { year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', second: '2-digit' })
}

export function ago(iso: string | null | undefined, now = Date.now()): string {
  if (!iso) return '–'
  const s = Math.max(0, Math.round((now - new Date(iso).getTime()) / 1000))
  if (s < 60) return `${s}s ago`
  if (s < 3600) return `${Math.floor(s / 60)}m ago`
  if (s < 86400) return `${Math.floor(s / 3600)}h ago`
  return `${Math.floor(s / 86400)}d ago`
}

export function duration(start: string | null | undefined, end: string | null | undefined): string {
  if (!start) return '–'
  const ms = (end ? new Date(end).getTime() : Date.now()) - new Date(start).getTime()
  if (ms < 1000) return `${ms} ms`
  const s = ms / 1000
  return s < 120 ? `${s.toFixed(1)} s` : `${Math.floor(s / 60)} m ${Math.round(s % 60)} s`
}

export function params(p: Record<string, unknown> | null | undefined): string {
  const e = Object.entries(p ?? {})
  return e.length ? e.map(([k, v]) => `${k}=${typeof v === 'object' ? JSON.stringify(v) : String(v)}`).join(' ') : 'defaults'
}

export function csvCell(v: unknown): string {
  if (v === null || v === undefined) return ''
  const s = typeof v === 'object' ? JSON.stringify(v) : String(v)
  return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
}

export function csv(header: string[], rows: unknown[][]): string {
  return [header, ...rows].map((r) => r.map(csvCell).join(',')).join('\n') + '\n'
}

export function download(name: string, content: string, type = 'text/csv') {
  const url = URL.createObjectURL(new Blob([content], { type }))
  const a = document.createElement('a')
  a.href = url
  a.download = name
  a.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

/** Per-run, per-metric rows: the same layout as `dbo remote experiment report --format csv`. */
export function reportCsv(r: {
  experiment: { experiment_id: string }
  runs: Array<{ round: number; repetition: number; agent_id: string; run_id: string; state: string; started_at: string | null; start_error_ms: number | null; measurements: Record<string, { value: number; unit: string }> }>
}): string {
  const rows: unknown[][] = []
  for (const run of r.runs) {
    const base = [r.experiment.experiment_id, run.round, run.repetition, run.agent_id, run.run_id, run.state, run.started_at, run.start_error_ms]
    const ms = Object.entries(run.measurements ?? {})
    if (!ms.length) rows.push([...base, '', '', ''])
    for (const [k, m] of ms) rows.push([...base, k, m.value, m.unit])
  }
  return csv(['experiment_id', 'round', 'repetition', 'agent_id', 'run_id', 'state', 'started_at', 'start_error_ms', 'metric', 'value', 'unit'], rows)
}

export const TERMINAL = ['COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLED', 'PARTIAL']

/** Parameter text as the CLI's -p key=value types it: integers, decimals and booleans become values. */
export function typedValue(v: string): string | number | boolean {
  const t = v.trim()
  if (/^-?\d{1,9}$/.test(t)) return parseInt(t, 10)
  if (/^-?\d+\.\d+$/.test(t)) return parseFloat(t)
  if (t === 'true' || t === 'false') return t === 'true'
  return t
}
