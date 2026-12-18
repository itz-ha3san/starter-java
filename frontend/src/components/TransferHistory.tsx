import { useEffect, useRef, useState } from 'react'
import { api } from '../api/client'

type Transfer = {
  id: string
  amount: number
  currency: string
  status: string
  is_internal: boolean
  description?: string | null
  created_at: string
  updated_at: string
}

type TransferHistoryPage = {
  data: Transfer[]
  next_cursor?: string | null
}

type HistoryFilters = {
  status: string
  from: string
  to: string
}

const STATUS_OPTIONS = [
  'PENDING',
  'RISK_CHECKING',
  'RISK_APPROVED',
  'RISK_REJECTED',
  'RISK_MANUAL_REVIEW',
  'HOLDING',
  'HOLD_FAILED',
  'FUNDS_RESERVED',
  'EXECUTING',
  'CLEARING',
  'COMPENSATING',
  'SETTLED',
  'FAILED',
  'REVERSED',
]

const STATUS_LABELS: Record<string, string> = {
  PENDING: 'دریافت‌شده',
  RISK_CHECKING: 'در حال بررسی ریسک',
  RISK_APPROVED: 'تأیید ریسک',
  RISK_REJECTED: 'ردشده در بررسی ریسک',
  RISK_MANUAL_REVIEW: 'نیازمند بررسی انسانی',
  HOLDING: 'در حال رزرو وجه',
  HOLD_FAILED: 'رزرو ناموفق',
  FUNDS_RESERVED: 'وجه رزرو شده',
  EXECUTING: 'در حال اجرا',
  CLEARING: 'در حال تسویه',
  COMPENSATING: 'در حال جبران',
  SETTLED: 'موفق',
  FAILED: 'ناموفق',
  REVERSED: 'برگشت‌خورده',
}

function formatDate(value: string) {
  const date = new Date(value)
  return Number.isNaN(date.getTime())
      ? value
      : date.toLocaleString('fa-IR')
}

function toApiDate(value: string) {
  return value ? new Date(value).toISOString() : undefined
}

function problemMessage(error: unknown) {
  const problem = error as {
    code?: string
    title?: string
    detail?: string
  }

  return [
    problem.code,
    problem.title,
    problem.detail,
  ].filter(Boolean).join(' — ') || 'دریافت تاریخچه ناموفق بود.'
}

