import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import SessionPage from './SessionPage'

afterEach(() => {
  vi.restoreAllMocks()
})

describe('SessionPage S1 login', () => {
  it('signs in through /api/v1/auth/login and activates the returned token', async () => {
    const user = userEvent.setup()
    const onCustomerTokenChange = vi.fn()
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ access_token: 's1-jwt-token' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      })
    )

    render(
      <SessionPage
        customerToken=""
        onCustomerTokenChange={onCustomerTokenChange}
        tokenLocked={false}
        health={{ liveness: 'online', readiness: 'online', checkedAt: null, detail: 'ok' }}
        onRefreshHealth={() => {}}
        theme="dark"
        onSetTheme={() => {}}
        currencyUnit="IRR"
        onSetCurrencyUnit={() => {}}
      />
    )

    await user.type(screen.getByLabelText('کد ملی (ورود مستقیم با S1)'), '0012345678')
    await user.type(screen.getByLabelText('رمز عبور'), 'secret-pass')
    await user.click(screen.getByRole('button', { name: 'ورود با S1' }))

    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        '/api/v1/auth/login',
        expect.objectContaining({
          method: 'POST',
          body: JSON.stringify({ national_code: '0012345678', password: 'secret-pass' }),
        })
      )
      expect(onCustomerTokenChange).toHaveBeenCalledWith('s1-jwt-token')
    })
  })
})
