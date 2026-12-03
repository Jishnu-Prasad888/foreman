import {
  BarElement, CategoryScale, Chart as ChartJS, ChartOptions, Filler, Legend, LinearScale, LineElement, Plugin, PointElement, Tooltip,
} from 'chart.js'
import { Bar, Line } from 'react-chartjs-2'
import { num } from '../format'
import { useSchemeVersion } from '../hooks'
import { agentColor, chrome } from '../theme'

ChartJS.register(CategoryScale, LinearScale, PointElement, LineElement, BarElement, Tooltip, Legend, Filler)
ChartJS.defaults.font.family = 'system-ui, -apple-system, "Segoe UI", sans-serif'
ChartJS.defaults.font.size = 12
ChartJS.defaults.animation = false

function clock(ms: number, withDate: boolean): string {
  const d = new Date(ms)
  return withDate
    ? d.toLocaleString(undefined, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' })
    : d.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit', second: '2-digit' })
}

function xLabel(ms: number, elapsed: boolean, withDate: boolean): string {
  return elapsed ? `${num(ms / 1000, 1)} s` : clock(ms, withDate)
}

function axes(unit: string | null | undefined, spanMs: number, yMin: number | undefined, elapsed: boolean) {
  const c = chrome()
  const withDate = spanMs > 20 * 3600_000
  return {
    x: {
      type: 'linear' as const,
      grid: { display: false },
      border: { color: c.axis },
      ticks: { color: c.muted, maxTicksLimit: 5, maxRotation: 0, autoSkipPadding: 16, callback: (v: number | string) => xLabel(Number(v), elapsed, withDate) },
    },
    y: {
      min: yMin,
      grid: { color: c.grid, lineWidth: 1 },
      border: { display: false },
      ticks: { color: c.muted, maxTicksLimit: 5, callback: (v: number | string) => num(Number(v), 1) },
      title: unit ? { display: true, text: unit, color: c.muted } : undefined,
    },
  }
}

function tooltip(unit?: string | null) {
  const c = chrome()
  return {
    backgroundColor: c.surface,
    titleColor: c.text,
    bodyColor: c.text,
    borderColor: c.axis,
    borderWidth: 1,
    padding: 8,
    boxPadding: 4,
    callbacks: {
      label: (ctx: any) => ` ${ctx.dataset.label ? ctx.dataset.label + ': ' : ''}${num(ctx.parsed.y ?? ctx.parsed.x)}${unit ? ' ' + unit : ''}`,
    },
  }
}

/** Vertical hairline at the hovered x (the crosshair). */
const crosshair: Plugin<'line'> = {
  id: 'crosshair',
  afterDatasetsDraw(chart) {
    const active = chart.tooltip?.getActiveElements?.()
    if (!active?.length) return
    const x = active[0].element.x
    const { top, bottom } = chart.chartArea
    const g = chart.ctx
    g.save()
    g.strokeStyle = chrome().axis
    g.lineWidth = 1
    g.beginPath()
    g.moveTo(x, top)
    g.lineTo(x, bottom)
    g.stroke()
    g.restore()
  },
}

export interface Series {
  label: string
  color: string
  points: Array<{ x: number; y: number | null }>
}

/** One measure over time; one series = no legend (the title names it). */
export function TimeLine({ series, unit, height = 180, yMin, ariaLabel, elapsed = false }: {
  series: Series[]; unit?: string | null; height?: number; yMin?: number; ariaLabel: string
  /** x is milliseconds since the start, not a timestamp */
  elapsed?: boolean
}) {
  const v = useSchemeVersion()
  const xs = series.flatMap((s) => s.points.map((p) => p.x))
  const span = xs.length ? Math.max(...xs) - Math.min(...xs) : 0
  const multi = series.length > 1
  const options: ChartOptions<'line'> = {
    responsive: true,
    maintainAspectRatio: false,
    interaction: { mode: multi ? 'nearest' : 'index', intersect: false },
    scales: axes(unit, span, yMin, elapsed) as any,
    plugins: {
      legend: multi ? { position: 'top', align: 'start', labels: { color: chrome().text, boxWidth: 10, boxHeight: 10, usePointStyle: true } } : { display: false },
      tooltip: { ...tooltip(unit), callbacks: { ...tooltip(unit).callbacks, title: (items: any[]) => xLabel(items[0].parsed.x as number, elapsed, true) } } as any,
    },
    elements: { line: { borderWidth: 2, tension: 0 }, point: { radius: multi ? 3 : 0, hoverRadius: 5, hitRadius: 8 } },
  }
  return (
    <div className="chart" style={{ height }} role="img" aria-label={ariaLabel}>
      <Line
        key={v}
        options={options}
        plugins={[crosshair]}
        data={{
          datasets: series.map((s) => ({
            label: s.label, data: s.points, borderColor: s.color, backgroundColor: s.color, spanGaps: false,
            pointBorderColor: chrome().surface, pointBorderWidth: 2,
          })),
        }}
      />
    </div>
  )
}

/** Mean per agent with ±1 sd whiskers. Horizontal bars, baseline at zero. */
export function AgentBars({ rows, unit, ariaLabel }: {
  rows: Array<{ agent: string; mean: number; stddev: number; n: number }>; unit: string | null; ariaLabel: string
}) {
  const v = useSchemeVersion()
  const c = chrome()
  const whiskers: Plugin<'bar'> = {
    id: 'whiskers',
    afterDatasetsDraw(chart) {
      const meta = chart.getDatasetMeta(0)
      const x = chart.scales.x
      const g = chart.ctx
      g.save()
      g.strokeStyle = chrome().text
      g.lineWidth = 1.5
      meta.data.forEach((bar: any, i) => {
        const r = rows[i]
        if (!r || r.n < 2 || !r.stddev) return
        const lo = x.getPixelForValue(Math.max(0, r.mean - r.stddev))
        const hi = x.getPixelForValue(r.mean + r.stddev)
        const y = bar.y
        g.beginPath()
        g.moveTo(lo, y); g.lineTo(hi, y)
        g.moveTo(lo, y - 5); g.lineTo(lo, y + 5)
        g.moveTo(hi, y - 5); g.lineTo(hi, y + 5)
        g.stroke()
      })
      g.restore()
    },
  }
  const options: ChartOptions<'bar'> = {
    indexAxis: 'y',
    responsive: true,
    maintainAspectRatio: false,
    scales: {
      x: { beginAtZero: true, grid: { color: c.grid }, border: { display: false }, ticks: { color: c.muted, maxTicksLimit: 6, callback: (t) => num(Number(t), 1) },
           title: unit ? { display: true, text: unit, color: c.muted } : undefined },
      y: { grid: { display: false }, border: { color: c.axis }, ticks: { color: c.text } },
    },
    plugins: {
      legend: { display: false },
      tooltip: {
        ...tooltip(unit),
        callbacks: { label: (ctx: any) => { const r = rows[ctx.dataIndex]; return ` ${num(r.mean)} ± ${num(r.stddev)} ${unit ?? ''} (n=${r.n})` } },
      } as any,
    },
  }
  return (
    <div className="chart" style={{ height: 40 + rows.length * 38 }} role="img" aria-label={ariaLabel}>
      <Bar
        key={v}
        options={options}
        plugins={[whiskers]}
        data={{
          labels: rows.map((r) => r.agent),
          datasets: [{
            data: rows.map((r) => r.mean),
            backgroundColor: rows.map((r) => agentColor(r.agent)),
            borderRadius: 4, borderSkipped: 'start', maxBarThickness: 22, categoryPercentage: 0.8, barPercentage: 0.9,
          }],
        }}
      />
    </div>
  )
}
