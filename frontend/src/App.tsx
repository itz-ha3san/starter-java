import { useState } from 'react'
import { api } from './api/client'
import TransferHistory from './components/TransferHistory'
import './App.css'

type Transfer = {
  id: string
  source_account_number: string
  dest_account_number?: string | null
  dest_iban?: string | null
  amount: number
  currency: string
  status: string
  is_internal: boolean
  description?: string | null
  idempotency_key?: string | null
  created_at: string
  updated_at: string
}

type TransferSubmission = {
  idempotencyKey: string
  correlationId: string
  body: Record<string, unknown>
}

const PENDING_TRANSFER_STORAGE_KEY = 's3.pending-transfer.v1'
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

/**
 * Keep only the idempotency identity and exact request body for this browser
 * tab so a reload cannot silently discard an ambiguous payment attempt.
 * The S1 access token is deliberately never written to browser storage.
 */
function restorePendingSubmission(): TransferSubmission | null {
  try {
    const serialized = window.sessionStorage.getItem(PENDING_TRANSFER_STORAGE_KEY)
    if (!serialized) return null

    const parsed = JSON.parse(serialized) as {
      version?: number
      submission?: Partial<TransferSubmission>
    }
    const candidate = parsed.submission

    if (parsed.version !== 1
        || !candidate
        || typeof candidate.idempotencyKey !== 'string'
        || !UUID_PATTERN.test(candidate.idempotencyKey)
        || typeof candidate.correlationId !== 'string'
        || !UUID_PATTERN.test(candidate.correlationId)
        || !candidate.body
        || typeof candidate.body !== 'object'
        || Array.isArray(candidate.body)) {
      window.sessionStorage.removeItem(PENDING_TRANSFER_STORAGE_KEY)
      return null
    }

    return {
      idempotencyKey: candidate.idempotencyKey,
      correlationId: candidate.correlationId,
      body: candidate.body as Record<string, unknown>,
    }
  } catch {
    // Storage can be disabled or the saved value can be malformed. In that
    // case do not invent a replacement key for a request we cannot recover.
    try {
      window.sessionStorage.removeItem(PENDING_TRANSFER_STORAGE_KEY)
    } catch {
      // Ignore storage access failures; callers fail closed before sending.
    }
    return null
  }
}

function persistPendingSubmission(submission: TransferSubmission): boolean {
  try {
    window.sessionStorage.setItem(PENDING_TRANSFER_STORAGE_KEY, JSON.stringify({
      version: 1,
      submission,
    }))
    return true
  } catch {
    return false
  }
}

function clearPendingSubmission() {
  try {
    window.sessionStorage.removeItem(PENDING_TRANSFER_STORAGE_KEY)
  } catch {
    // Best-effort cleanup; no credentials are stored in this record.
  }
}

const UNKNOWN_OUTCOME_MESSAGE =
    'نتیجه درخواست مشخص نیست. برای جلوگیری از ایجاد انتقال تکراری، همان درخواست را دوباره ارسال کنید.'

const STATUS_LABELS: Record<string, string> = {
  PENDING: 'دریافت‌شده',
  RISK_CHECKING: 'در حال بررسی ریسک',
  RISK_APPROVED: 'تأیید ریسک',
  HOLDING: 'در حال رزرو وجه',
  RISK_MANUAL_REVIEW: 'نیازمند بررسی انسانی',
  FUNDS_RESERVED: 'وجه رزرو شده',
  CLEARING: 'در حال تسویه',
  EXECUTING: 'در حال اجرا',
  SETTLED: 'موفق',
  RISK_REJECTED: 'ردشده',
  HOLD_FAILED: 'رزرو ناموفق',
  FAILED: 'ناموفق',
  REVERSED: 'برگشت‌خورده',
  COMPENSATING: 'در حال جبران',
}

function displayStatus(status: string) {
  return STATUS_LABELS[status] ?? status
}

function problemMessage(error: unknown) {
  const problem = error as {
    status?: number
    code?: string
    title?: string
    detail?: string
  }

  return [
    problem.code,
    problem.title,
    problem.detail,
  ].filter(Boolean).join(' — ') || 'درخواست ناموفق بود.'
}

