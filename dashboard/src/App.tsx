import { FormEvent, useEffect, useState } from 'react'
import { api, ApiError, auth } from './api'
import { ErrorBox } from './components/ui'
import { AgentPage } from './pages/AgentDetail'
import { AgentsPage } from './pages/Agents'
import { ExperimentPage, ExperimentsPage } from './pages/Experiments'
import { HistoryPage } from './pages/History'
import { NewExperimentPage } from './pages/NewExperiment'
import { RunPage, RunsPage } from './pages/Runs'
import { href, useRoute } from './router'

type AuthState = 'checking' | 'ok' | 'needed'

function useAuth(): [AuthState, () => void] {
  const [state, setState] = useState<AuthState>('checking')
  const check = () => {
    api.agents().then(() => setState('ok')).catch((e) => setState(e instanceof ApiError && e.status === 401 ? 'needed' : 'ok'))
  }
  useEffect(() => {
    check()
    const on = () => (auth.token ? check() : setState('needed'))
    window.addEventListener('dbo-auth', on)
    return () => window.removeEventListener('dbo-auth', on)
  }, [])
  return [state, check]
}

function Login() {
  const [token, setToken] = useState('')
  const [error, setError] = useState<string | null>(null)
  const submit = async (e: FormEvent) => {
    e.preventDefault()
    auth.set(token.trim())
    try {
      await api.agents()
    } catch (x) {
      setError(x instanceof ApiError && x.status === 401 ? 'The controller rejected that token.' : (x as Error).message)
    }
  }
  return (
    <main className="login">
      <form onSubmit={submit} className="card">
        <h1>DBO controller</h1>
        <p className="muted">Enter the controller's token (the value of <code>DBO_TOKEN</code>). It is kept in this tab only.</p>
        <input type="password" autoFocus value={token} onChange={(e) => setToken(e.target.value)} placeholder="token" aria-label="token" />
        <ErrorBox error={error} />
        <button className="primary" type="submit" disabled={!token.trim()}>Connect</button>
      </form>
    </main>
  )
}

function Page({ route }: { route: string[] }) {
  const [section, id] = route
  switch (section) {
    case undefined:
    case 'agents': return id ? <AgentPage id={id} /> : <AgentsPage />
    case 'experiments': return id === 'new' ? <NewExperimentPage /> : id ? <ExperimentPage id={id} /> : <ExperimentsPage />
    case 'runs': return id ? <RunPage id={id} /> : <RunsPage />
    case 'history': return <HistoryPage />
    default: return <p>Not found. <a href={href('agents')}>Agents</a></p>
  }
}

const NAV = [
  ['agents', 'Agents'],
  ['experiments', 'Experiments'],
  ['runs', 'Runs'],
  ['history', 'History & comparison'],
]

function ThemeToggle() {
  const [theme, setTheme] = useState(localStorage.getItem('dbo-theme') ?? 'auto')
  useEffect(() => {
    if (theme === 'auto') delete document.documentElement.dataset.theme
    else document.documentElement.dataset.theme = theme
    localStorage.setItem('dbo-theme', theme)
    window.dispatchEvent(new Event('dbo-theme'))
  }, [theme])
  return (
    <select className="theme" value={theme} onChange={(e) => setTheme(e.target.value)} aria-label="color scheme">
      <option value="auto">Auto</option>
      <option value="light">Light</option>
      <option value="dark">Dark</option>
    </select>
  )
}

export function App() {
  const [state] = useAuth()
  const route = useRoute()
  if (state === 'checking') return null
  if (state === 'needed') return <Login />
  const section = route[0] ?? 'agents'
  return (
    <div className="app">
      <header className="top">
        <a className="brand" href={href('agents')}>DBO</a>
        <nav>
          {NAV.map(([k, label]) => <a key={k} href={href(k)} className={section === k ? 'on' : ''}>{label}</a>)}
        </nav>
        <div className="spacer" />
        <ThemeToggle />
        {auth.token && <button className="link" onClick={() => auth.set(null)}>Sign out</button>}
      </header>
      <main className="content"><Page route={route} /></main>
    </div>
  )
}
