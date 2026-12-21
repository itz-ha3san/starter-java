import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import TransferHistory from './TransferHistory'

const mock = vi.hoisted(() => ({ get: vi.fn() }))
vi.mock('../api/client', () => ({ api: { GET: mock.get } }))

const transfer = {
  id: '8a4c2b9e-88ad-4b75-9b2e-6ccf0b20d111',
  amount: 125000,
  currency: 'IRR',
  status: 'COMPENSATING',
  is_internal: true,
  created_at: '2026-12-06T10:00:00Z',
  updated_at: '2026-12-06T10:01:00Z',
}

describe('TransferHistory', () => {
  beforeEach(() => mock.get.mockReset())

  it('loads the authenticated history and renders safe status labels', async () => {
    const user = userEvent.setup()
    mock.get.mockResolvedValueOnce({ data: { data: [transfer], next_cursor: null } })
    render(<TransferHistory customerToken="customer-access-token" />)

    await user.click(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' }))

    expect(await screen.findByRole('cell', { name: 'در حال جبران' })).toBeInTheDocument()
    expect(screen.getByRole('cell', { name: /IRR/ })).toHaveTextContent('IRR')
    expect(mock.get).toHaveBeenCalledWith('/transfers', expect.objectContaining({
      headers: { Authorization: 'Bearer customer-access-token' },
      params: expect.objectContaining({ query: expect.objectContaining({ limit: 20 }) }),
    }))
  })

  it('sends status and date filters to the API', async () => {
    const user = userEvent.setup()
    mock.get.mockResolvedValueOnce({ data: { data: [], next_cursor: null } })
    render(<TransferHistory customerToken="customer-access-token" />)

    await user.selectOptions(screen.getByLabelText('وضعیت انتقال'), 'HOLD_FAILED')
    await user.click(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' }))

    await waitFor(() => expect(mock.get).toHaveBeenCalled())
    const query = mock.get.mock.calls[0][1].params.query
    expect(query.status).toEqual(['HOLD_FAILED'])
    expect(query.limit).toBe(20)
  })

  it('loads the next page using the opaque cursor', async () => {
    const user = userEvent.setup()
    mock.get
      .mockResolvedValueOnce({ data: { data: [transfer], next_cursor: 'opaque-next-page' } })
      .mockResolvedValueOnce({ data: { data: [{ ...transfer, id: 'second-transfer' }], next_cursor: null } })
    render(<TransferHistory customerToken="customer-access-token" />)

    await user.click(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' }))
    await user.click(await screen.findByRole('button', { name: 'نمایش موارد بیشتر' }))

    expect(await screen.findByText('second-transfer')).toBeInTheDocument()
    expect(mock.get.mock.calls[1][1].params.query.cursor).toBe('opaque-next-page')
  })

  it('shows Problem Details errors without exposing raw response data', async () => {
    const user = userEvent.setup()
    mock.get.mockResolvedValueOnce({
      data: undefined,
      error: { code: 'UNAUTHORIZED', title: 'Unauthorized', detail: 'Token expired' },
    })
    render(<TransferHistory customerToken="expired-customer-access-token" />)

    await user.click(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('UNAUTHORIZED')
    expect(alert).toHaveTextContent('Unauthorized')
    expect(alert).toHaveTextContent('Token expired')
    expect(screen.queryByText(/stack|sql|secret/i)).not.toBeInTheDocument()
  })

  it('clears the previous customer history when the S1 token changes', async () => {
    const user = userEvent.setup()
    mock.get
      .mockResolvedValueOnce({ data: { data: [transfer], next_cursor: 'old-cursor' } })
      .mockResolvedValueOnce({ data: { data: [{ ...transfer, id: 'new-customer-transfer' }], next_cursor: null } })
    const { rerender } = render(<TransferHistory customerToken="customer-a-token" />)

    await user.click(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' }))
    expect(await screen.findByText(transfer.id)).toBeInTheDocument()

    rerender(<TransferHistory customerToken="customer-b-token" />)
    await waitFor(() => expect(screen.queryByText(transfer.id)).not.toBeInTheDocument())
    expect(screen.queryByRole('button', { name: 'نمایش موارد بیشتر' })).not.toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' }))
    expect(await screen.findByText('new-customer-transfer')).toBeInTheDocument()
    expect(mock.get.mock.calls[1][1].headers.Authorization).toBe('Bearer customer-b-token')
  })

  it('does not render a late history response after the customer token changes', async () => {
    const user = userEvent.setup()
    let resolveOldRequest!: (value: unknown) => void
    mock.get.mockReturnValueOnce(new Promise((resolve) => { resolveOldRequest = resolve }))
    const { rerender } = render(<TransferHistory customerToken="customer-a-token" />)

    await user.click(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' }))
    expect(mock.get).toHaveBeenCalledTimes(1)

    rerender(<TransferHistory customerToken="customer-b-token" />)
    resolveOldRequest({ data: { data: [transfer], next_cursor: null } })

    await waitFor(() => expect(screen.queryByText(transfer.id)).not.toBeInTheDocument())
    expect(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' })).toBeEnabled()
  })

  it('rejects an invalid date interval before calling the API', async () => {
    const user = userEvent.setup()
    render(<TransferHistory customerToken="customer-access-token" />)

    // Pick day 15 as "from" and day 10 as "to" inside the custom Jalali calendar popover.
    await user.click(screen.getByRole('button', { name: 'از تاریخ' }))
    await user.click(screen.getByRole('button', { name: '۱۵' }))

    await user.click(screen.getByRole('button', { name: 'تا تاریخ' }))
    await user.click(screen.getByRole('button', { name: '۱۰' }))

    await user.click(screen.getByRole('button', { name: 'اعمال فیلتر و دریافت تاریخچه' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('بازه زمانی نامعتبر')
    expect(mock.get).not.toHaveBeenCalled()
  })
})
