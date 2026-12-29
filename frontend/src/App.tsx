import { useCallback, useEffect, useState } from 'react'
import { api } from './api/client'
import BeamsBackground from './components/BeamsBackground'
import CommandPalette from './components/CommandPalette'
import {
  IconAlert,
  IconClose,
  IconHistory,
  IconHome,
  IconKey,
  IconMenu,
  IconMoon,
  IconPanelRight,
  IconSend,
  IconSettings,
  IconSun,
  IconTrack,
} from './components/Icons'
import { checkServiceHealth, type ServiceHealth } from './lib/health'
import { routeToHash, useHashRoute } from './lib/router'
import { newUuid } from './lib/uuid'
import {
  DEMO_TRANSFERS,
  formatProblemDetails,
  getStatusLabel,
  type CurrencyUnit,
  type Transfer,
} from './lib/transfers'
import HistoryPage from './pages/HistoryPage'
import HomePage from './pages/HomePage'
import NewTransferPage from './pages/NewTransferPage'
import OperatorPage from './pages/OperatorPage'
import SessionPage from './pages/SessionPage'
import TrackPage from './pages/TrackPage'
import './App.css'

type TransferSubmission = {
  idempotencyKey: string
  correlationId: string
  body: Record<string, unknown>
}

type ThemeMode = 'dark' | 'light'

const PENDING_TRANSFER_STORAGE_KEY = 's3.pending-transfer.v1'
const THEME_STORAGE_KEY = 's3.theme.v2'
const CURRENCY_STORAGE_KEY = 's3.currency.v1'
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

const UNKNOWN_OUTCOME_MESSAGE =
  'نتیجه درخواست مشخص نیست. برای جلوگیری از ایجاد انتقال تکراری، همان درخواست را دوباره ارسال کنید.'

function readTheme(): ThemeMode {
  try {
    const saved = window.localStorage.getItem(THEME_STORAGE_KEY)
    if (saved === 'light' || saved === 'dark') return saved
  } catch {
    // Default to Graphite dark mode when storage is unavailable.
  }
  return 'dark'
}

function readCurrency(): CurrencyUnit {
  try {
    const saved = window.localStorage.getItem(CURRENCY_STORAGE_KEY)
    if (saved === 'IRR' || saved === 'IRT') return saved
  } catch {
    // Default to official API currency (IRR).
  }
  return 'IRR'
}

function restorePendingSubmission(): TransferSubmission | null {
  try {
    const serialized = window.sessionStorage.getItem(PENDING_TRANSFER_STORAGE_KEY)
    if (!serialized) return null

    const parsed = JSON.parse(serialized) as {
      version?: number
      submission?: Partial<TransferSubmission>
    }
    const candidate = parsed.submission

    if (
      parsed.version !== 1
      || !candidate
      || typeof candidate.idempotencyKey !== 'string'
      || !UUID_PATTERN.test(candidate.idempotencyKey)
      || typeof candidate.correlationId !== 'string'
      || !UUID_PATTERN.test(candidate.correlationId)
      || !candidate.body
      || typeof candidate.body !== 'object'
      || Array.isArray(candidate.body)
    ) {
      window.sessionStorage.removeItem(PENDING_TRANSFER_STORAGE_KEY)
      return null
    }

    return {
      idempotencyKey: candidate.idempotencyKey,
      correlationId: candidate.correlationId,
      body: candidate.body as Record<string, unknown>,
    }
  } catch {
    try {
      window.sessionStorage.removeItem(PENDING_TRANSFER_STORAGE_KEY)
    } catch {
      // Callers fail closed before sending if sessionStorage is unusable.
    }
    return null
  }
}

function persistPendingSubmission(submission: TransferSubmission): boolean {
  try {
    window.sessionStorage.setItem(
      PENDING_TRANSFER_STORAGE_KEY,
      JSON.stringify({ version: 1, submission }),
    )
    return true
  } catch {
    return false
  }
}

function clearPendingSubmission() {
  try {
    window.sessionStorage.removeItem(PENDING_TRANSFER_STORAGE_KEY)
  } catch {
    // Best-effort cleanup; no token is stored here.
  }
}

const PAGE_TITLES: Record<string, string> = {
  home: 'خانه',
  new: 'انتقال جدید',
  history: 'دفتر تاریخچه',
  track: 'پیگیری و رسید',
  session: 'نشست و سیستم',
  operator: 'بررسی اپراتور',
}

