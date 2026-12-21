import { useEffect, useState, type FormEvent } from 'react'
import CopyButton from '../components/CopyButton'
import { IconAlert, IconCheck, IconRefresh, IconTrack } from '../components/Icons'
import SagaTimeline from '../components/SagaTimeline'
import StatusBadge from '../components/StatusBadge'
import {
  formatDateTimeFa,
  formatMoney,
  formatShebaGrouped,
  getStatusLabel,
  type CurrencyUnit,
  type Transfer,
} from '../lib/transfers'

type TrackPageProps = {
  routeTransferId?: string
  queryId: string
  setQueryId: (value: string) => void
  transfer: Transfer | null
  currencyUnit: CurrencyUnit
  demoMode?: boolean
  onToggleDemo?: (enabled: boolean) => void
  loading: boolean
  error: string
  message: string
  hasToken: boolean
  onLookup: (targetId?: string) => void
  onOpenSession: () => void
}

export default function TrackPage({
  routeTransferId,
  queryId,
  setQueryId,
  transfer,
  currencyUnit,
  demoMode = false,
  onToggleDemo,
  loading,
  error,
  message,
  hasToken,
  onLookup,
  onOpenSession,
}: TrackPageProps) {
  const [autoLookedUp, setAutoLookedUp] = useState('')

  useEffect(() => {
    if (!routeTransferId) return
    setQueryId(routeTransferId)
    if (hasToken && routeTransferId !== autoLookedUp && transfer?.id !== routeTransferId) {
      setAutoLookedUp(routeTransferId)
      onLookup(routeTransferId)
    }
  }, [routeTransferId, hasToken, autoLookedUp, transfer?.id, setQueryId, onLookup])

  function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    onLookup()
  }

  const primary = transfer ? formatMoney(transfer.amount, currencyUnit) : null
  const secondary = transfer ? formatMoney(transfer.amount, currencyUnit === 'IRR' ? 'IRT' : 'IRR') : null

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '22px' }}>
      <header className="page-header">
        <div>
          <h1>پیگیری و رسید انتقال</h1>
          <p>شناسه UUID را وارد کنید تا رسید کامل و وضعیت واقعی مراحل Saga نمایش داده شود.</p>
        </div>
      </header>

      <section className="panel">
        <form className="panel-body" onSubmit={handleSubmit}>
          <div className="field">
            <label htmlFor="track-uuid">شناسه انتقال (UUID)</label>
            <div className="lookup-inline">
              <input
                id="track-uuid"
                className="input input-ltr"
                value={queryId}
                onChange={(event) => setQueryId(event.target.value)}
                placeholder="شناسه انتقال را وارد کنید"
              />
              <button type="submit" className="btn btn-primary" disabled={loading}>
                <IconTrack size={16} />
                <span>{loading ? 'در حال بررسی...' : 'جست‌وجو'}</span>
              </button>
            </div>
          </div>
        </form>
      </section>

      {error && (
        <div className="alert alert-danger" role="alert">
          <IconAlert size={18} />
          <p>{error}</p>
        </div>
      )}

      {message && !error && (
        <div className="alert alert-success" role="status">
          <IconCheck size={18} />
          <p>{message}</p>
        </div>
      )}

      {demoMode && (
        <div className="demo-banner" role="status">
          <span>حالت پیش‌نمایش فعال است: این رسید و خط‌زمان با داده نمونه محلی نمایش داده می‌شوند.</span>
          {onToggleDemo && (
            <button type="button" className="btn btn-secondary btn-compact" onClick={() => onToggleDemo(false)}>
              خروج از حالت دمو
            </button>
          )}
        </div>
      )}

      {!hasToken && !demoMode && !transfer && (
        <div className="empty-state">
          <strong>برای استعلام انتقال، توکن S1 لازم است</strong>
          <p>مالکیت هر انتقال قبل از نمایش وضعیت توسط سرویس S1 تأیید می‌شود.</p>
          <div style={{ display: 'flex', gap: '8px', flexWrap: 'wrap', marginTop: '8px' }}>
            <button type="button" className="btn btn-secondary" onClick={onOpenSession}>
              وارد کردن توکن
            </button>
            {onToggleDemo && (
              <button type="button" className="btn btn-primary" onClick={() => onToggleDemo(true)}>
                نمایش رسید نمونه
              </button>
            )}
          </div>
        </div>
      )}

      {transfer ? (
        <div className="track-layout">
          <section className="panel" aria-labelledby="receipt-heading">
            <div className="panel-head">
              <div>
                <h2 id="receipt-heading">رسید رسمی انتقال</h2>
                <p>داده‌های دریافتی مستقیم از سرویس پرداخت S3</p>
              </div>
              <div style={{ display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' }}>
                <StatusBadge status={transfer.status} />
                <button
                  type="button"
                  className="btn btn-secondary btn-compact"
                  disabled={loading}
                  onClick={() => onLookup(transfer.id)}
                >
                  <IconRefresh size={14} />
                  <span>بروزرسانی</span>
                </button>
              </div>
            </div>

            <div className="panel-body">
              <div className="receipt-hero" style={{ marginBottom: '20px' }}>
                <span>مبلغ انتقال</span>
                <strong>
                  {primary?.value} {primary?.label}
                </strong>
                <small>
                  {secondary?.value} {secondary?.label} · ارز API: {transfer.currency}
                </small>
              </div>

              <dl className="dl-list">
                <div className="dl-row">
                  <dt>شناسه انتقال</dt>
                  <dd style={{ display: 'inline-flex', alignItems: 'center', gap: '6px', flexWrap: 'wrap', justifyContent: 'flex-end' }}>
                    <code className="mono">{transfer.id}</code>
                    <CopyButton value={transfer.id} />
                  </dd>
                </div>
                <div className="dl-row">
                  <dt>نوع انتقال</dt>
                  <dd>{transfer.is_internal ? 'داخلی' : 'خارجی'}</dd>
                </div>
                <div className="dl-row">
                  <dt>وضعیت فعلی</dt>
                  <dd>{getStatusLabel(transfer.status)}</dd>
                </div>
                {transfer.source_account_number && (
                  <div className="dl-row">
                    <dt>حساب مبدأ</dt>
                    <dd className="mono">{transfer.source_account_number}</dd>
                  </div>
                )}
                {transfer.dest_account_number && (
                  <div className="dl-row">
                    <dt>حساب مقصد</dt>
                    <dd className="mono">{transfer.dest_account_number}</dd>
                  </div>
                )}
                {transfer.dest_iban && (
                  <div className="dl-row">
                    <dt>شبای مقصد</dt>
                    <dd className="mono">{formatShebaGrouped(transfer.dest_iban)}</dd>
                  </div>
                )}
                {transfer.created_at && (
                  <div className="dl-row">
                    <dt>زمان ثبت</dt>
                    <dd>{formatDateTimeFa(transfer.created_at)}</dd>
                  </div>
                )}
                {transfer.updated_at && (
                  <div className="dl-row">
                    <dt>آخرین تغییر</dt>
                    <dd>{formatDateTimeFa(transfer.updated_at)}</dd>
                  </div>
                )}
                {transfer.description && (
                  <div className="dl-row">
                    <dt>شرح</dt>
                    <dd>{transfer.description}</dd>
                  </div>
                )}
              </dl>

              <details className="tech-details">
                <summary>مشاهده پاسخ فنی سرویس (JSON)</summary>
                <pre>{JSON.stringify(transfer, null, 2)}</pre>
              </details>
            </div>
          </section>

          <section className="panel" aria-labelledby="saga-heading">
            <div className="panel-head">
              <div>
                <h2 id="saga-heading">خط‌زمان پردازش (Saga)</h2>
                <p>نمای دقیق وضعیت فعلی در زنجیره سرویس‌های همسایه</p>
              </div>
            </div>
            <div className="panel-body">
              <SagaTimeline status={transfer.status} isInternal={transfer.is_internal} />
            </div>
          </section>
        </div>
      ) : (
        hasToken && !error && (
          <div className="empty-state">
            <strong>هنوز انتقالی انتخاب نشده است</strong>
            <p>شناسه UUID انتقال را بالا جست‌وجو کنید یا از صفحه تاریخچه روی یک ردیف کلیک کنید.</p>
          </div>
        )
      )}
    </div>
  )
}
