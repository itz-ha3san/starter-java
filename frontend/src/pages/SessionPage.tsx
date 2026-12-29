import { useState } from 'react'
import { IconEye, IconEyeOff, IconRefresh } from '../components/Icons'
import type { ServiceHealth } from '../lib/health'
import type { CurrencyUnit } from '../lib/transfers'

type SessionPageProps = {
  customerToken: string
  onCustomerTokenChange: (value: string) => void
  tokenLocked: boolean
  health: ServiceHealth
  onRefreshHealth: () => void
  theme: 'dark' | 'light'
  onSetTheme: (theme: 'dark' | 'light') => void
  currencyUnit: CurrencyUnit
  onSetCurrencyUnit: (unit: CurrencyUnit) => void
}

function stateText(state: ServiceHealth['liveness']) {
  if (state === 'online') return 'آماده و در دسترس'
  if (state === 'degraded') return 'ناپایدار'
  if (state === 'offline') return 'آفلاین / خارج از دسترس'
  return 'در حال بررسی...'
}

export default function SessionPage({
  customerToken,
  onCustomerTokenChange,
  tokenLocked,
  health,
  onRefreshHealth,
  theme,
  onSetTheme,
  currencyUnit,
  onSetCurrencyUnit,
}: SessionPageProps) {
  const [showToken, setShowToken] = useState(false)
  const [nationalCode, setNationalCode] = useState('')
  const [password, setPassword] = useState('')
  const [loginBusy, setLoginBusy] = useState(false)
  const [loginError, setLoginError] = useState<string | null>(null)
  const [loginSuccess, setLoginSuccess] = useState<string | null>(null)
  const hasToken = Boolean(customerToken.trim())

  async function handleS1Login() {
    if (!nationalCode.trim() || !password) {
      setLoginError('کد ملی و رمز عبور الزامی است.')
      return
    }
    setLoginBusy(true)
    setLoginError(null)
    setLoginSuccess(null)
    try {
      const response = await fetch('/api/v1/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ national_code: nationalCode.trim(), password }),
      })
      const payload = (await response.json().catch(() => null)) as {
        access_token?: string
        detail?: string
      } | null
      if (!response.ok || !payload?.access_token) {
        setLoginError(payload?.detail ?? `ورود با S1 ناموفق بود (کد ${response.status}).`)
        return
      }
      onCustomerTokenChange(payload.access_token)
      setPassword('')
      setLoginSuccess('ورود با موفقیت انجام شد و توکن فقط در حافظه همین تب فعال شد.')
    } catch {
      setLoginError('ارتباط با سرویس احراز هویت برقرار نشد.')
    } finally {
      setLoginBusy(false)
    }
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '22px' }}>
      <header className="page-header">
        <div>
          <h1>نشست و سیستم</h1>
          <p>مدیریت توکن مشتری S1، پایش زنده سلامت سرویس S3 و تنظیمات ظاهری کنسول.</p>
        </div>
      </header>

      <div className="settings-grid">
        <section className="panel">
          <div className="panel-head">
            <div>
              <h2>توکن دسترسی مشتری S1</h2>
              <p>فقط در حافظه همین تب نگهداری می‌شود و هیچ‌گاه در storage ذخیره نمی‌شود.</p>
            </div>
            <span className={`status-badge ${hasToken ? 'tone-success' : 'tone-warning'}`}>
              <span className="dot" aria-hidden="true" />
              {hasToken ? 'فعال' : 'وارد نشده'}
            </span>
          </div>

          <div className="panel-body form-stack">
            <div className="field">
              <label htmlFor="s1-national-code">کد ملی (ورود مستقیم با S1)</label>
              <input
                id="s1-national-code"
                type="text"
                autoComplete="username"
                className="input"
                value={nationalCode}
                disabled={tokenLocked || loginBusy}
                onChange={(event) => setNationalCode(event.target.value)}
                placeholder="مثال: 0012345678"
              />
            </div>
            <div className="field">
              <label htmlFor="s1-password">رمز عبور</label>
              <input
                id="s1-password"
                type="password"
                autoComplete="current-password"
                className="input"
                value={password}
                disabled={tokenLocked || loginBusy}
                onChange={(event) => setPassword(event.target.value)}
                placeholder="رمز عبور حساب S1"
              />
            </div>
            <div>
              <button
                type="button"
                className="btn btn-primary"
                disabled={tokenLocked || loginBusy}
                onClick={() => void handleS1Login()}
              >
                {loginBusy ? 'در حال ورود...' : 'ورود با S1'}
              </button>
            </div>
            {loginError && (
              <div className="alert alert-error" role="alert">
                {loginError}
              </div>
            )}
            {loginSuccess && (
              <div className="alert" role="status">
                {loginSuccess}
              </div>
            )}

            <hr style={{ opacity: 0.15, width: '100%' }} />

            <div className="field">
              <label htmlFor="session-token">Bearer Access Token</label>
              <div className="input-with-btn">
                <input
                  id="session-token"
                  type={showToken ? 'text' : 'password'}
                  autoComplete="off"
                  className="input"
                  value={customerToken}
                  disabled={tokenLocked}
                  onChange={(event) => onCustomerTokenChange(event.target.value)}
                  placeholder="توکن معتبر مشتری را وارد کنید"
                />
                <button
                  type="button"
                  className="inset-btn"
                  onClick={() => setShowToken((current) => !current)}
                  aria-label={showToken ? 'مخفی کردن توکن' : 'نمایش توکن'}
                >
                  {showToken ? <IconEyeOff size={16} /> : <IconEye size={16} />}
                </button>
              </div>
              <span className="field-hint">
                تغییر توکن بلافاصله تاریخچه بارگذاری‌شده کاربر قبلی را پاک می‌کند.
              </span>
            </div>

            {hasToken && !tokenLocked && (
              <div>
                <button
                  type="button"
                  className="btn btn-secondary"
                  onClick={() => onCustomerTokenChange('')}
                >
                  پاک کردن توکن
                </button>
              </div>
            )}
          </div>
        </section>

        <section className="panel">
          <div className="panel-head">
            <div>
              <h2>سلامت سرویس S3</h2>
              <p>استعلام واقعی از اندپوینت‌های <span className="mono">/health</span> و <span className="mono">/ready</span></p>
            </div>
            <button type="button" className="btn btn-secondary btn-compact" onClick={onRefreshHealth}>
              <IconRefresh size={14} />
              <span>بررسی مجدد</span>
            </button>
          </div>

          <div className="panel-body">
            <div className="status-rows">
              <div className="status-row">
                <span className="status-row-label">
                  وضعیت زنده بودن (<span className="mono">/health</span>)
                </span>
                <span className="status-row-value">
                  <span className={`status-dot ${health.liveness}`} aria-hidden="true" />
                  {stateText(health.liveness)}
                </span>
              </div>
              <div className="status-row">
                <span className="status-row-label">
                  آمادگی DB و Kafka (<span className="mono">/ready</span>)
                </span>
                <span className="status-row-value">
                  <span className={`status-dot ${health.readiness}`} aria-hidden="true" />
                  {stateText(health.readiness)}
                </span>
              </div>
              <div className="status-row">
                <span className="status-row-label">آخرین بررسی</span>
                <span className="status-row-value">{health.checkedAt ?? 'هنوز بررسی نشده'}</span>
              </div>
            </div>
            <p className="field-hint" style={{ marginTop: '14px', marginBottom: 0 }}>
              {health.detail}
            </p>
          </div>
        </section>

        <section className="panel">
          <div className="panel-head">
            <div>
              <h2>پوسته ظاهری</h2>
              <p>انتخاب بین تم گرافیت تیره (پیش‌فرض) و تم روشن کاغذی.</p>
            </div>
          </div>
          <div className="panel-body">
            <div className="setting-choice" role="group" aria-label="انتخاب پوسته">
              <button
                type="button"
                className="choice-card"
                aria-pressed={theme === 'dark'}
                onClick={() => onSetTheme('dark')}
              >
                <strong>گرافیت تیره</strong>
                <span>ذغالی عمیق با تأکید کهربایی</span>
              </button>
              <button
                type="button"
                className="choice-card"
                aria-pressed={theme === 'light'}
                onClick={() => onSetTheme('light')}
              >
                <strong>کاغذ روشن</strong>
                <span>پس‌زمینه روشن با کنتراست بالا</span>
              </button>
            </div>
          </div>
        </section>

        <section className="panel">
          <div className="panel-head">
            <div>
              <h2>واحد نمایش مبلغ</h2>
              <p>فقط نحوه نمایش در رابط کاربری عوض می‌شود؛ مقدار API همیشه ریال است.</p>
            </div>
          </div>
          <div className="panel-body">
            <div className="setting-choice" role="group" aria-label="انتخاب واحد پول">
              <button
                type="button"
                className="choice-card"
                aria-pressed={currencyUnit === 'IRR'}
                onClick={() => onSetCurrencyUnit('IRR')}
              >
                <strong>ریال (IRR)</strong>
                <span>مطابق واحد رسمی API سرویس S3</span>
              </button>
              <button
                type="button"
                className="choice-card"
                aria-pressed={currencyUnit === 'IRT'}
                onClick={() => onSetCurrencyUnit('IRT')}
              >
                <strong>تومان</strong>
                <span>نمایش آسان‌تر (تقسیم بر ۱۰)</span>
              </button>
            </div>
          </div>
        </section>
      </div>
    </div>
  )
}
