import { useEffect, useState, type FormEvent, type ReactNode } from 'react'
import { LockKeyhole } from 'lucide-react'
import './DashboardSession.css'

const endpoint = '/api/session'
const options = { credentials: 'same-origin', cache: 'no-store', redirect: 'error' } as const

export function DashboardSession({ children }: { children: ReactNode }) {
  const [state, setState] = useState<'checking' | 'locked' | 'pending' | 'open'>('checking')
  const [error, setError] = useState('')

  useEffect(() => {
    if (state !== 'checking' && state !== 'open') return
    const abort = new AbortController()
    const check = async () => {
      try {
        const res = await fetch(endpoint, { ...options, signal: abort.signal })
        if (abort.signal.aborted) return
        if (res.status === 204) setState('open')
        else if (state === 'open') window.location.reload()
        else setState('locked')
      } catch {
        if (abort.signal.aborted) return
        if (state === 'open') window.location.reload()
        else setState('locked')
      }
    }
    if (state === 'checking') void check()
    const interval = window.setInterval(check, 15000)
    window.addEventListener('pageshow', check)
    window.addEventListener('focus', check)
    return () => {
      abort.abort()
      window.clearInterval(interval)
      window.removeEventListener('pageshow', check)
      window.removeEventListener('focus', check)
    }
  }, [state])

  const signIn = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault()
    const form = event.currentTarget
    const input = form.elements.namedItem('access') as HTMLInputElement
    const token = input.value.trim()
    input.value = ''
    setState('pending')
    setError('')
    try {
      const login = await fetch(endpoint, {
        ...options, method: 'POST', headers: { Authorization: 'Bearer ' + token },
      })
      if (login.status === 204 && (await fetch(endpoint, options)).status === 204) {
        setState('open')
        return
      }
      setError(login.status === 401 ? 'Access denied. Check your dashboard token.' :
        'Sign-in failed. Open this dashboard over HTTPS and allow secure cookies.')
    } catch {
      setError('Dashboard unavailable. Please try again.')
    }
    setState('locked')
  }

  if (state === 'open') return <>{children}</>
  return (
    <main className="session-gate">
      <form onSubmit={signIn} autoComplete="off">
        <LockKeyhole size={26} aria-hidden="true" />
        <h1>Trading Dashboard</h1>
        {state === 'checking' ? <p role="status">Checking session…</p> : <>
          <label htmlFor="access">Dashboard access token</label>
          <input id="access" name="access" type="password" required autoComplete="off"
            autoCapitalize="none" spellCheck={false} disabled={state === 'pending'} />
          <button disabled={state === 'pending'}>{state === 'pending' ? 'Signing in…' : 'Sign in'}</button>
          {error && <p role="alert">{error}</p>}
          <p>Use your dashboard viewer or admin token. Never enter an Alpaca API key.</p>
        </>}
      </form>
    </main>
  )
}

export function SignOut() {
  const [failed, setFailed] = useState(false)
  const logout = async () => {
    try {
      const res = await fetch(endpoint, { ...options, method: 'DELETE' })
      if (res.status === 204) {
        window.location.reload()
        return
      }
    } catch { /* keep the retry action available */ }
    setFailed(true)
  }
  return <button className="session-exit" onClick={logout}>{failed ? 'Retry sign out' : 'Sign out'}</button>
}
