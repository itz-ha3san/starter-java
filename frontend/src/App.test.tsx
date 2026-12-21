import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import App from './App'

const mock = vi.hoisted(() => ({ post: vi.fn(), get: vi.fn() }))
vi.mock('./api/client', () => ({ api: { POST: mock.post, GET: mock.get } }))

beforeEach(() => {
  window.sessionStorage.clear()
  window.localStorage.clear()
  window.location.hash = '#/new'
  window.scrollTo = vi.fn()
  vi.stubGlobal(
    'fetch',
    vi.fn().mockResolvedValue({ ok: true, status: 200 }),
  )
  mock.post.mockReset()
  mock.get.mockReset()
})

async function advanceToReviewStep(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByRole('button', { name: 'ادامه به مبلغ' }))
  await user.click(screen.getByRole('button', { name: 'بازبینی نهایی' }))
}

describe('Transfer Console — 5-page wizard & idempotency safety', () => {
  it('creates a transfer through the 3-step wizard with a form-scoped UUID idempotency key', async () => {
    const user = userEvent.setup()
    const transfer = {
      id: '1f28e913-df36-4102-af49-f76d6141b707',
      amount: 2500000,
      currency: 'IRR',
      status: 'RISK_CHECKING',
      is_internal: true,
      created_at: '2026-11-08T12:00:00Z',
      updated_at: '2026-11-08T12:00:00Z',
    }
    mock.post.mockResolvedValueOnce({ data: transfer, error: undefined })
    render(<App />)

    await advanceToReviewStep(user)
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 's1-test-access-token')
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))

    expect(await screen.findByText('انتقال با موفقیت ثبت شد. وضعیت فعلی: در حال بررسی ریسک.')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(mock.post).toHaveBeenCalledTimes(1)
    const [path, options] = mock.post.mock.calls[0]
    expect(path).toBe('/transfers')
    expect(options.body).toEqual({
      source_account_number: '001200456789',
      source_sheba: 'IR120990000000000000000001',
      dest_account_number: '001200987654',
      destination_sheba: 'IR330990000000000000000002',
      amount: 2500000,
      currency: 'IRR',
    })
    expect(options.params.header['Idempotency-Key']).toMatch(
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
    )
    expect(options.params.header['X-Correlation-ID']).toMatch(
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
    )
    expect(options.headers.Authorization).toBe('Bearer s1-test-access-token')

    await user.click(screen.getByRole('button', { name: 'مشاهده رسید' }))
    expect(await screen.findByText('1f28e913-df36-4102-af49-f76d6141b707')).toBeInTheDocument()
    expect(screen.getByLabelText('خط‌زمان پردازش انتقال')).toBeInTheDocument()
  })

  it.each([500, 502, 503, 504])('retries HTTP %i with the exact same key, correlation ID and request body', async (status) => {
    const user = userEvent.setup()
    const transfer = {
      id: '1f28e913-df36-4102-af49-f76d6141b707',
      amount: 2500000,
      currency: 'IRR',
      status: 'RISK_MANUAL_REVIEW',
      is_internal: true,
      created_at: '2026-11-08T12:00:00Z',
      updated_at: '2026-11-08T12:00:00Z',
    }
    mock.post
      .mockResolvedValueOnce({
        data: undefined,
        error: { status, code: 'UPSTREAM_TIMEOUT', title: 'Upstream timeout', detail: 'deadline exceeded' },
      })
      .mockResolvedValueOnce({ data: transfer, error: undefined })
    render(<App />)

    await advanceToReviewStep(user)
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 's1-test-access-token')
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))

    expect(await screen.findByText(/نتیجه درخواست مشخص نیست/)).toBeInTheDocument()
    const retry = screen.getByRole('button', { name: 'تلاش مجدد با همان درخواست' })
    expect(retry).toBeEnabled()
    await user.click(retry)

    await screen.findByText('انتقال با موفقیت ثبت شد. وضعیت فعلی: نیازمند بررسی انسانی.')
    expect(mock.post).toHaveBeenCalledTimes(2)
    const first = mock.post.mock.calls[0][1]
    const second = mock.post.mock.calls[1][1]
    expect(second.params.header['Idempotency-Key']).toBe(first.params.header['Idempotency-Key'])
    expect(second.params.header['X-Correlation-ID']).toBe(first.params.header['X-Correlation-ID'])
    expect(second.body).toEqual(first.body)
  })

  it('allows a fresh S1 token after an ambiguous outcome without changing the original idempotency key', async () => {
    const user = userEvent.setup()
    const transfer = {
      id: '1f28e913-df36-4102-af49-f76d6141b707',
      amount: 2500000,
      currency: 'IRR',
      status: 'RISK_MANUAL_REVIEW',
      is_internal: true,
      created_at: '2026-11-08T12:00:00Z',
      updated_at: '2026-11-08T12:00:00Z',
    }
    mock.post
      .mockResolvedValueOnce({
        data: undefined,
        error: { status: 503, code: 'SERVICE_UNAVAILABLE', title: 'Unavailable', detail: 'temporary failure' },
      })
      .mockResolvedValueOnce({
        data: undefined,
        error: { status: 401, code: 'UNAUTHORIZED', title: 'Authentication required', detail: 'access token expired' },
      })
      .mockResolvedValueOnce({ data: transfer, error: undefined })
    render(<App />)

    await advanceToReviewStep(user)
    const tokenInput = screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید')
    await user.type(tokenInput, 'expired-s1-access-token')
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))
    expect(await screen.findByText(/نتیجه درخواست مشخص نیست/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'شروع انتقال جدید' })).not.toBeInTheDocument()

    const first = mock.post.mock.calls[0][1]
    const retry = screen.getByRole('button', { name: 'تلاش مجدد با همان درخواست' })
    expect(tokenInput).toBeEnabled()
    await user.click(retry)

    expect(await screen.findByRole('alert')).toHaveTextContent('توکن مشتری S1 منقضی یا نامعتبر شده است')
    expect(tokenInput).toBeEnabled()
    const second = mock.post.mock.calls[1][1]
    expect(second.params.header['Idempotency-Key']).toBe(first.params.header['Idempotency-Key'])
    expect(second.params.header['X-Correlation-ID']).toBe(first.params.header['X-Correlation-ID'])
    expect(second.body).toEqual(first.body)

    await user.clear(tokenInput)
    await user.type(tokenInput, 'refreshed-s1-access-token')
    await user.click(screen.getByRole('button', { name: 'تلاش مجدد با همان درخواست' }))
    expect(await screen.findByText('انتقال با موفقیت ثبت شد. وضعیت فعلی: نیازمند بررسی انسانی.')).toBeInTheDocument()

    expect(mock.post).toHaveBeenCalledTimes(3)
    const third = mock.post.mock.calls[2][1]
    expect(third.params.header['Idempotency-Key']).toBe(first.params.header['Idempotency-Key'])
    expect(third.params.header['X-Correlation-ID']).toBe(first.params.header['X-Correlation-ID'])
    expect(third.body).toEqual(first.body)
    expect(third.headers.Authorization).toBe('Bearer refreshed-s1-access-token')
  })

  it('restores an ambiguous transfer after a page reload without persisting the S1 token', async () => {
    const user = userEvent.setup()
    const transfer = {
      id: '1f28e913-df36-4102-af49-f76d6141b707',
      amount: 2500000,
      currency: 'IRR',
      status: 'RISK_MANUAL_REVIEW',
      is_internal: true,
      created_at: '2026-11-08T12:00:00Z',
      updated_at: '2026-11-08T12:00:00Z',
    }
    mock.post.mockResolvedValueOnce({
      data: undefined,
      error: { status: 503, code: 'SERVICE_UNAVAILABLE', title: 'Unavailable', detail: 'temporary failure' },
    })
    const firstRender = render(<App />)

    await advanceToReviewStep(user)
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 's1-secret-access-token')
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))
    expect(await screen.findByText(/نتیجه درخواست مشخص نیست/)).toBeInTheDocument()

    const first = mock.post.mock.calls[0][1]
    const stored = window.sessionStorage.getItem('s3.pending-transfer.v1')
    expect(stored).not.toBeNull()
    expect(stored).not.toContain('s1-secret-access-token')
    const parsed = JSON.parse(stored as string)
    expect(parsed.submission.idempotencyKey).toBe(first.params.header['Idempotency-Key'])
    expect(parsed.submission.correlationId).toBe(first.params.header['X-Correlation-ID'])
    expect(parsed.submission.body).toEqual(first.body)

    firstRender.unmount()
    mock.post.mockResolvedValueOnce({ data: transfer, error: undefined })
    render(<App />)

    expect(await screen.findByText(/نتیجه درخواست مشخص نیست/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'تلاش مجدد با همان درخواست' })).toBeEnabled()
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 'refreshed-s1-access-token')
    await user.click(screen.getByRole('button', { name: 'تلاش مجدد با همان درخواست' }))

    expect(await screen.findByText('انتقال با موفقیت ثبت شد. وضعیت فعلی: نیازمند بررسی انسانی.')).toBeInTheDocument()
    expect(mock.post).toHaveBeenCalledTimes(2)
    const second = mock.post.mock.calls[1][1]
    expect(second.params.header['Idempotency-Key']).toBe(first.params.header['Idempotency-Key'])
    expect(second.params.header['X-Correlation-ID']).toBe(first.params.header['X-Correlation-ID'])
    expect(second.body).toEqual(first.body)
    expect(second.headers.Authorization).toBe('Bearer refreshed-s1-access-token')
    expect(window.sessionStorage.getItem('s3.pending-transfer.v1')).toBeNull()
  })

  it('keeps an ambiguous transfer locked after an idempotency conflict', async () => {
    const user = userEvent.setup()
    mock.post
      .mockResolvedValueOnce({
        data: undefined,
        error: { status: 503, code: 'SERVICE_UNAVAILABLE', title: 'Unavailable', detail: 'temporary failure' },
      })
      .mockResolvedValueOnce({
        data: undefined,
        error: { status: 409, code: 'IDEMPOTENCY_KEY_REUSED', title: 'Conflict', detail: 'key is bound to another owner or payload' },
      })
    render(<App />)

    await advanceToReviewStep(user)
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 's1-customer-token')
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))
    expect(await screen.findByText(/نتیجه درخواست مشخص نیست/)).toBeInTheDocument()

    const first = mock.post.mock.calls[0][1]
    expect(screen.queryByRole('button', { name: 'شروع انتقال جدید' })).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'تلاش مجدد با همان درخواست' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('IDEMPOTENCY_KEY_REUSED')
    expect(screen.getByRole('button', { name: 'تلاش مجدد با همان درخواست' })).toBeEnabled()
    expect(screen.queryByRole('button', { name: 'شروع انتقال جدید' })).not.toBeInTheDocument()

    const retry = mock.post.mock.calls[1][1]
    expect(retry.params.header['Idempotency-Key']).toBe(first.params.header['Idempotency-Key'])
    expect(retry.params.header['X-Correlation-ID']).toBe(first.params.header['X-Correlation-ID'])
    expect(retry.body).toEqual(first.body)
  })

  it('only unlocks an ambiguous create after lookup confirms its idempotency key', async () => {
    const user = userEvent.setup()
    const transfer = {
      id: '1f28e913-df36-4102-af49-f76d6141b707',
      idempotency_key: 'different-idempotency-key',
      amount: 2500000,
      currency: 'IRR',
      status: 'RISK_MANUAL_REVIEW',
      is_internal: true,
      created_at: '2026-11-08T12:00:00Z',
      updated_at: '2026-11-08T12:00:00Z',
    }
    mock.post.mockResolvedValueOnce({
      data: undefined,
      error: { status: 503, code: 'SERVICE_UNAVAILABLE', title: 'Unavailable', detail: 'temporary failure' },
    })
    mock.get.mockResolvedValueOnce({ data: transfer, error: undefined })
    render(<App />)

    await advanceToReviewStep(user)
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 's1-customer-token')
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))
    expect(await screen.findByText(/نتیجه درخواست مشخص نیست/)).toBeInTheDocument()
    const first = mock.post.mock.calls[0][1]

    await user.click(screen.getByRole('link', { name: 'پیگیری و رسید' }))
    await user.type(screen.getByPlaceholderText('شناسه انتقال را وارد کنید'), transfer.id)
    await user.click(screen.getByRole('button', { name: 'جست‌وجو' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('با درخواست نامشخص فعلی مطابقت ندارد')
    expect(window.sessionStorage.getItem('s3.pending-transfer.v1')).not.toBeNull()

    mock.get.mockResolvedValueOnce({
      data: { ...transfer, idempotency_key: first.params.header['Idempotency-Key'] },
      error: undefined,
    })
    await user.click(screen.getByRole('button', { name: 'جست‌وجو' }))

    expect(await screen.findByText('آخرین وضعیت انتقال: نیازمند بررسی انسانی.')).toBeInTheDocument()
    expect(window.sessionStorage.getItem('s3.pending-transfer.v1')).toBeNull()
  })

  it('creates a fresh idempotency key only after starting a new transfer', async () => {
    const user = userEvent.setup()
    const transfer = {
      id: '1f28e913-df36-4102-af49-f76d6141b707',
      amount: 2500000,
      currency: 'IRR',
      status: 'RISK_CHECKING',
      is_internal: true,
      created_at: '2026-11-08T12:00:00Z',
      updated_at: '2026-11-08T12:00:00Z',
    }
    mock.post.mockResolvedValue({ data: transfer, error: undefined })
    render(<App />)

    await advanceToReviewStep(user)
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 's1-test-access-token')
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))
    await screen.findByText('انتقال با موفقیت ثبت شد. وضعیت فعلی: در حال بررسی ریسک.')
    const firstKey = mock.post.mock.calls[0][1].params.header['Idempotency-Key']

    await user.click(screen.getByRole('button', { name: 'شروع انتقال جدید' }))
    await advanceToReviewStep(user)
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))
    await waitFor(() => expect(mock.post).toHaveBeenCalledTimes(2))

    const nextKey = mock.post.mock.calls[1][1].params.header['Idempotency-Key']
    expect(nextKey).not.toBe(firstKey)
  })

  it('disables submit while the first request is unresolved', async () => {
    const user = userEvent.setup()
    let resolveRequest!: (value: unknown) => void
    mock.post.mockReturnValueOnce(new Promise((resolve) => { resolveRequest = resolve }))
    render(<App />)

    await advanceToReviewStep(user)
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 's1-test-access-token')
    const submit = screen.getByRole('button', { name: 'ایجاد انتقال' })
    await user.click(submit)
    expect(submit).toBeDisabled()
    expect(mock.post).toHaveBeenCalledTimes(1)

    resolveRequest({
      data: {
        id: '1f28e913-df36-4102-af49-f76d6141b707',
        amount: 2500000,
        currency: 'IRR',
        status: 'RISK_CHECKING',
        is_internal: true,
        created_at: '2026-11-08T12:00:00Z',
        updated_at: '2026-11-08T12:00:00Z',
      },
      error: undefined,
    })
    await screen.findByText('انتقال با موفقیت ثبت شد. وضعیت فعلی: در حال بررسی ریسک.')
  })

  it('shows a definitive validation problem without a success message', async () => {
    const user = userEvent.setup()
    mock.post.mockResolvedValueOnce({
      data: undefined,
      error: {
        type: 'https://errors.labbank.example/problem/validation_error',
        title: 'Input validation failed',
        status: 400,
        code: 'VALIDATION_ERROR',
        detail: 'Amount must be greater than zero',
        correlation_id: '67ec2289-c3b7-4dc0-a911-c67d66c351f3',
        instance: '/api/v1/transfers',
      },
    })
    render(<App />)

    await advanceToReviewStep(user)
    await user.type(screen.getByPlaceholderText('توکن معتبر مشتری را وارد کنید'), 's1-test-access-token')
    await user.click(screen.getByRole('button', { name: 'ایجاد انتقال' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('VALIDATION_ERROR')
    expect(alert).toHaveTextContent('Input validation failed')
    expect(alert).toHaveTextContent('Amount must be greater than zero')
    expect(screen.queryByText(/Transfer created/)).not.toBeInTheDocument()
  })
})
