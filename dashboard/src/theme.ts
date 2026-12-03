/**
 * Chart colors: the validated reference palette (dataviz skill), light and dark
 * steps. Series colors follow the agent, never its rank: an agent's slot is its
 * place in the controller's agent list (registration order), appended to and
 * never reordered, so filters and newly registered agents repaint nobody.
 * Past eight agents, hues would repeat; charts then rely on legend + table.
 */
const LIGHT = ['#257de0', '#f47230', '#00b894', '#f2a600', '#ee7fac', '#008a17', '#6a4ce2', '#ec4647']
const DARK = ['#338ced', '#e76624', '#00a888', '#d28e05', '#e24d8b', '#0aac23', '#9887ef', '#eb6263']

export function isDark(): boolean {
  const t = document.documentElement.dataset.theme
  if (t === 'dark') return true
  if (t === 'light') return false
  return window.matchMedia?.('(prefers-color-scheme: dark)').matches ?? false
}

let order: string[] = []

/** Called with the controller's agent list (registration order); new ids take the next slot. */
export function registerAgents(ids: string[]) {
  for (const id of ids) if (!order.includes(id)) order.push(id)
}

export function agentColor(id: string): string {
  if (!order.includes(id)) registerAgents([id])
  const p = isDark() ? DARK : LIGHT
  return p[order.indexOf(id) % p.length]
}

export function chrome() {
  const dark = isDark()
  return {
    text: dark ? '#efefef' : '#191919',
    muted: dark ? '#9c9c9c' : '#666666',
    grid: dark ? '#303030' : '#e7e7e7',
    axis: dark ? '#474747' : '#c2c2c2',
    surface: dark ? '#191919' : '#ffffff',
    series1: dark ? DARK[0] : LIGHT[0],
  }
}