export default function TransferHistory({ customerToken }: { customerToken: string }) {
  const [filters, setFilters] = useState<HistoryFilters>({
    status: '',
    from: '',
    to: '',
  })

  const [appliedFilters, setAppliedFilters] = useState<HistoryFilters | null>(null)
  const [transfers, setTransfers] = useState<Transfer[]>([])
  const [nextCursor, setNextCursor] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [loaded, setLoaded] = useState(false)
  const latestRequestId = useRef(0)

  useEffect(() => {
    // Transfer history is tenant-sensitive: never keep the previous customer's
    // rows visible after the S1 bearer changes. Invalidate requests in flight
    // as well so a late response from the prior identity cannot repopulate it.
    latestRequestId.current += 1
    setTransfers([])
    setNextCursor(null)
    setAppliedFilters(null)
    setLoaded(false)
    setError('')
    setLoading(false)

    return () => {
      latestRequestId.current += 1
    }
  }, [customerToken])

  async function loadHistory(nextPage = false) {
    if (!customerToken.trim()) {
      setError('برای مشاهده تاریخچه، توکن معتبر مشتری S1 را وارد کنید.')
      return
    }

    const selected = nextPage && appliedFilters ? appliedFilters : filters

    if (selected.from && selected.to && new Date(selected.from) >= new Date(selected.to)) {
      setError('بازه زمانی نامعتبر است؛ تاریخ شروع باید قبل از تاریخ پایان باشد.')
      return
    }

    const requestId = ++latestRequestId.current
    setLoading(true)
    setError('')

    if (!nextPage) {
      setTransfers([])
      setNextCursor(null)
      setAppliedFilters(selected)
      setLoaded(false)
    }

    try {
      const { data, error: apiError } = await api.GET('/transfers', {
        params: {
          query: {
            status: selected.status ? [selected.status as never] : undefined,
            from: toApiDate(selected.from),
            to: toApiDate(selected.to),
            limit: 20,
            cursor: nextPage ? nextCursor ?? undefined : undefined,
          },
        },
        headers: {
          Authorization: `Bearer ${customerToken.trim()}`,
        },
      })

      if (requestId !== latestRequestId.current) return

      if (apiError) {
        setError(problemMessage(apiError))
        return
      }

      const page = data as unknown as TransferHistoryPage | undefined

      if (page) {
        setTransfers((current) =>
            nextPage ? [...current, ...page.data] : page.data,
        )
        setNextCursor(page.next_cursor ?? null)
        setLoaded(true)
      }
    } catch {
      if (requestId === latestRequestId.current) {
        setError('ارتباط با سرویس برقرار نشد. دوباره تلاش کنید.')
      }
    } finally {
      if (requestId === latestRequestId.current) {
        setLoading(false)
      }
    }
  }

  function updateFilter<K extends keyof HistoryFilters>(
      key: K,
      value: HistoryFilters[K],
  ) {
    setFilters((current) => ({ ...current, [key]: value }))
  }

  return (
      <section className="panel history-panel" aria-labelledby="transfer-history-title">
        <div className="section-heading">
          <div>
            <p className="eyebrow">TRANSACTION RECORDS</p>
            <h2 id="transfer-history-title">تاریخچه انتقال‌ها</h2>
            <p className="section-description">
              مشاهده انتقال‌های متعلق به مشتری احراز هویت‌شده در S1
            </p>
          </div>
          <span className="step-badge">03</span>
        </div>

        {!customerToken.trim() && (
            <div className="notice notice-info">
              برای دریافت تاریخچه، توکن معتبر مشتری S1 لازم است. هویت مالک توسط خود S1 اعتبارسنجی می‌شود.
            </div>
        )}

        <div className="filter-grid">
          <label className="field">
            <span>وضعیت انتقال</span>
            <select
                value={filters.status}
                onChange={(event) => updateFilter('status', event.target.value)}
            >
              <option value="">همه وضعیت‌ها</option>
              {STATUS_OPTIONS.map((status) => (
                  <option key={status} value={status}>
                    {STATUS_LABELS[status]}
                  </option>
              ))}
            </select>
          </label>

          <label className="field">
            <span>از تاریخ</span>
            <input
                type="datetime-local"
                value={filters.from}
                onChange={(event) => updateFilter('from', event.target.value)}
            />
          </label>

          <label className="field">
            <span>تا تاریخ</span>
            <input
                type="datetime-local"
                value={filters.to}
                onChange={(event) => updateFilter('to', event.target.value)}
            />
          </label>
        </div>

        <div className="history-actions">
          <button
              type="button"
              className="button button-primary"
              onClick={() => loadHistory(false)}
              disabled={loading || !customerToken.trim()}
          >
            {loading ? 'در حال دریافت...' : 'اعمال فیلتر و دریافت تاریخچه'}
          </button>

          {loaded && (
              <span className="result-count">
            {transfers.length.toLocaleString('fa-IR')} انتقال
          </span>
          )}
        </div>

        {error && (
            <div className="notice notice-error" role="alert">
              {error}
            </div>
        )}

        {loaded && transfers.length === 0 && !error && (
            <div className="empty-state">
              <span className="empty-icon">⌕</span>
              <strong>انتقالی پیدا نشد</strong>
              <p>برای فیلتر انتخاب‌شده سابقه‌ای وجود ندارد.</p>
            </div>
        )}

        {transfers.length > 0 && (
            <div className="table-wrapper">
              <table className="transfer-table">
                <thead>
                <tr>
                  <th>شناسه انتقال</th>
                  <th>مبلغ</th>
                  <th>نوع</th>
                  <th>وضعیت</th>
                  <th>زمان ثبت</th>
                </tr>
                </thead>
                <tbody>
                {transfers.map((transfer) => (
                    <tr key={transfer.id}>
                      <td>
                        <code className="table-uuid">{transfer.id}</code>
                      </td>
                      <td>
                        {transfer.amount.toLocaleString('fa-IR')} {transfer.currency}
                      </td>
                      <td>{transfer.is_internal ? 'داخلی' : 'خارجی'}</td>
                      <td>
                    <span className="table-status">
                      {STATUS_LABELS[transfer.status] ?? 'نامشخص'}
                    </span>
                      </td>
                      <td>{formatDate(transfer.created_at)}</td>
                    </tr>
                ))}
                </tbody>
              </table>

              {nextCursor && (
                  <button
                      type="button"
                      className="button button-secondary load-more-button"
                      onClick={() => loadHistory(true)}
                      disabled={loading}
                  >
                    {loading ? 'در حال دریافت...' : 'نمایش موارد بیشتر'}
                  </button>
              )}
            </div>
        )}
      </section>
  )
}