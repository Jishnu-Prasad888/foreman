/** The controller's JSON API. The token lives in sessionStorage: gone when the tab closes. */

const TOKEN_KEY = 'dbo-token'

export class ApiError extends Error {
  constructor(public status: number, message: string) {
    super(message)
  }
}

export const auth = {
  get token(): string | null {
    return sessionStorage.getItem(TOKEN_KEY)
  },
  set(token: string | null) {
    if (token) sessionStorage.setItem(TOKEN_KEY, token)
    else sessionStorage.removeItem(TOKEN_KEY)
    window.dispatchEvent(new Event('dbo-auth'))
  },
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (auth.token) headers.Authorization = `Bearer ${auth.token}`
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  let res: Response
  try {
    res = await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) })
  } catch {
    throw new ApiError(0, 'cannot reach the controller')
  }
  const text = await res.text()
  let data: any = null
  try {
    data = text ? JSON.parse(text) : null
  } catch {
    /* non-JSON error page */
  }
  if (res.status === 401) auth.set(null)
  if (!res.ok) throw new ApiError(res.status, data?.error ?? `HTTP ${res.status}`)
  return data as T
}

export function query(params: Record<string, string | number | null | undefined>): string {
  const q = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) if (v !== null && v !== undefined && v !== '') q.set(k, String(v))
  const s = q.toString()
  return s ? `?${s}` : ''
}

// ---- types (the subset the dashboard reads) --------------------------------

export type AgentStatus = 'ONLINE' | 'STALE' | 'OFFLINE'

export interface Agent {
  agent_id: string
  status: AgentStatus
  registered_at: string
  last_seen: string
  address: string | null
  info: {
    hostname?: string
    architecture?: string
    hardware?: string
    os?: string
    kernel?: string
    agent_version?: string
    cpu?: { model?: string; cores?: number }
    memory?: { total_mb?: number }
    capabilities?: string[]
    services?: Record<string, { port?: number; running?: boolean }>
  }
  last_heartbeat: {
    status?: string
    active_run?: string | null
    queued_runs?: number
    cpu_usage?: number
    memory_usage?: number
    load_1m?: number
    cpu_temperature_c?: number
    cpu_frequency_mhz?: number
    clock_offset_ms?: number
  }
}

export interface TelemetryPoint {
  t: string
  status?: string
  active_run?: string
  cpu_usage?: number
  memory_usage?: number
  load_1m?: number
  cpu_temperature_c?: number
  cpu_frequency_mhz?: number
}

export interface Measurement {
  value: number
  unit: string
  source?: string
}

export interface Run {
  run_id: string
  experiment_id: string
  agent_id: string
  benchmark: string
  parameters: Record<string, unknown>
  repetition: number | null
  round: number | null
  synchronized: boolean
  state: string
  cancel_requested: boolean
  error_message: string | null
  created_at: string
  started_at: string | null
  finished_at: string | null
  result?: RunResult | null
}

export interface RunResult {
  status: string
  error_message?: string | null
  warnings?: string[]
  benchmark?: { type?: string; tool?: string; tool_version?: string; command?: string[]; parameters?: Record<string, unknown> }
  execution?: { started_at?: string; finished_at?: string; duration_seconds?: number }
  measurements?: Record<string, Measurement>
  samples?: Array<Record<string, number | string | null>>
  environment?: Record<string, unknown>
  details?: Record<string, unknown>
  synchronization?: Record<string, unknown>
  raw_output?: string | null
}

export interface Experiment {
  experiment_id: string
  name: string
  description: string | null
  benchmark: string
  parameters: Record<string, unknown>
  targets: string[]
  mode: string
  repetitions: number
  cooldown_seconds: number
  state: string
  created_at: string
  started_at: string | null
  finished_at: string | null
  rounds_total: number
  current_round: number
  runs_total?: number
  runs_completed?: number
  runs_failed?: number
  runs?: Run[]
}

export interface StatsMap {
  n: number
  mean: number
  median: number
  min: number
  max: number
  stddev: number
  cv_percent: number
}