export default function App() {
  const [route, navigate] = useHashRoute()
  const [theme, setTheme] = useState<ThemeMode>(readTheme)
  const [currencyUnit, setCurrencyUnit] = useState<CurrencyUnit>(readCurrency)
  const [sidebarCollapsed, setSidebarCollapsed] = useState(false)
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false)
  const [paletteOpen, setPaletteOpen] = useState(false)
  const [demoMode, setDemoMode] = useState(false)

  const [health, setHealth] = useState<ServiceHealth>({
    liveness: 'checking',
    readiness: 'checking',
    checkedAt: null,
    detail: 'در حال بررسی وضعیت سرویس S3...',
  })

  const [restoredSubmission] = useState(() => restorePendingSubmission())
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [message, setMessage] = useState(() => (restoredSubmission ? UNKNOWN_OUTCOME_MESSAGE : ''))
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

  const [idempotencyKey, setIdempotencyKey] = useState(
    () => restoredSubmission?.idempotencyKey ?? newUuid(),
  )
  const [correlationId, setCorrelationId] = useState(
    () => restoredSubmission?.correlationId ?? newUuid(),
  )
  const [submission, setSubmission] = useState<TransferSubmission | null>(restoredSubmission)

  const [transfer, setTransfer] = useState<Transfer | null>(null)
  const [queryId, setQueryId] = useState('')

  const refreshHealth = useCallback(async () => {
    setHealth((prev) => ({
      ...prev,
      liveness: 'checking',
      readiness: 'checking',
    }))
    const result = await checkServiceHealth()
    setHealth(result)
  }, [])

  useEffect(() => {
    document.documentElement.dataset.theme = theme
    const meta = document.querySelector('meta[name="theme-color"]')
    if (meta) {
      meta.setAttribute('content', theme === 'dark' ? '#07080A' : '#F8FAFC')
    }
    try {
      window.localStorage.setItem(THEME_STORAGE_KEY, theme)
    } catch {
      // Theme still applies for this session.
    }
  }, [theme])

  useEffect(() => {
    try {
      window.localStorage.setItem(CURRENCY_STORAGE_KEY, currencyUnit)
    } catch {
      // Currency preference still applies for this session.
    }
  }, [currencyUnit])

  useEffect(() => {
    void refreshHealth()
  }, [refreshHealth])

  useEffect(() => {
    function onKeyDown(event: KeyboardEvent) {
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
        event.preventDefault()
        setPaletteOpen((open) => !open)
      } else if (event.key === 'Escape' && mobileMenuOpen) {
        setMobileMenuOpen(false)
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [mobileMenuOpen])

  const hasToken = Boolean(customerToken.trim())

  const clearFeedback = useCallback(() => {
    setError('')
    if (!unknownOutcome) {
      setMessage('')
    }
  }, [unknownOutcome])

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
          setUnknownOutcome(true)
          setMessage(UNKNOWN_OUTCOME_MESSAGE)
          return
        }

        if (unknownOutcome && (problem.status === 401 || problem.status === 403)) {
          setUnknownOutcome(true)
          setError('توکن مشتری S1 منقضی یا نامعتبر شده است. توکن تازه همان حساب را وارد کنید و همان درخواست را دوباره بفرستید.')
          setMessage(UNKNOWN_OUTCOME_MESSAGE)
          return
        }

        if (unknownOutcome && problem.status !== 400 && problem.status !== 404) {
          setUnknownOutcome(true)
          setError(formatProblemDetails(apiError, 'درخواست ناموفق بود.'))
          setMessage(UNKNOWN_OUTCOME_MESSAGE)
          return
        }

        clearPendingSubmission()
        setUnknownOutcome(false)
        setError(formatProblemDetails(apiError, 'درخواست ناموفق بود.'))
        setSubmission(null)
        setIdempotencyKey(newUuid())
        setCorrelationId(newUuid())
      } else if (data) {
        clearPendingSubmission()
        const created = data as unknown as Transfer
        setTransfer(created)
        setQueryId(created.id)
        setUnknownOutcome(false)
        setCompleted(true)
        setMessage(`انتقال با موفقیت ثبت شد. وضعیت فعلی: ${getStatusLabel(created.status)}.`)
      } else {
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
    setIdempotencyKey(newUuid())
    setCorrelationId(newUuid())
  }

  const getTransfer = useCallback(
    async (targetId?: string) => {
      const idToLookup = (targetId ?? queryId).trim()
      if (!idToLookup) {
        setError('شناسه انتقال را وارد کنید.')
        return
      }

      if (demoMode) {
        const match = DEMO_TRANSFERS.find((item) => item.id === idToLookup)
        if (match) {
          setError('')
          setTransfer(match)
          setQueryId(match.id)
          setMessage(`[داده نمونه] آخرین وضعیت انتقال: ${getStatusLabel(match.status)}.`)
          return
        }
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
          params: { path: { id: idToLookup } },
          headers: { Authorization: `Bearer ${customerToken.trim()}` },
        })

        if (apiError) {
          setError(formatProblemDetails(apiError, 'درخواست ناموفق بود.'))
        } else if (data) {
          const current = data as unknown as Transfer
          if (unknownOutcome && submission) {
            if (current.idempotency_key !== submission.idempotencyKey) {
              setError('این شناسه انتقال با درخواست نامشخص فعلی مطابقت ندارد.')
              setMessage(UNKNOWN_OUTCOME_MESSAGE)
              return
            }
            clearPendingSubmission()
            setSubmission(null)
            setIdempotencyKey(newUuid())
            setCorrelationId(newUuid())
            setUnknownOutcome(false)
            setCompleted(true)
          } else {
            setUnknownOutcome(false)
          }
          setTransfer(current)
          setQueryId(current.id)
          setMessage(`آخرین وضعیت انتقال: ${getStatusLabel(current.status)}.`)
        }
      } catch {
        setError('ارتباط با سرویس برقرار نشد. دوباره تلاش کنید.')
      } finally {
        setLoading(false)
      }
    },
    [queryId, customerToken, unknownOutcome, submission, demoMode],
  )

  const go = useCallback(
    (next: typeof route) => {
      setMobileMenuOpen(false)
      clearFeedback()
      navigate(next)
    },
    [navigate, clearFeedback],
  )

  const toggleTheme = useCallback(() => {
    setTheme((current) => (current === 'dark' ? 'light' : 'dark'))
  }, [])

  const toggleCurrency = useCallback(() => {
    setCurrencyUnit((current) => (current === 'IRR' ? 'IRT' : 'IRR'))
  }, [])

  const navPrimary = [
    { page: 'home' as const, label: 'خانه', icon: IconHome },
    { page: 'new' as const, label: 'انتقال جدید', icon: IconSend },
    { page: 'history' as const, label: 'دفتر تاریخچه', icon: IconHistory },
    { page: 'track' as const, label: 'پیگیری و رسید', icon: IconTrack },
  ]

  const sidebarClass = `sidebar${sidebarCollapsed ? ' collapsed' : ''}${mobileMenuOpen ? ' mobile-open' : ''}`

  return (
    <div className="shell">
      <BeamsBackground theme={theme} />
      {mobileMenuOpen && (
        <div
          className="drawer-backdrop"
          aria-hidden="true"
          onClick={() => setMobileMenuOpen(false)}
        />
      )}

      <aside className={sidebarClass} aria-label="ناوبری اصلی">
        <div className="sidebar-top">
          <div className="brand-row">
            <a
              href={routeToHash({ page: 'home' })}
              className="brand-link"
              onClick={(event) => {
                event.preventDefault()
                go({ page: 'home' })
              }}
            >
              <span className="brand-badge" aria-hidden="true">S3</span>
              {!sidebarCollapsed && (
                <span className="brand-meta">
                  <strong>LabBank S3</strong>
                  <span>کنسول پرداخت</span>
                </span>
              )}
            </a>

            <button
              type="button"
              className="icon-btn desktop-only collapse-btn"
              aria-expanded={!sidebarCollapsed}
              aria-label={sidebarCollapsed ? 'باز کردن نوار کناری' : 'جمع کردن نوار کناری'}
              title={sidebarCollapsed ? 'باز کردن منو' : 'جمع کردن منو'}
              onClick={() => setSidebarCollapsed((current) => !current)}
            >
              <IconPanelRight size={17} />
            </button>

            <button
              type="button"
              className="icon-btn mobile-only"
              aria-label="بستن منو"
              onClick={() => setMobileMenuOpen(false)}
            >
              <IconClose size={17} />
            </button>
          </div>

          <nav className="nav-group" aria-label="عملیات پرداخت">
            {!sidebarCollapsed && <p className="nav-group-label">عملیات</p>}
            {navPrimary.map((item) => {
              const Icon = item.icon
              const active = route.page === item.page
              return (
                <a
                  key={item.page}
                  href={routeToHash({ page: item.page })}
                  className="nav-item"
                  aria-current={active ? 'page' : undefined}
                  aria-label={sidebarCollapsed ? item.label : undefined}
                  title={sidebarCollapsed ? item.label : undefined}
                  onClick={(event) => {
                    event.preventDefault()
                    go({ page: item.page })
                  }}
                >
                  <Icon size={18} />
                  {!sidebarCollapsed && <span className="nav-item-label">{item.label}</span>}
                </a>
              )
            })}
          </nav>

          <nav className="nav-group" aria-label="سیستم و نشست">
            {!sidebarCollapsed && <p className="nav-group-label">سیستم</p>}
            <a
              href={routeToHash({ page: 'session' })}
              className="nav-item"
              aria-current={route.page === 'session' ? 'page' : undefined}
              aria-label={sidebarCollapsed ? 'نشست و سیستم' : undefined}
              title={sidebarCollapsed ? 'نشست و سیستم' : undefined}
              onClick={(event) => {
                event.preventDefault()
                go({ page: 'session' })
              }}
            >
              <IconSettings size={18} />
              {!sidebarCollapsed && <span className="nav-item-label">نشست و سیستم</span>}
            </a>
            <a
              href={routeToHash({ page: 'operator' })}
              className="nav-item"
              aria-current={route.page === 'operator' ? 'page' : undefined}
              aria-label={sidebarCollapsed ? 'بررسی اپراتور' : undefined}
              title={sidebarCollapsed ? 'بررسی اپراتور' : undefined}
              onClick={(event) => {
                event.preventDefault()
                go({ page: 'operator' })
              }}
            >
              <IconAlert size={18} />
              {!sidebarCollapsed && <span className="nav-item-label">بررسی اپراتور</span>}
            </a>
          </nav>
        </div>

        <div className="sidebar-footer">
          <a
            href={routeToHash({ page: 'session' })}
            className="service-pill"
            onClick={(event) => {
              event.preventDefault()
              go({ page: 'session' })
            }}
            title={health.detail}
          >
            <span className={`status-dot ${health.readiness}`} aria-hidden="true" />
            {!sidebarCollapsed && (
              <span className="service-pill-text">
                {health.readiness === 'online'
                  ? 'سرویس S3 آماده است'
                  : health.readiness === 'degraded'
                    ? 'آمادگی ناقص سرویس'
                    : health.readiness === 'offline'
                      ? 'بک‌اند 8083 آفلاین'
                      : 'در حال بررسی سرویس'}
              </span>
            )}
          </a>
        </div>
      </aside>

      <div className="shell-main">
        <header className="topbar">
          <div className="topbar-start">
            <button
              type="button"
              className="icon-btn mobile-only"
              aria-label="باز کردن منو"
              aria-expanded={mobileMenuOpen}
              onClick={() => setMobileMenuOpen(true)}
            >
              <IconMenu size={18} />
            </button>
            <span className="topbar-route-pill">{PAGE_TITLES[route.page] ?? 'خانه'}</span>
          </div>

          <div className="topbar-end">
            {route.page !== 'home' && route.page !== 'session' && (
              <a
                href={routeToHash({ page: 'session' })}
                className={`token-chip ${hasToken ? 'ready' : 'missing'}`}
                onClick={(event) => {
                  event.preventDefault()
                  go({ page: 'session' })
                }}
              >
                <IconKey size={14} />
                <span>{hasToken ? 'توکن فعال' : 'ورود توکن S1'}</span>
              </a>
            )}

            <button
              type="button"
              className="icon-btn"
              onClick={toggleTheme}
              aria-label={theme === 'dark' ? 'فعال‌سازی پوسته روشن' : 'فعال‌سازی پوسته تیره'}
              title={theme === 'dark' ? 'پوسته روشن' : 'پوسته گرافیت تیره'}
            >
              {theme === 'dark' ? <IconSun size={17} /> : <IconMoon size={17} />}
            </button>
          </div>
        </header>

        <main className="page-container">
          <div key={route.page} className="page-enter">
          {unknownOutcome && route.page !== 'new' && (
            <div className="recovery-strip" role="status">
              <div className="recovery-copy">
                <IconAlert size={18} />
                <div>
                  <strong>یک انتقال در وضعیت نامشخص قفل شده است</strong>
                  <small>برای جلوگیری از انتقال تکراری، همین درخواست را از صفحه انتقال جدید دوباره ارسال کنید یا با UUID پیگیری کنید.</small>
                </div>
              </div>
              <button
                type="button"
                className="btn btn-primary btn-compact"
                onClick={() => go({ page: 'new' })}
              >
                بازگشت به درخواست
              </button>
            </div>
          )}

          {route.page === 'home' && (
            <HomePage
              hasToken={hasToken}
              health={health}
              onRefreshHealth={() => void refreshHealth()}
              onNavigate={go}
              onEnableDemo={() => {
                setDemoMode(true)
                go({ page: 'history' })
              }}
            />
          )}

          {route.page === 'new' && (
            <NewTransferPage
              customerToken={customerToken}
              onCustomerTokenChange={setCustomerToken}
              currencyUnit={currencyUnit}
              onToggleCurrency={toggleCurrency}
              sourceAccount={sourceAccount}
              setSourceAccount={setSourceAccount}
              sourceSheba={sourceSheba}
              setSourceSheba={setSourceSheba}
              destAccount={destAccount}
              setDestAccount={setDestAccount}
              destinationSheba={destinationSheba}
              setDestinationSheba={setDestinationSheba}
              destIban={destIban}
              setDestIban={setDestIban}
              amount={amount}
              setAmount={setAmount}
              description={description}
              setDescription={setDescription}
              isExternal={isExternal}
              setIsExternal={setIsExternal}
              idempotencyKey={idempotencyKey}
              loading={loading}
              error={error}
              message={message}
              unknownOutcome={unknownOutcome}
              completed={completed}
              onSubmitTransfer={() => void createTransfer()}
              onStartNew={startNewTransfer}
              onClearFeedback={clearFeedback}
              onOpenReceipt={() => {
                if (transfer) {
                  go({ page: 'track', transferId: transfer.id })
                } else {
                  go({ page: 'track' })
                }
              }}
            />
          )}

          {route.page === 'history' && (
            <HistoryPage
              customerToken={customerToken}
              currencyUnit={currencyUnit}
              demoMode={demoMode}
              onToggleDemo={(enabled) => {
                setDemoMode(enabled)
                if (!enabled) setTransfer(null)
              }}
              onOpenTransfer={(id) => {
                if (demoMode) {
                  const found = DEMO_TRANSFERS.find((item) => item.id === id)
                  if (found) {
                    setTransfer(found)
                    setQueryId(found.id)
                  }
                }
                go({ page: 'track', transferId: id })
              }}
              onOpenSession={() => go({ page: 'session' })}
            />
          )}

          {route.page === 'track' && (
            <TrackPage
              routeTransferId={route.transferId}
              queryId={queryId}
              setQueryId={setQueryId}
              transfer={transfer}
              currencyUnit={currencyUnit}
              demoMode={demoMode}
              onToggleDemo={(enabled) => {
                setDemoMode(enabled)
                if (enabled) {
                  const sample = DEMO_TRANSFERS[1]
                  setTransfer(sample)
                  setQueryId(sample.id)
                } else {
                  setTransfer(null)
                }
              }}
              loading={loading}
              error={error}
              message={message}
              hasToken={hasToken}
              onLookup={(targetId) => void getTransfer(targetId)}
              onOpenSession={() => go({ page: 'session' })}
            />
          )}

          {route.page === 'session' && (
            <SessionPage
              customerToken={customerToken}
              onCustomerTokenChange={setCustomerToken}
              tokenLocked={completed || loading}
              health={health}
              onRefreshHealth={() => void refreshHealth()}
              theme={theme}
              onSetTheme={setTheme}
              currencyUnit={currencyUnit}
              onSetCurrencyUnit={setCurrencyUnit}
            />
          )}

          {route.page === 'operator' && <OperatorPage />}
          </div>
        </main>
      </div>

      <nav className="bottom-nav" aria-label="ناوبری پایین موبایل">
        {navPrimary.map((item) => {
          const Icon = item.icon
          const active = route.page === item.page
          return (
            <a
              key={item.page}
              href={routeToHash({ page: item.page })}
              className="bottom-nav-item"
              aria-current={active ? 'page' : undefined}
              onClick={(event) => {
                event.preventDefault()
                go({ page: item.page })
              }}
            >
              <Icon size={18} />
              <span>{item.page === 'history' ? 'تاریخچه' : item.page === 'track' ? 'پیگیری' : item.label}</span>
            </a>
          )
        })}
      </nav>

      <CommandPalette
        open={paletteOpen}
        onClose={() => setPaletteOpen(false)}
        onNavigate={go}
        theme={theme}
        onToggleTheme={toggleTheme}
        currencyUnit={currencyUnit}
        onToggleCurrency={toggleCurrency}
      />
    </div>
  )
}