export default function App() {
  const [restoredSubmission] = useState(() => restorePendingSubmission())
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [message, setMessage] = useState(() =>
    restoredSubmission ? UNKNOWN_OUTCOME_MESSAGE : '')
  const [unknownOutcome, setUnknownOutcome] = useState(() => restoredSubmission !== null)
  const [completed, setCompleted] = useState(false)

  const [customerToken, setCustomerToken] = useState('')

  const [sourceAccount, setSourceAccount] = useState('001200456789')
  const [sourceSheba, setSourceSheba] = useState('IR120990000000000000000001')
  const [destAccount, setDestAccount] = useState('001200987654')
  const [destinationSheba, setDestinationSheba] = useState('IR330990000000000000000002')
  const [destIban, setDestIban] = useState('')
  const [amount, setAmount] = useState('2500000')
  const [description, setDescription] = useState('')
  const [isExternal, setIsExternal] = useState(false)

  const [idempotencyKey, setIdempotencyKey] = useState(() =>
    restoredSubmission?.idempotencyKey ?? crypto.randomUUID())
  const [correlationId, setCorrelationId] = useState(() =>
    restoredSubmission?.correlationId ?? crypto.randomUUID())
  const [submission, setSubmission] = useState<TransferSubmission | null>(restoredSubmission)

  const [transfer, setTransfer] = useState<Transfer | null>(null)
  const [queryId, setQueryId] = useState('')

  function buildTransferBody(): Record<string, unknown> {
    const parsedAmount = Number(amount)

    if (!Number.isSafeInteger(parsedAmount) || parsedAmount <= 0) {
      throw new Error('مبلغ باید عدد صحیح مثبت و برحسب ریال باشد.')
    }

    if (!customerToken.trim()) {
      throw new Error('توکن معتبر مشتری S1 الزامی است.')
    }

    if (!/^[0-9]{10,12}$/.test(sourceAccount)) {
      throw new Error('شماره حساب مبدأ باید ۱۰ تا ۱۲ رقم باشد.')
    }

    if (!/^IR[0-9]{24}$/.test(sourceSheba)) {
      throw new Error('شبای مبدأ باید با IR شروع شود و ۲۴ رقم داشته باشد.')
    }

    if (isExternal && !/^IR[0-9]{24}$/.test(destIban)) {
      throw new Error('شبای مقصد باید با IR شروع شود و ۲۴ رقم داشته باشد.')
    }

    if (!isExternal) {
      if (!/^[0-9]{10,12}$/.test(destAccount)) {
        throw new Error('شماره حساب مقصد باید ۱۰ تا ۱۲ رقم باشد.')
      }

      if (!/^IR[0-9]{24}$/.test(destinationSheba)) {
        throw new Error('شبای مقصد باید با IR شروع شود و ۲۴ رقم داشته باشد.')
      }

      if (sourceAccount === destAccount) {
        throw new Error('حساب مبدأ و مقصد نمی‌توانند یکسان باشند.')
      }
    }

    const body: Record<string, unknown> = {
      source_account_number: sourceAccount,
      source_sheba: sourceSheba,
      amount: parsedAmount,
      currency: 'IRR',
    }

    if (description.trim()) {
      body.description = description.trim()
    }

    if (isExternal) {
      body.dest_iban = destIban.toUpperCase()
    } else {
      body.dest_account_number = destAccount
      body.destination_sheba = destinationSheba.toUpperCase()
    }

    return body
  }

  async function createTransfer() {
    if (loading || completed) return

    setLoading(true)
    setError('')
    setMessage('')

    if (!customerToken.trim()) {
      setError('برای ایجاد یا بازیابی انتقال، توکن معتبر مشتری S1 الزامی است.')
      setLoading(false)
      return
    }

    let currentSubmission: TransferSubmission

    try {
      currentSubmission = submission ?? {
        idempotencyKey,
        correlationId,
        body: buildTransferBody(),
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : 'اطلاعات انتقال معتبر نیست.')
      setLoading(false)
      return
    }

    // Persist the exact body and idempotency identity before the request can
    // reach S3. If browser storage is unavailable, fail closed rather than
    // sending a payment whose retry identity would be lost on a reload.
    if (!persistPendingSubmission(currentSubmission)) {
      setError('مرورگر امکان نگهداری موقت شناسه درخواست را نمی‌دهد؛ برای جلوگیری از انتقال تکراری، درخواست ارسال نشد.')
      setLoading(false)
      return
    }

    try {
      if (!submission) {
        setSubmission(currentSubmission)
      }

      const { data, error: apiError } = await api.POST('/transfers', {
        params: {
          header: {
            'Idempotency-Key': currentSubmission.idempotencyKey,
            'X-Correlation-ID': currentSubmission.correlationId,
          },
        },
        headers: {
          Authorization: `Bearer ${customerToken.trim()}`,
        },
        body: currentSubmission.body as never,
      })

      if (apiError) {
        const problem = apiError as { status?: number }

        if (typeof problem.status === 'number' && problem.status >= 500) {
          // A server-side failure can occur after the transfer was committed.
          // Preserve the original idempotency key and payload for every 5xx.
          setUnknownOutcome(true)
          setMessage(UNKNOWN_OUTCOME_MESSAGE)
          return
        }

        if (unknownOutcome && (problem.status === 401 || problem.status === 403)) {
          // The original request may already exist. Let the customer replace
          // an expired/revoked token and replay the identical request so S3
          // can return the idempotent result without creating a second transfer.
          setUnknownOutcome(true)
          setError('توکن مشتری S1 منقضی یا نامعتبر شده است. توکن تازه همان حساب را وارد کنید و همان درخواست را دوباره بفرستید.')
          setMessage(UNKNOWN_OUTCOME_MESSAGE)
          return
        }

        if (unknownOutcome && problem.status !== 400 && problem.status !== 404) {
          // Conflicts, rate limits and other client errors during recovery must
          // not release the original idempotency key: the first request may
          // still exist, and a new key could create a duplicate transfer.
          setUnknownOutcome(true)
          setError(problemMessage(apiError))
          setMessage(UNKNOWN_OUTCOME_MESSAGE)
          return
        }

        clearPendingSubmission()
        setUnknownOutcome(false)
        setError(problemMessage(apiError))
        setSubmission(null)
        setIdempotencyKey(crypto.randomUUID())
        setCorrelationId(crypto.randomUUID())
      } else if (data) {
        clearPendingSubmission()
        const created = data as unknown as Transfer
        setTransfer(created)
        setQueryId(created.id)
        setUnknownOutcome(false)
        setCompleted(true)
        setMessage(`انتقال با موفقیت ثبت شد. وضعیت فعلی: ${displayStatus(created.status)}.`)
      } else {
        // The create contract requires a transfer representation. An empty
        // successful response is not enough evidence to release its key.
        setUnknownOutcome(true)
        setMessage(UNKNOWN_OUTCOME_MESSAGE)
      }
    } catch {
      setUnknownOutcome(true)
      setMessage(UNKNOWN_OUTCOME_MESSAGE)
      setError('')
    } finally {
      setLoading(false)
    }
  }

  function startNewTransfer() {
    clearPendingSubmission()
    setLoading(false)
    setError('')
    setMessage('')
    setUnknownOutcome(false)
    setCompleted(false)
    setTransfer(null)
    setSubmission(null)
    setQueryId('')
    setIdempotencyKey(crypto.randomUUID())
    setCorrelationId(crypto.randomUUID())
  }

  async function getTransfer() {
    if (!queryId.trim()) {
      setError('شناسه انتقال را وارد کنید.')
      return
    }

    setLoading(true)
    setError('')
    setMessage('')

    try {
      if (!customerToken.trim()) {
        setError('برای مشاهده انتقال، توکن معتبر مشتری S1 الزامی است.')
        return
      }

      const { data, error: apiError } = await api.GET('/transfers/{id}', {
        params: {
          path: { id: queryId.trim() },
        },
        headers: { Authorization: `Bearer ${customerToken.trim()}` },
      })

      if (apiError) {
        setError(problemMessage(apiError))
      } else if (data) {
        const current = data as unknown as Transfer
        if (unknownOutcome && submission) {
          // A lookup only resolves the ambiguous create when the returned
          // transfer carries the same idempotency key. A different transfer
          // must never release the original request's duplicate-payment guard.
          if (current.idempotency_key !== submission.idempotencyKey) {
            setError('این شناسه انتقال با درخواست نامشخص فعلی مطابقت ندارد.')
            setMessage(UNKNOWN_OUTCOME_MESSAGE)
            return
          }
          clearPendingSubmission()
          setSubmission(null)
          setIdempotencyKey(crypto.randomUUID())
          setCorrelationId(crypto.randomUUID())
          setUnknownOutcome(false)
          setCompleted(true)
        } else {
          setUnknownOutcome(false)
        }
        setTransfer(current)
        setMessage(`آخرین وضعیت انتقال: ${displayStatus(current.status)}.`)
      }
    } catch {
      setError('ارتباط با سرویس برقرار نشد. دوباره تلاش کنید.')
    } finally {
      setLoading(false)
    }
  }

  const formLocked = unknownOutcome || completed

  return (
      <main className="app-shell">
        <header className="app-header">
          <div className="brand-mark">S3</div>
          <div>
            <p className="eyebrow">LABBANK · PAYMENT SERVICE</p>
            <h1>سامانه مدیریت انتقال وجه</h1>
            <p className="header-description">
              ایجاد، پیگیری و مشاهده تاریخچه انتقال‌های بانکی
            </p>
          </div>
        </header>

        <section className="auth-card">
          <div className="section-heading">
            <div>
              <p className="eyebrow">AUTHENTICATION</p>
              <h2>اطلاعات احراز هویت</h2>
            </div>
            <span className={customerToken.trim() ? 'auth-badge ready' : 'auth-badge local'}>
            {customerToken.trim() ? 'توکن مشتری وارد شده' : 'نیازمند احراز هویت'}
          </span>
          </div>

          <div className="form-grid">
            <label className="field field-full">
              <span>توکن دسترسی مشتری S1</span>
              <input
                  type="password"
                  autoComplete="off"
                  value={customerToken}
                  disabled={completed || loading}
                  onChange={(e) => setCustomerToken(e.target.value)}
                  placeholder="توکن معتبر مشتری را وارد کنید"
              />
              <small>
                {unknownOutcome
                  ? 'درخواست و کلید آن تا مشخص‌شدن نتیجه فقط در همین زبانه نگهداری می‌شوند؛ توکن ذخیره نمی‌شود. در صورت انقضا، توکن تازه همان حساب را وارد کنید.'
                  : 'برای ایجاد انتقال الزامی است.'}
              </small>
            </label>

          </div>
        </section>

        <TransferHistory customerToken={customerToken} />

        <section className="panel">
          <div className="section-heading">
            <div>
              <p className="eyebrow">NEW PAYMENT</p>
              <h2>ایجاد انتقال وجه</h2>
            </div>
            <span className="step-badge">01</span>
          </div>

          <div className="form-grid">
            <label className="field">
              <span>شماره حساب مبدأ</span>
              <input
                  value={sourceAccount}
                  disabled={formLocked || loading}
                  onChange={(e) => setSourceAccount(e.target.value)}
                  inputMode="numeric"
                  placeholder="شماره حساب مبدأ"
              />
            </label>

            <label className="field">
              <span>شبای مبدأ</span>
              <input
                  value={sourceSheba}
                  disabled={formLocked || loading}
                  onChange={(e) => setSourceSheba(e.target.value.toUpperCase())}
                  placeholder="IR + 24 رقم"
                  dir="ltr"
              />
            </label>

            <div className="field field-full">
              <label className="checkbox-field">
                <input
                    type="checkbox"
                    checked={isExternal}
                    disabled={formLocked || loading}
                    onChange={(e) => setIsExternal(e.target.checked)}
                />
                <span>انتقال خارجی (استفاده از شبا به‌جای شماره حساب)</span>
              </label>
            </div>

            {isExternal ? (
                <label>
                  Destination Sheba (IBAN):
                  <input
                      value={destIban}
                      disabled={formLocked || loading}
                      onChange={(e) => setDestIban(e.target.value.toUpperCase())}
                      placeholder="IR + 24 digits"
                      style={{ width: '100%', padding: 6 }}
                  />
                </label>
            ) : (
                <>
                  <label>
                    Destination account number:
                    <input
                        value={destAccount}
                        disabled={formLocked || loading}
                        onChange={(e) => setDestAccount(e.target.value)}
                        placeholder="Internal destination account number"
                        style={{ width: '100%', padding: 6 }}
                    />
                  </label>
                  <label>
                    Destination Sheba (for S1 validation):
                    <input
                        value={destinationSheba}
                        disabled={formLocked || loading}
                        onChange={(e) => setDestinationSheba(e.target.value.toUpperCase())}
                        placeholder="IR + 24 digits"
                        style={{ width: '100%', padding: 6 }}
                    />
                  </label>
                </>
            )}

            <label className="field">
              <span>مبلغ (ریال)</span>
              <input
                  type="number"
                  min="1"
                  step="1"
                  value={amount}
                  disabled={formLocked || loading}
                  onChange={(e) => setAmount(e.target.value)}
              />
            </label>

            <label className="field">
              <span>توضیحات (اختیاری)</span>
              <input
                  value={description}
                  maxLength={256}
                  disabled={formLocked || loading}
                  onChange={(e) => setDescription(e.target.value)}
                  placeholder="شرح انتقال"
              />
            </label>
          </div>

          <div className="form-actions">
            <button
                className="button button-primary"
                onClick={createTransfer}
                disabled={loading || completed}
            >
              {loading
                  ? 'در حال ارسال...'
                  : unknownOutcome
                      ? 'تلاش مجدد با همان درخواست'
                      : 'ایجاد انتقال'}
            </button>

            {completed && (
                <button
                    className="button button-secondary"
                    onClick={startNewTransfer}
                    disabled={loading}
                >
                  شروع انتقال جدید
                </button>
            )}
          </div>
        </section>

        <section className="panel">
          <div className="section-heading">
            <div>
              <p className="eyebrow">TRANSFER LOOKUP</p>
              <h2>پیگیری انتقال</h2>
            </div>
            <span className="step-badge">02</span>
          </div>

          <div className="lookup-row">
            <label className="field">
              <span>شناسه انتقال (UUID)</span>
              <input
                  value={queryId}
                  onChange={(e) => setQueryId(e.target.value)}
                  placeholder="شناسه انتقال را وارد کنید"
                  dir="ltr"
              />
            </label>
            <button
                className="button button-primary lookup-button"
                onClick={getTransfer}
                disabled={loading}
            >
              {loading ? '...' : 'جست‌وجو'}
            </button>
          </div>
        </section>

        {(message || error) && (
            <section className={`feedback ${error ? 'feedback-error' : 'feedback-success'}`}>
              <p role={error ? 'alert' : 'status'}>{error || message}</p>
              {unknownOutcome && (
                  <small>
                    درخواست مجدد با همان Idempotency-Key و همان اطلاعات ارسال می‌شود.
                  </small>
              )}
            </section>
        )}

        {transfer && (
            <section className="panel result-panel">
              <div className="section-heading">
                <div>
                  <p className="eyebrow">TRANSFER DETAILS</p>
                  <h2>جزئیات انتقال</h2>
                </div>
                <span className="status-pill">{displayStatus(transfer.status)}</span>
              </div>

              <div className="result-grid">
                <div>
                  <span>شناسه انتقال</span>
                  <strong className="uuid-value">{transfer.id}</strong>
                </div>
                <div>
                  <span>مبلغ</span>
                  <strong>{transfer.amount.toLocaleString('fa-IR')} {transfer.currency}</strong>
                </div>
                <div>
                  <span>نوع انتقال</span>
                  <strong>{transfer.is_internal ? 'داخلی' : 'خارجی'}</strong>
                </div>
                <div>
                  <span>وضعیت</span>
                  <strong>{displayStatus(transfer.status)}</strong>
                </div>
              </div>

              <details className="technical-details">
                <summary>مشاهده پاسخ فنی سرویس</summary>
                <pre>{JSON.stringify(transfer, null, 2)}</pre>
              </details>
            </section>
        )}

        <footer className="app-footer">
          <span>LabBank · S3 Payment Orchestration</span>
          <span>API Version 1</span>
        </footer>
      </main>
  )
}