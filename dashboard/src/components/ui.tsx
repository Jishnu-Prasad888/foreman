import { ReactNode, useState } from 'react'
import type { AgentStatus } from '../api'

const STATUS_ICON: Record<string, string> = {
  ONLINE: '●', STALE: '◐', OFFLINE: '○',
  COMPLETED: '✓', RUNNING: '▶', READY: '◷', ASSIGNED: '→', QUEUED: '…', PENDING: '·',
  FAILED: '✕', TIMED_OUT: '⏱', CANCELLED: '⊘', PARTIAL: '◑',
}

const STATUS_TONE: Record<string, string> = {
  ONLINE: 'good', COMPLETED: 'good',
  STALE: 'warning', PARTIAL: 'warning', TIMED_OUT: 'serious',
  FAILED: 'critical', OFFLINE: 'neutral', CANCELLED: 'neutral',
  RUNNING: 'active', READY: 'active', ASSIGNED: 'active', QUEUED: 'neutral', PENDING: 'neutral',
}

/** State with an icon and a label: never color alone. */
export function Status({ value }: { value: AgentStatus | string }) {
  return (
    <span className={`status tone-${STATUS_TONE[value] ?? 'neutral'}`}>
      <span aria-hidden="true">{STATUS_ICON[value] ?? '•'}</span> {value.replace('_', ' ')}
    </span>
  )
}

export function Swatch({ color }: { color: string }) {
  return <span className="swatch" style={{ background: color }} aria-hidden="true" />
}

export function ErrorBox({ error }: { error: string | null }) {
  return error ? <div className="error" role="alert">{error}</div> : null
}

export function Empty({ children }: { children: ReactNode }) {
  return <div className="empty">{children}</div>
}

export function Section({ title, actions, children }: { title: ReactNode; actions?: ReactNode; children: ReactNode }) {
  return (
    <section className="card">
      <header className="card-head">
        <h2>{title}</h2>
        {actions && <div className="card-actions">{actions}</div>}
      </header>
      {children}
    </section>
  )
}

export function Kv({ items }: { items: Array<[string, ReactNode]> }) {
  return (
    <dl className="kv">
      {items.map(([k, v]) => (
        <div key={k}>
          <dt>{k}</dt>
          <dd>{v ?? '–'}</dd>
        </div>
      ))}
    </dl>
  )
}

/** A chart with a table view one click away (identity is never color-only). */
export function ChartOrTable({ chart, table, initial = 'chart' }: { chart: ReactNode; table: ReactNode; initial?: 'chart' | 'table' }) {
  const [view, setView] = useState(initial)
  return (
    <div>
      <div className="seg" role="tablist">
        <button role="tab" aria-selected={view === 'chart'} className={view === 'chart' ? 'on' : ''} onClick={() => setView('chart')}>Chart</button>
        <button role="tab" aria-selected={view === 'table'} className={view === 'table' ? 'on' : ''} onClick={() => setView('table')}>Table</button>
      </div>
      {view === 'chart' ? chart : table}
    </div>
  )
}

export function Progress({ done, failed, total }: { done: number; failed: number; total: number }) {
  const pct = (n: number) => (total ? (100 * n) / total : 0)
  return (
    <span className="progress" title={`${done} completed, ${failed} failed, ${total} total`}>
      <span className="bar">
        <span className="ok" style={{ width: `${pct(done)}%` }} />
        <span className="bad" style={{ width: `${pct(failed)}%` }} />
      </span>
      <span className="num">{done}/{total}{failed ? ` · ${failed} failed` : ''}</span>
    </span>
  )
}
