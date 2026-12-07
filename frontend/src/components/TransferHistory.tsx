import { useState } from 'react'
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
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString()
}

function toApiDate(value: string) {
  return value ? new Date(value).toISOString() : undefined
}

function problemMessage(error: unknown) {
  const problem = error as { code?: string; title?: string; detail?: string }
  return [problem.code, problem.title, problem.detail].filter(Boolean).join(': ') || 'دریافت تاریخچه ناموفق بود.'
}

export default function TransferHistory({ accessToken }: { accessToken: string }) {
  const [filters, setFilters] = useState<HistoryFilters>({ status: '', from: '', to: '' })
  const [appliedFilters, setAppliedFilters] = useState<HistoryFilters | null>(null)
  const [transfers, setTransfers] = useState<Transfer[]>([])
  const [nextCursor, setNextCursor] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [loaded, setLoaded] = useState(false)

  async function loadHistory(nextPage = false) {
    if (!accessToken.trim()) {
      setError('برای مشاهده تاریخچه، ابتدا توکن مشتری S1 را وارد کنید.')
      return
    }

    const selected = nextPage && appliedFilters ? appliedFilters : filters
    if (selected.from && selected.to && new Date(selected.from) >= new Date(selected.to)) {
      setError('بازه زمانی نامعتبر است؛ تاریخ شروع باید قبل از تاریخ پایان باشد.')
      return
    }

    setLoading(true)
    setError('')
    if (!nextPage) {
      setTransfers([])
      setNextCursor(null)
      setAppliedFilters(selected)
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
        headers: { Authorization: `Bearer ${accessToken.trim()}` },
      })

      if (apiError) {
        setError(problemMessage(apiError))
        return
      }

      const page = data as unknown as TransferHistoryPage | undefined
      if (page) {
        setTransfers((current) => nextPage ? [...current, ...page.data] : page.data)
        setNextCursor(page.next_cursor ?? null)
        setLoaded(true)
      }
    } catch {
      setError('ارتباط با سرویس برقرار نشد. دوباره تلاش کنید.')
    } finally {
      setLoading(false)
    }
  }

  return (
    <section aria-labelledby="transfer-history-title" style={{ margin: '28px 0', textAlign: 'left' }}>
      <h2 id="transfer-history-title">تاریخچه انتقال‌ها</h2>
      <p>فقط انتقال‌های متعلق به حساب احراز هویت‌شده نمایش داده می‌شوند.</p>

      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))', gap: 12, margin: '16px 0' }}>
        <label>
          وضعیت
          <select
            aria-label="فیلتر وضعیت"
            value={filters.status}
            onChange={(event) => setFilters({ ...filters, status: event.target.value })}
            style={{ display: 'block', width: '100%', padding: 8 }}
          >
            <option value="">همه وضعیت‌ها</option>
            {STATUS_OPTIONS.map((status) => (
              <option key={status} value={status}>{STATUS_LABELS[status]}</option>
            ))}
          </select>
        </label>
        <label>
          از تاریخ
          <input
            aria-label="از تاریخ"
            type="datetime-local"
            value={filters.from}
            onChange={(event) => setFilters({ ...filters, from: event.target.value })}
            style={{ display: 'block', width: '100%', padding: 8 }}
          />
        </label>
        <label>
          تا تاریخ
          <input
            aria-label="تا تاریخ"
            type="datetime-local"
            value={filters.to}
            onChange={(event) => setFilters({ ...filters, to: event.target.value })}
            style={{ display: 'block', width: '100%', padding: 8 }}
          />
        </label>
      </div>

      <button type="button" onClick={() => loadHistory(false)} disabled={loading} style={{ padding: '8px 16px' }}>
        {loading ? 'در حال دریافت…' : 'اعمال فیلتر و دریافت تاریخچه'}
      </button>

      {error && <p role="alert" style={{ color: '#b42318', marginTop: 12 }}>{error}</p>}
      {loaded && transfers.length === 0 && !error && <p role="status">انتقالی برای این فیلتر پیدا نشد.</p>}

      {transfers.length > 0 && (
        <div style={{ overflowX: 'auto', marginTop: 16 }}>
          <table style={{ width: '100%', borderCollapse: 'collapse', textAlign: 'left' }}>
            <thead>
              <tr>
                <th scope="col">شناسه</th>
                <th scope="col">مبلغ</th>
                <th scope="col">نوع</th>
                <th scope="col">وضعیت</th>
                <th scope="col">زمان ثبت</th>
              </tr>
            </thead>
            <tbody>
              {transfers.map((transfer) => (
                <tr key={transfer.id}>
                  <td style={{ padding: 8, borderTop: '1px solid #ddd' }}><code>{transfer.id}</code></td>
                  <td style={{ padding: 8, borderTop: '1px solid #ddd' }}>{transfer.amount.toLocaleString()} {transfer.currency}</td>
                  <td style={{ padding: 8, borderTop: '1px solid #ddd' }}>{transfer.is_internal ? 'داخلی' : 'خارجی'}</td>
                  <td style={{ padding: 8, borderTop: '1px solid #ddd' }}>{STATUS_LABELS[transfer.status] ?? 'وضعیت نامشخص'}</td>
                  <td style={{ padding: 8, borderTop: '1px solid #ddd' }}>{formatDate(transfer.created_at)}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {nextCursor && (
            <button type="button" onClick={() => loadHistory(true)} disabled={loading} style={{ marginTop: 12, padding: '8px 16px' }}>
              {loading ? 'در حال دریافت…' : 'بیشتر'}
            </button>
          )}
        </div>
      )}
    </section>
  )
}
