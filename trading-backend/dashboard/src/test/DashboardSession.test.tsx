import { render, screen, fireEvent } from '@testing-library/react'
import { vi, test, expect, afterEach } from 'vitest'
import { DashboardSession } from '../DashboardSession'

afterEach(() => { vi.unstubAllGlobals() })

test('mounts private children only after confirming the secure cookie', async () => {
  const request = vi.fn()
    .mockResolvedValueOnce({status:401}).mockResolvedValueOnce({status:204}).mockResolvedValueOnce({status:204})
  vi.stubGlobal('fetch',request)
  render(<DashboardSession><p>Portfolio</p></DashboardSession>)
  const input = await screen.findByLabelText('Dashboard access token')
  expect(screen.queryByText('Portfolio')).toBeNull()
  fireEvent.change(input,{target:{value:'test-only'}})
  fireEvent.click(screen.getByText('Sign in'))
  await screen.findByText('Portfolio')
  expect(request.mock.calls[1][0]).toBe('/api/session')
  expect(request.mock.calls[1][1]).toMatchObject({method:'POST',redirect:'error',headers:{Authorization:'Bearer test-only'}})
  expect(request.mock.calls[2][1].headers).toBeUndefined()
  expect(localStorage.length).toBe(0)
  expect(sessionStorage.length).toBe(0)
})

test('refused sign-in clears the input and keeps the application unmounted', async () => {
  vi.stubGlobal('fetch',vi.fn().mockResolvedValue({status:401}))
  render(<DashboardSession><p>Portfolio</p></DashboardSession>)
  const input = await screen.findByLabelText('Dashboard access token')
  fireEvent.change(input,{target:{value:'wrong'}})
  fireEvent.click(screen.getByText('Sign in'))
  await screen.findByRole('alert')
  expect(input).toHaveValue('')
  expect(screen.queryByText('Portfolio')).toBeNull()
})
