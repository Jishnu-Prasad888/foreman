import { useCallback, useEffect, useRef, useState } from 'react'

/** Loads now and every `intervalMs` (0 = once) while mounted; keeps the last good data on errors. */
export function usePoll<T>(load: () => Promise<T>, intervalMs: number, deps: unknown[] = []) {
  const [data, setData] = useState<T | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)
  const loadRef = useRef(load)
  loadRef.current = load

  const reload = useCallback(async () => {
    try {
      const d = await loadRef.current()
      setData(d)
      setError(null)
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e))
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    setLoading(true)
    setData(null)
    let alive = true
    let timer: ReturnType<typeof setTimeout> | undefined
    const tick = async () => {
      await reload()
      if (alive && intervalMs > 0) timer = setTimeout(tick, document.hidden ? intervalMs * 4 : intervalMs)
    }
    tick()
    return () => {
      alive = false
      if (timer) clearTimeout(timer)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps)

  return { data, error, loading, reload }
}

/** Changes when the color scheme changes, so charts re-read their colors. */
export function useSchemeVersion(): number {
  const [v, setV] = useState(0)
  useEffect(() => {
    const mq = window.matchMedia('(prefers-color-scheme: dark)')
    const on = () => setV((x) => x + 1)
    mq.addEventListener('change', on)
    window.addEventListener('dbo-theme', on)
    return () => {
      mq.removeEventListener('change', on)
      window.removeEventListener('dbo-theme', on)
    }
  }, [])
  return v
}
