import { useState } from 'react'
import { IconEye, IconEyeOff, IconRefresh } from '../components/Icons'

type EscalationItem = {
  transfer_id: string
  status: string
  is_internal: boolean
  latest_event_type: string
  escalated_at: string
  latest_payload: string
  escalation_count: number
}

type EscalationListResponse = {
  items: EscalationItem[]
  count: number
}

type CloseOutcome = 'FAILED' | 'REVERSED'

function formatError(status: number, body: unknown): string {
  if (body && typeof body === 'object' && 'detail' in body && typeof body.detail === 'string') {
    return `${status}: ${body.detail}`
  }
  return `درخواست ناموفق بود (کد ${status})`
}

export default function OperatorPage() {
  const [operatorToken, setOperatorToken] = useState('')
  const [showToken, setShowToken] = useState(false)
  const [items, setItems] = useState<EscalationItem[]>([])
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [reasonById, setReasonById] = useState<Record<string, string>>({})
  const [outcomeById, setOutcomeById] = useState<Record<string, CloseOutcome>>({})
  const [busyId, setBusyId] = useState<string | null>(null)

  const trimmedToken = operatorToken.trim()

  async function loadEscalations() {
    if (!trimmedToken) {
      setError('ابتدا توکن اپراتور (S3_OPERATOR_BEARER_TOKEN) را وارد کنید.')
      return
    }
    setLoading(true)
    setError(null)
    setNotice(null)
    try {
      const response = await fetch('/api/v1/operator/escalations?limit=50', {
        headers: { Authorization: `Bearer ${trimmedToken}` },
      })
      const payload = (await response.json().catch(() => null)) as EscalationListResponse | null
      if (!response.ok) {
        setError(formatError(response.status, payload))
        return
      }
      setItems(payload?.items ?? [])
      if ((payload?.items ?? []).length === 0) {
        setNotice('هیچ انتقال نیازمند بررسی اپراتور وجود ندارد.')
      }
    } catch {
      setError('ارتباط با سرویس S3 برقرار نشد.')
    } finally {
      setLoading(false)
    }
  }

  async function runAction(transferId: string, kind: 'retry' | 'close') {
    if (!trimmedToken) {
      setError('توکن اپراتور وارد نشده است.')
      return
    }
    const reason = (reasonById[transferId] ?? '').trim()
    if (!reason) {
      setError('برای ثبت اقدام اپراتور، وارد کردن دلیل الزامی است.')
      return
    }
    setBusyId(transferId)
    setError(null)
    setNotice(null)
    try {
      const url = `/api/v1/operator/escalations/${encodeURIComponent(transferId)}/${kind}`
      const body =
        kind === 'retry'
          ? { reason }
          : { outcome: outcomeById[transferId] ?? 'FAILED', reason }
      const response = await fetch(url, {
        method: 'POST',
        headers: {
          Authorization: `Bearer ${trimmedToken}`,
          'Content-Type': 'application/json',
        },
        body: JSON.stringify(body),
      })
      const payload = await response.json().catch(() => null)
      if (!response.ok) {
        setError(formatError(response.status, payload))
        return
      }
      setNotice(
        kind === 'retry'
          ? `تلاش دوباره برای انتقال ${transferId} در صف ثبت شد.`
          : `انتقال ${transferId} به صورت دستی بسته شد.`
      )
      await loadEscalations()
    } catch {
      setError('ارتباط با سرویس S3 برقرار نشد.')
    } finally {
      setBusyId(null)
    }
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '22px' }}>
      <header className="page-header">
        <div>
          <h1>بررسی اپراتور</h1>
          <p>فهرست انتقال‌های گیرکرده (COMPENSATION_STUCK و S5_INQUIRY_ESCALATED) و اجرای تلاش دوباره یا بستن دستی.</p>
        </div>
      </header>

      <section className="panel">
        <div className="panel-head">
          <div>
            <h2>توکن اپراتور</h2>
            <p>فقط در حافظه همین تب نگهداری می‌شود و هیچ‌گاه در storage ذخیره نمی‌شود.</p>
          </div>
          <button
            type="button"
            className="btn btn-primary"
            onClick={() => void loadEscalations()}
            disabled={loading || !trimmedToken}
          >
            <IconRefresh size={16} />
            {loading ? 'در حال دریافت...' : 'بارگذاری صف بررسی'}
          </button>
        </div>
        <div className="panel-body form-stack">
          <div className="field">
            <label htmlFor="operator-token">Operator Bearer Token</label>
            <div className="input-with-btn">
              <input
                id="operator-token"
                type={showToken ? 'text' : 'password'}
                autoComplete="off"
                className="input"
                value={operatorToken}
                onChange={(event) => setOperatorToken(event.target.value)}
                placeholder="مقدار S3_OPERATOR_BEARER_TOKEN را وارد کنید"
              />
              <button
                type="button"
                className="inset-btn"
                onClick={() => setShowToken((current) => !current)}
                aria-label={showToken ? 'مخفی کردن توکن اپراتور' : 'نمایش توکن اپراتور'}
              >
                {showToken ? <IconEyeOff size={16} /> : <IconEye size={16} />}
              </button>
            </div>
          </div>
          {error && (
            <div className="alert alert-error" role="alert">
              {error}
            </div>
          )}
          {notice && (
            <div className="alert" role="status">
              {notice}
            </div>
          )}
        </div>
      </section>

      {items.length > 0 && (
        <section className="panel">
          <div className="panel-head">
            <div>
              <h2>موارد نیازمند بررسی ({items.length})</h2>
              <p>برای هر انتقال، دلیل اقدام را بنویسید و سپس تلاش دوباره یا بستن دستی را اجرا کنید.</p>
            </div>
          </div>
          <div className="panel-body" style={{ display: 'flex', flexDirection: 'column', gap: '16px' }}>
            {items.map((item) => (
              <article
                key={item.transfer_id}
                style={{
                  border: '1px solid var(--border-subtle, #333)',
                  borderRadius: '10px',
                  padding: '14px',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: '10px',
                }}
              >
                <div style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: '8px' }}>
                  <code dir="ltr">{item.transfer_id}</code>
                  <span className="status-badge tone-warning">{item.latest_event_type}</span>
                </div>
                <div style={{ fontSize: '0.9rem', opacity: 0.85, display: 'flex', gap: '14px', flexWrap: 'wrap' }}>
                  <span>وضعیت: <strong>{item.status}</strong></span>
                  <span>نوع: {item.is_internal ? 'داخلی' : 'بین‌بانکی'}</span>
                  <span>تعداد ارجاع: {item.escalation_count}</span>
                </div>
                <pre dir="ltr" style={{ margin: 0, fontSize: '0.8rem', overflowX: 'auto' }}>
                  {item.latest_payload}
                </pre>
                <div style={{ display: 'flex', gap: '10px', flexWrap: 'wrap', alignItems: 'center' }}>
                  <input
                    type="text"
                    className="input"
                    aria-label={`دلیل اقدام برای ${item.transfer_id}`}
                    placeholder="دلیل اقدام (الزامی)"
                    value={reasonById[item.transfer_id] ?? ''}
                    onChange={(event) =>
                      setReasonById((prev) => ({ ...prev, [item.transfer_id]: event.target.value }))
                    }
                    style={{ flex: '1 1 220px' }}
                  />
                  <select
                    className="input"
                    aria-label={`نتیجه بستن برای ${item.transfer_id}`}
                    value={outcomeById[item.transfer_id] ?? 'FAILED'}
                    onChange={(event) =>
                      setOutcomeById((prev) => ({
                        ...prev,
                        [item.transfer_id]: event.target.value as CloseOutcome,
                      }))
                    }
                    style={{ width: 'auto' }}
                  >
                    <option value="FAILED">FAILED</option>
                    <option value="REVERSED">REVERSED</option>
                  </select>
                  <button
                    type="button"
                    className="btn"
                    disabled={busyId === item.transfer_id}
                    onClick={() => void runAction(item.transfer_id, 'retry')}
                  >
                    تلاش دوباره
                  </button>
                  <button
                    type="button"
                    className="btn btn-primary"
                    disabled={busyId === item.transfer_id}
                    onClick={() => void runAction(item.transfer_id, 'close')}
                  >
                    بستن دستی
                  </button>
                </div>
              </article>
            ))}
          </div>
        </section>
      )}
    </div>
  )
}