export interface ComparisonRow {
  metric: string
  unit: string | null
  agents: Record<string, { mean: number; stddev: number; n: number; relative_to_first: number | null } | null>
}

export interface ReportAgent {
  agent_id: string
  hardware?: string
  cpu_model?: string
  cpu_cores?: number
  kernel?: string
  cpu_governor?: string
  tool_version?: string
  runs_total: number
  runs_completed: number
  failures: Array<{ run_id: string; state: string; error: string | null }>
}

export interface ExperimentReport {
  experiment: Experiment
  agents: ReportAgent[]
  comparison: ComparisonRow[]
  synchronization: {
    rounds: Array<{ round: number; agents: number; start_spread_ms: number; max_abs_start_error_ms: number | null; clock_uncertainty_ms: number | null }>
  }
  runs: Array<{ run_id: string; agent_id: string; round: number; repetition: number; state: string; started_at: string | null; start_error_ms: number | null; measurements: Record<string, { value: number; unit: string }> }>
  warnings: string[]
}

export interface HistoryPoint {
  run_id: string
  experiment_id: string
  agent_id: string
  parameters: Record<string, unknown>
  started_at: string | null
  tool_version: string | null
  value: number
  unit: string | null
}

export interface History {
  benchmark: string
  metric: string
  unit: string | null
  agents: Record<string, { stats: StatsMap | null; tool_versions: Record<string, StatsMap | null> }>
  points: HistoryPoint[]
}

export interface Comparison {
  benchmark: string
  agents: string[]
  runs_used: number
  groups: Array<{
    parameters: Record<string, unknown>
    agents: ReportAgent[]
    comparison: ComparisonRow[]
    runs: Array<{ run_id: string; agent_id: string; experiment_id: string; started_at: string | null }>
    warnings: string[]
  }>
}

// ---- endpoints -------------------------------------------------------------

export const api = {
  health: () => request<{ status: string; version: string }>('GET', '/api/health'),
  agents: () => request<{ agents: Agent[] }>('GET', '/api/agents').then((r) => r.agents),
  telemetry: (id: string, since?: string) =>
    request<{ points: TelemetryPoint[]; heartbeat_interval_ms: number }>('GET', `/api/agents/${encodeURIComponent(id)}/telemetry${query({ since })}`),
  runs: (f: { agent?: string; benchmark?: string; experiment?: string; limit?: number } = {}) =>
    request<{ runs: Run[] }>('GET', `/api/runs${query(f)}`).then((r) => r.runs),
  run: (id: string) => request<Run>('GET', `/api/runs/${encodeURIComponent(id)}`),
  cancelRun: (id: string) => request<Run>('POST', `/api/runs/${encodeURIComponent(id)}/cancel`, {}),
  submitRun: (body: Record<string, unknown>) => request<Run>('POST', '/api/runs', body),
  experiments: (limit = 200) => request<{ experiments: Experiment[] }>('GET', `/api/experiments${query({ limit })}`).then((r) => r.experiments),
  experiment: (id: string) => request<Experiment>('GET', `/api/experiments/${encodeURIComponent(id)}`),
  report: (id: string) => request<ExperimentReport>('GET', `/api/experiments/${encodeURIComponent(id)}/report`),
  createExperiment: (body: Record<string, unknown>) => request<Experiment>('POST', '/api/experiments', body),
  cancelExperiment: (id: string) => request<Experiment>('POST', `/api/experiments/${encodeURIComponent(id)}/cancel`, {}),
  metrics: (benchmark: string, agent?: string) =>
    request<{ metrics: string[] }>('GET', `/api/metrics${query({ benchmark, agent })}`).then((r) => r.metrics),
  history: (benchmark: string, metric: string, agent?: string, limit?: number) =>
    request<History>('GET', `/api/history${query({ benchmark, metric, agent, limit })}`),
  compare: (benchmark: string, agents: string[], limit?: number) =>
    request<Comparison>('GET', `/api/compare${query({ benchmark, agents: agents.join(','), limit })}`),
}
