import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import OperatorPage from './OperatorPage'

const TRANSFER_ID = '11111111-1111-1111-1111-111111111111'

afterEach(() => {
  vi.restoreAllMocks()
})

describe('OperatorPage', () => {
  it('loads escalated transfers and executes retry and close actions', async () => {
    const user = userEvent.setup()
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url.includes('/operator/escalations?limit=50')) {
        return new Response(
          JSON.stringify({
            count: 1,
            items: [
              {
                transfer_id: TRANSFER_ID,
                status: 'CLEARING',
                is_internal: false,
                latest_event_type: 'S5_INQUIRY_ESCALATED',
                escalated_at: '2026-12-28T12:00:00Z',
                latest_payload: '{"reason":"MAX_ATTEMPTS_EXCEEDED"}',
                escalation_count: 1,
              },
            ],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        )
      }
      if (url.endsWith(`/operator/escalations/${TRANSFER_ID}/retry`)) {
        return new Response(JSON.stringify({ action: 'RETRY_QUEUED' }), { status: 200 })
      }
      if (url.endsWith(`/operator/escalations/${TRANSFER_ID}/close`)) {
        return new Response(JSON.stringify({ action: 'CLOSED', status: 'FAILED' }), { status: 200 })
      }
      return new Response(null, { status: 404 })
    })

    render(<OperatorPage />)

    await user.type(screen.getByLabelText('Operator Bearer Token'), 'valid-operator-token')
    await user.click(screen.getByRole('button', { name: 'بارگذاری صف بررسی' }))

    expect(await screen.findByText(TRANSFER_ID)).toBeInTheDocument()
    expect(screen.getByText('S5_INQUIRY_ESCALATED')).toBeInTheDocument()

    await user.type(screen.getByLabelText(`دلیل اقدام برای ${TRANSFER_ID}`), 'S5 restored')
    await user.click(screen.getByRole('button', { name: 'تلاش دوباره' }))

    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        `/api/v1/operator/escalations/${TRANSFER_ID}/retry`,
        expect.objectContaining({
          method: 'POST',
          headers: expect.objectContaining({ Authorization: 'Bearer valid-operator-token' }),
        })
      )
    })

    await user.click(screen.getByRole('button', { name: 'بستن دستی' }))
    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        `/api/v1/operator/escalations/${TRANSFER_ID}/close`,
        expect.objectContaining({ method: 'POST' })
      )
    })
  })
})
