import { useEffect, useRef, useState } from 'react'
import { api } from '../api/client'
import CopyButton from '../components/CopyButton'
import { IconAlert, IconRefresh } from '../components/Icons'
import JalaliDatePicker from '../components/JalaliDatePicker'
import StatusBadge from '../components/StatusBadge'
import {
  DEMO_TRANSFERS,
  formatDateTimeFa,
  formatMoney,
  formatProblemDetails,
  getStatusLabel,
  STATUS_FILTER_CHIPS,
  STATUS_OPTIONS,
  type CurrencyUnit,
  type Transfer,
} from '../lib/transfers'

type TransferHistoryPage = {
  data: Transfer[]
  next_cursor?: string | null
}

type HistoryFilters = {
  status: string
  statuses: string[]
  from: string
  to: string
}

type TransferHistoryProps = {
  customerToken: string
  currencyUnit?: CurrencyUnit
  demoMode?: boolean
  onToggleDemo?: (enabled: boolean) => void
  onOpenTransfer?: (transferId: string) => void
  onOpenSession?: () => void
}

function toApiDate(value: string) {
  return value ? new Date(value).toISOString() : undefined
}

export default function TransferHistory({
  customerToken,
  currencyUnit = 'IRR',
  demoMode = false,
  onToggleDemo,
  onOpenTransfer,
  onOpenSession,
}: TransferHistoryProps) {
  const [activeChip, setActiveChip] = useState('all')
  const [filters, setFilters] = useState<HistoryFilters>({
    status: '',
    statuses: [],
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

  const hasToken = Boolean(customerToken.trim())
  const hasActiveFilters = Boolean(filters.status || filters.statuses.length > 0 || filters.from || filters.to)

  const demoRows = demoMode
    ? DEMO_TRANSFERS.filter((row) => {
        if (filters.status && row.status !== filters.status) return false
        if (filters.statuses.length > 0 && !filters.statuses.includes(row.status)) return false
        if (filters.from && new Date(row.created_at) < new Date(filters.from)) return false
        if (filters.to && new Date(row.created_at) > new Date(filters.to)) return false
        return true
      })
    : []

  const visibleRows = demoMode ? demoRows : transfers
  const isShowingLoaded = demoMode || loaded

  useEffect(() => {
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

  async function loadHistory(nextPage = false, override?: HistoryFilters) {
    if (!customerToken.trim()) {
      setError('برای مشاهده تاریخچه، توکن معتبر مشتری S1 را وارد کنید.')
      return
    }

    const selected = override ?? (nextPage && appliedFilters ? appliedFilters : filters)

    if (selected.from && selected.to && new Date(selected.from) >= new Date(selected.to)) {
      setError('بازه زمانی نامعتبر است: تاریخ شروع باید قبل از تاریخ پایان باشد.')
      return
    }

    const queryStatus = selected.status
      ? [selected.status]
      : selected.statuses.length > 0
        ? selected.statuses
        : undefined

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
            status: queryStatus as never,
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
        setError(formatProblemDetails(apiError, 'دریافت تاریخچه ناموفق بود.'))
        return
      }

      const page = data as unknown as TransferHistoryPage | undefined
      if (page) {
        setTransfers((current) => (nextPage ? [...current, ...page.data] : page.data))
        setNextCursor(page.next_cursor ?? null)
        setLoaded(true)
      }
    } catch {
      if (requestId === latestRequestId.current) {
        setError('ارتباط با سرویس برقرار نشد. وضعیت سرور را بررسی کنید و دوباره تلاش کنید.')
      }
    } finally {
      if (requestId === latestRequestId.current) {
        setLoading(false)
      }
    }
  }

  function selectChip(chipId: string, statuses: string[]) {
    setActiveChip(chipId)
    const next: HistoryFilters = { ...filters, status: '', statuses }
    setFilters(next)
    if (hasToken && loaded) {
      void loadHistory(false, next)
    }
  }

  function resetFilters() {
    setActiveChip('all')
    setFilters({ status: '', statuses: [], from: '', to: '' })
    setError('')
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '20px' }}>
      <header className="page-header">
        <div>
          <h1>دفتر تاریخچه انتقال‌ها</h1>
          <p>انتقال‌های متعلق به مشتری احرازهویت‌شده در S1 با صفحه‌بندی cursor و فیلتر دقیق وضعیت و زمان.</p>
        </div>
        {loaded && (
          <span className="status-badge tone-neutral">
            {transfers.length.toLocaleString('fa-IR')} انتقال
          </span>
        )}
      </header>

      <section className="history-toolbar" aria-label="فیلترهای تاریخچه">
        <div className="history-toolbar-top">
          <div className="chip-bar" role="group" aria-label="فیلتر سریع وضعیت">
            {STATUS_FILTER_CHIPS.map((chip) => (
              <button
                key={chip.id}
                type="button"
                className="filter-chip"
                aria-pressed={activeChip === chip.id && !filters.status}
                onClick={() => selectChip(chip.id, chip.statuses)}
              >
                {chip.label}
              </button>
            ))}
          </div>
          {loaded && (
            <span className="status-badge tone-neutral">
              {transfers.length.toLocaleString('fa-IR')} انتقال
            </span>
          )}
        </div>

        <div className="history-toolbar-filters">
          <div className="history-filters">
            <div className="field">
              <label htmlFor="h-status">وضعیت انتقال</label>
              <select
                id="h-status"
                className="select"
                value={filters.status}
                onChange={(event) => {
                  const val = event.target.value
                  setActiveChip(val ? '' : 'all')
                  setFilters((current) => ({ ...current, status: val, statuses: [] }))
                }}
              >
                <option value="">همه وضعیت‌ها</option>
                {STATUS_OPTIONS.map((status) => (
                  <option key={status} value={status}>
                    {getStatusLabel(status)}
                  </option>
                ))}
              </select>
            </div>

            <JalaliDatePicker
              label="از تاریخ"
              value={filters.from}
              onChange={(val) => setFilters((current) => ({ ...current, from: val }))}
              placeholder="از تاریخ (شمسی)"
            />

            <JalaliDatePicker
              label="تا تاریخ"
              value={filters.to}
              onChange={(val) => setFilters((current) => ({ ...current, to: val }))}
              placeholder="تا تاریخ (شمسی)"
              endOfDay
            />

            <div className="filter-actions">
              <button
                type="button"
                className="btn btn-primary"
                onClick={() => loadHistory(false)}
                disabled={loading || !hasToken}
              >
                {loading ? 'در حال دریافت...' : 'اعمال فیلتر و دریافت تاریخچه'}
              </button>
              {hasActiveFilters && (
                <button
                  type="button"
                  className="btn btn-secondary"
                  onClick={resetFilters}
                  disabled={loading}
                  aria-label="پاک کردن فیلترها"
                  title="پاک کردن فیلترها"
                >
                  <IconRefresh size={15} />
                </button>
              )}
            </div>
          </div>
        </div>
      </section>

      {demoMode && (
        <div className="demo-banner" role="status">
          <span>حالت پیش‌نمایش فعال است: داده‌های نمایش‌داده‌شده نمونه محلی هستند و از سرور دریافت نشده‌اند.</span>
          {onToggleDemo && (
            <button type="button" className="btn btn-secondary btn-compact" onClick={() => onToggleDemo(false)}>
              خروج از حالت دمو
            </button>
          )}
        </div>
      )}

      {error && (
        <div className="alert alert-danger" role="alert">
          <IconAlert size={18} />
          <p>{error}</p>
        </div>
      )}

      {!hasToken && !demoMode && !error && (
        <div className="empty-state">
          <strong>توکن مشتری S1 وارد نشده است</strong>
          <p>برای دریافت تاریخچه واقعی توکن را وارد کنید، یا برای دیدن نمای پرشده وارد حالت دمو شوید.</p>
          <div style={{ display: 'flex', gap: '8px', flexWrap: 'wrap', marginTop: '8px' }}>
            {onOpenSession && (
              <button type="button" className="btn btn-primary" onClick={onOpenSession}>
                رفتن به نشست S1
              </button>
            )}
            {onToggleDemo && (
              <button type="button" className="btn btn-secondary" onClick={() => onToggleDemo(true)}>
                مشاهده با داده نمونه
              </button>
            )}
          </div>
        </div>
      )}

      {hasToken && !isShowingLoaded && !loading && !error && (
        <div className="empty-state">
          <strong>آماده دریافت تاریخچه</strong>
          <p>فیلتر دلخواه را انتخاب کنید و دکمه «اعمال فیلتر و دریافت تاریخچه» را بزنید.</p>
        </div>
      )}

      {loading && visibleRows.length === 0 && (
        <div className="ledger-list" role="status" aria-label="در حال دریافت فهرست انتقال‌ها">
          <div className="ledger-scroll">
            <table className="ledger-table">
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
                {[1, 2, 3].map((row) => (
                  <tr key={row}>
                    <td><div className="skeleton-line" style={{ width: '210px' }} /></td>
                    <td><div className="skeleton-line" style={{ width: '100px' }} /></td>
                    <td><div className="skeleton-line" style={{ width: '56px' }} /></td>
                    <td><div className="skeleton-line" style={{ width: '92px' }} /></td>
                    <td><div className="skeleton-line" style={{ width: '120px' }} /></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {isShowingLoaded && visibleRows.length === 0 && !error && (
        <div className="empty-state">
          <strong>انتقالی با این فیلتر پیدا نشد</strong>
          <p>بازه زمانی یا وضعیت انتخاب‌شده را تغییر دهید.</p>
        </div>
      )}

      {visibleRows.length > 0 && (
        <div className="ledger-list">
          <div className="ledger-scroll">
            <table className="ledger-table">
              <thead>
                <tr>
                  <th>شناسه انتقال</th>
                  <th>مبلغ</th>
                  <th>نوع</th>
                  <th>وضعیت</th>
                  <th>زمان ثبت</th>
                  {onOpenTransfer && <th>عملیات</th>}
                </tr>
              </thead>
              <tbody>
                {visibleRows.map((transfer) => {
                  const formatted = formatMoney(transfer.amount, currencyUnit)
                  return (
                    <tr key={transfer.id}>
                      <td>
                        <span className="uuid-cell">
                          {onOpenTransfer ? (
                            <button
                              type="button"
                              className="uuid-link"
                              onClick={() => onOpenTransfer(transfer.id)}
                            >
                              {transfer.id}
                            </button>
                          ) : (
                            <code className="mono">{transfer.id}</code>
                          )}
                          {!onOpenTransfer && (
                            <CopyButton value={transfer.id} label={`کپی شناسه ${transfer.id}`} />
                          )}
                        </span>
                      </td>
                      <td style={{ fontWeight: 700 }}>
                        {formatted.value}{' '}
                        <span style={{ color: 'var(--muted)', fontSize: '0.78rem', fontWeight: 500 }}>
                          {currencyUnit === 'IRR' ? transfer.currency : formatted.label}
                        </span>
                      </td>
                      <td>{transfer.is_internal ? 'داخلی' : 'خارجی'}</td>
                      <td>
                        <StatusBadge status={transfer.status} />
                      </td>
                      <td>{formatDateTimeFa(transfer.created_at)}</td>
                      {onOpenTransfer && (
                        <td>
                          <span className="btn-group">
                            <button type="button" onClick={() => onOpenTransfer(transfer.id)}>
                              رسید
                            </button>
                            <CopyButton value={transfer.id} label="کپی" showText />
                          </span>
                        </td>
                      )}
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>

          {!demoMode && nextCursor && (
            <div className="load-more-bar">
              <button
                type="button"
                className="btn btn-secondary"
                onClick={() => loadHistory(true)}
                disabled={loading}
              >
                {loading ? 'در حال دریافت...' : 'نمایش موارد بیشتر'}
              </button>
            </div>
          )}
        </div>
      )}
    </div>
  )
}
