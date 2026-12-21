import { useState, type FormEvent } from 'react'
import {
  formatMoney,
  formatShebaGrouped,
  formatShebaProgress,
  type CurrencyUnit,
} from '../lib/transfers'
import {
  IconAlert,
  IconArrowLeft,
  IconArrowRight,
  IconCheck,
  IconEye,
  IconEyeOff,
  IconSwap,
} from '../components/Icons'

type NewTransferPageProps = {
  customerToken: string
  onCustomerTokenChange: (value: string) => void
  currencyUnit: CurrencyUnit
  onToggleCurrency: () => void
  sourceAccount: string
  setSourceAccount: (v: string) => void
  sourceSheba: string
  setSourceSheba: (v: string) => void
  destAccount: string
  setDestAccount: (v: string) => void
  destinationSheba: string
  setDestinationSheba: (v: string) => void
  destIban: string
  setDestIban: (v: string) => void
  amount: string
  setAmount: (v: string) => void
  description: string
  setDescription: (v: string) => void
  isExternal: boolean
  setIsExternal: (v: boolean) => void
  idempotencyKey: string
  loading: boolean
  error: string
  message: string
  unknownOutcome: boolean
  completed: boolean
  onSubmitTransfer: () => void
  onStartNew: () => void
  onClearFeedback: () => void
  onOpenReceipt: () => void
}

const PRESET_RIALS = [1_000_000, 2_500_000, 5_000_000, 10_000_000]

export default function NewTransferPage(props: NewTransferPageProps) {
  const [step, setStep] = useState<1 | 2 | 3>(props.unknownOutcome || props.completed ? 3 : 1)
  const [localError, setLocalError] = useState('')
  const [showToken, setShowToken] = useState(false)

  const formLocked = props.unknownOutcome || props.completed
  const activeStep: 1 | 2 | 3 = formLocked ? 3 : step

  const srcShebaInfo = formatShebaProgress(props.sourceSheba)
  const dstShebaInfo = formatShebaProgress(props.isExternal ? props.destIban : props.destinationSheba)
  const parsedAmount = Number(props.amount)
  const amountValid = Number.isSafeInteger(parsedAmount) && parsedAmount > 0

  const primaryMoney = formatMoney(amountValid ? parsedAmount : 0, props.currencyUnit)
  const secondaryUnit: CurrencyUnit = props.currencyUnit === 'IRR' ? 'IRT' : 'IRR'
  const secondaryMoney = formatMoney(amountValid ? parsedAmount : 0, secondaryUnit)
  const formattedRawAmount = props.amount.replace(/\D/g, '').replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  const hasToken = Boolean(props.customerToken.trim())

  function validateStep1(): string {
    if (!/^[0-9]{10,12}$/.test(props.sourceAccount)) {
      return 'شماره حساب مبدأ باید ۱۰ تا ۱۲ رقم باشد.'
    }
    if (!/^IR[0-9]{24}$/.test(props.sourceSheba)) {
      return 'شبای مبدأ باید با IR شروع شود و ۲۴ رقم داشته باشد.'
    }
    if (props.isExternal) {
      if (!/^IR[0-9]{24}$/.test(props.destIban)) {
        return 'شبای مقصد باید با IR شروع شود و ۲۴ رقم داشته باشد.'
      }
    } else {
      if (!/^[0-9]{10,12}$/.test(props.destAccount)) {
        return 'شماره حساب مقصد باید ۱۰ تا ۱۲ رقم باشد.'
      }
      if (!/^IR[0-9]{24}$/.test(props.destinationSheba)) {
        return 'شبای مقصد باید با IR شروع شود و ۲۴ رقم داشته باشد.'
      }
      if (props.sourceAccount === props.destAccount) {
        return 'حساب مبدأ و مقصد نمی‌توانند یکسان باشند.'
      }
    }
    return ''
  }

  function validateStep2(): string {
    if (!amountValid) {
      return 'مبلغ باید عدد صحیح مثبت و برحسب ریال باشد.'
    }
    return ''
  }

  function goNext() {
    props.onClearFeedback()
    if (activeStep === 1) {
      const err = validateStep1()
      if (err) {
        setLocalError(err)
        return
      }
      setLocalError('')
      setStep(2)
    } else if (activeStep === 2) {
      const err = validateStep2()
      if (err) {
        setLocalError(err)
        return
      }
      setLocalError('')
      setStep(3)
    }
  }

  function goToStep(target: 1 | 2 | 3) {
    if (formLocked) return
    setLocalError('')
    props.onClearFeedback()
    if (target === 1) {
      setStep(1)
    } else if (target === 2) {
      const err1 = validateStep1()
      if (err1) {
        setLocalError(err1)
        return
      }
      setStep(2)
    } else {
      const err1 = validateStep1()
      if (err1) {
        setLocalError(err1)
        setStep(1)
        return
      }
      const err2 = validateStep2()
      if (err2) {
        setLocalError(err2)
        setStep(2)
        return
      }
      setStep(3)
    }
  }

  function handleFormSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (activeStep < 3) {
      goNext()
      return
    }
    setLocalError('')
    props.onSubmitTransfer()
  }

  const displayedError = localError || props.error

  return (
    <div className="wizard-wrap">
      <header className="page-header">
        <div>
          <h1>انتقال جدید</h1>
          <p>در سه گام کوتاه اطلاعات را بررسی کنید و انتقال را با کلید یکتای Idempotency ثبت کنید.</p>
        </div>
      </header>

      <div className="stepper" role="group" aria-label="مراحل ثبت انتقال">
        <button
          type="button"
          className={`step-btn ${activeStep === 1 ? 'active' : activeStep > 1 ? 'done' : ''}`}
          aria-current={activeStep === 1 ? 'step' : undefined}
          disabled={formLocked}
          onClick={() => goToStep(1)}
        >
          <span className="step-num">{activeStep > 1 ? <IconCheck size={14} /> : '۱'}</span>
          <span>مسیر و حساب‌ها</span>
        </button>

        <button
          type="button"
          className={`step-btn ${activeStep === 2 ? 'active' : activeStep > 2 ? 'done' : ''}`}
          aria-current={activeStep === 2 ? 'step' : undefined}
          disabled={formLocked}
          onClick={() => goToStep(2)}
        >
          <span className="step-num">{activeStep > 2 ? <IconCheck size={14} /> : '۲'}</span>
          <span>مبلغ و شرح</span>
        </button>

        <button
          type="button"
          className={`step-btn ${activeStep === 3 ? 'active' : ''}`}
          aria-current={activeStep === 3 ? 'step' : undefined}
          disabled={formLocked}
          onClick={() => goToStep(3)}
        >
          <span className="step-num">۳</span>
          <span>بازبینی و ارسال</span>
        </button>
      </div>

      {!hasToken && activeStep < 3 && (
        <div className="alert alert-warning" role="status">
          <IconAlert size={16} />
          <p>توکن مشتری S1 هنوز وارد نشده است؛ در گام نهایی یا از بخش «نشست و سیستم» می‌توانید آن را وارد کنید.</p>
        </div>
      )}

      {displayedError && (
        <div className="alert alert-danger" role="alert">
          <IconAlert size={18} />
          <p>{displayedError}</p>
        </div>
      )}

      {props.message && !displayedError && (
        <div className={`alert ${props.unknownOutcome ? 'alert-warning' : 'alert-success'}`} role="status">
          {props.unknownOutcome ? <IconAlert size={18} /> : <IconCheck size={18} />}
          <div>
            <p>{props.message}</p>
            {props.unknownOutcome && (
              <small>درخواست مجدد با همان Idempotency-Key و همان اطلاعات ارسال می‌شود.</small>
            )}
          </div>
        </div>
      )}

      <form className="panel" onSubmit={handleFormSubmit} noValidate>
        {activeStep === 1 && (
          <div key="step-1" className="wizard-step-body">
            <div className="panel-head">
              <div>
                <h2>انتخاب مسیر و حساب‌ها</h2>
                <p>مقادیر پیش‌فرض فقط نمونه تست محلی هستند و پیش از ادامه قابل تغییرند.</p>
              </div>
            </div>

            <div className="panel-body form-stack">
              <div className="segmented" role="group" aria-label="نوع انتقال">
                <button
                  type="button"
                  className="segment-btn"
                  aria-pressed={!props.isExternal}
                  onClick={() => props.setIsExternal(false)}
                >
                  <IconSwap size={15} />
                  <span>انتقال داخلی (حساب به حساب)</span>
                </button>
                <button
                  type="button"
                  className="segment-btn"
                  aria-pressed={props.isExternal}
                  onClick={() => props.setIsExternal(true)}
                >
                  <span>انتقال خارجی (فقط شبا)</span>
                </button>
              </div>

              <div className="form-grid">
                <div className="field">
                  <label htmlFor="w-src-account">شماره حساب مبدأ</label>
                  <input
                    id="w-src-account"
                    className="input input-ltr"
                    value={props.sourceAccount}
                    onChange={(event) => props.setSourceAccount(event.target.value)}
                    inputMode="numeric"
                    placeholder="۱۰ تا ۱۲ رقم"
                  />
                </div>

                <div className="field">
                  <div className="field-label-row">
                    <label htmlFor="w-src-sheba">شبای مبدأ</label>
                    <span className={`field-meta ${srcShebaInfo.valid ? 'valid' : ''}`}>
                      {srcShebaInfo.count.toLocaleString('fa-IR')} / ۲۴
                    </span>
                  </div>
                  <input
                    id="w-src-sheba"
                    className="input input-ltr"
                    value={props.sourceSheba}
                    onChange={(event) => props.setSourceSheba(event.target.value.toUpperCase())}
                    maxLength={26}
                    placeholder="IR + 24 رقم"
                  />
                </div>

                {props.isExternal ? (
                  <div className="field field-full">
                    <div className="field-label-row">
                      <label htmlFor="w-dest-iban">شبای مقصد (IBAN)</label>
                      <span className={`field-meta ${dstShebaInfo.valid ? 'valid' : ''}`}>
                        {dstShebaInfo.count.toLocaleString('fa-IR')} / ۲۴
                      </span>
                    </div>
                    <input
                      id="w-dest-iban"
                      className="input input-ltr"
                      value={props.destIban}
                      onChange={(event) => props.setDestIban(event.target.value.toUpperCase())}
                      maxLength={26}
                      placeholder="IR + 24 رقم"
                    />
                    <span className="field-hint">برای انتقال بین‌بانکی وارد کردن شبای ۲۶ کاراکتری کافی است.</span>
                  </div>
                ) : (
                  <>
                    <div className="field">
                      <label htmlFor="w-dest-account">شماره حساب مقصد</label>
                      <input
                        id="w-dest-account"
                        className="input input-ltr"
                        value={props.destAccount}
                        onChange={(event) => props.setDestAccount(event.target.value)}
                        inputMode="numeric"
                        placeholder="۱۰ تا ۱۲ رقم"
                      />
                    </div>

                    <div className="field">
                      <div className="field-label-row">
                        <label htmlFor="w-dest-sheba">شبای مقصد</label>
                        <span className={`field-meta ${dstShebaInfo.valid ? 'valid' : ''}`}>
                          {dstShebaInfo.count.toLocaleString('fa-IR')} / ۲۴
                        </span>
                      </div>
                      <input
                        id="w-dest-sheba"
                        className="input input-ltr"
                        value={props.destinationSheba}
                        onChange={(event) => props.setDestinationSheba(event.target.value.toUpperCase())}
                        maxLength={26}
                        placeholder="IR + 24 رقم"
                      />
                    </div>
                  </>
                )}
              </div>

              <div className="wizard-footer">
                <span className="field-hint">گام ۱ از ۳</span>
                <button type="submit" className="btn btn-primary">
                  <span>ادامه به مبلغ</span>
                  <IconArrowLeft size={16} />
                </button>
              </div>
            </div>
          </div>
        )}

        {activeStep === 2 && (
          <div key="step-2" className="wizard-step-body">
            <div className="panel-head">
              <div>
                <h2>تعیین مبلغ و شرح</h2>
                <p>مبلغ ارسالی به API همیشه برحسب ریال (IRR) ثبت می‌شود.</p>
              </div>
              <button
                type="button"
                className="btn btn-secondary btn-compact"
                onClick={props.onToggleCurrency}
              >
                <IconSwap size={14} />
                <span>نمایش: {props.currencyUnit === 'IRR' ? 'ریال' : 'تومان'}</span>
              </button>
            </div>

            <div className="panel-body form-stack">
              <div className="field">
                <label htmlFor="w-amount">مبلغ (ریال)</label>
                <div className="amount-hero-box">
                  <input
                    id="w-amount"
                    type="text"
                    inputMode="numeric"
                    className="amount-hero-input"
                    value={formattedRawAmount}
                    onChange={(event) => {
                      const digits = event.target.value.replace(/[^\d۰-۹]/g, '').replace(/[۰-۹]/g, (d) =>
                        String('۰۱۲۳۴۵۶۷۸۹'.indexOf(d)),
                      )
                      props.setAmount(digits)
                    }}
                    placeholder="2,500,000"
                  />
                  <span className="amount-hero-addon">IRR · ریال</span>
                </div>
                {amountValid && (
                  <div className="equivalent-banner">
                    معادل: {primaryMoney.value} {primaryMoney.label} ({secondaryMoney.value} {secondaryMoney.label})
                  </div>
                )}
              </div>

              <div className="preset-row" aria-label="مبالغ پیشنهادی تست">
                {PRESET_RIALS.map((preset) => (
                  <button
                    key={preset}
                    type="button"
                    className="preset-chip"
                    onClick={() => props.setAmount(String(preset))}
                  >
                    {formatMoney(preset, props.currencyUnit).value}{' '}
                    {formatMoney(preset, props.currencyUnit).label}
                  </button>
                ))}
              </div>

              <div className="field">
                <div className="field-label-row">
                  <label htmlFor="w-description">توضیحات (اختیاری)</label>
                  <span className="field-meta">
                    {props.description.length.toLocaleString('fa-IR')} / ۲۵۶
                  </span>
                </div>
                <input
                  id="w-description"
                  className="input"
                  maxLength={256}
                  value={props.description}
                  onChange={(event) => props.setDescription(event.target.value)}
                  placeholder="مثلاً تسویه فاکتور یا پرداخت اجاره"
                />
              </div>

              <div className="wizard-footer">
                <button type="button" className="btn btn-secondary" onClick={() => goToStep(1)}>
                  <IconArrowRight size={16} />
                  <span>مرحله قبل</span>
                </button>
                <button type="submit" className="btn btn-primary">
                  <span>بازبینی نهایی</span>
                  <IconArrowLeft size={16} />
                </button>
              </div>
            </div>
          </div>
        )}

        {activeStep === 3 && (
          <div key="step-3" className="wizard-step-body">
            <div className="panel-head">
              <div>
                <h2>{props.unknownOutcome ? 'بازیابی درخواست نامشخص' : 'بازبینی و ارسال نهایی'}</h2>
                <p>پیش از ارسال، مسیر و مبلغ انتقال را تأیید کنید.</p>
              </div>
            </div>

            <div className="panel-body form-stack">
              <div className="receipt-hero">
                <span>مبلغ قابل ارسال</span>
                <strong>
                  {primaryMoney.value} {primaryMoney.label}
                </strong>
                <small>
                  {secondaryMoney.value} {secondaryMoney.label} · کد ارز: IRR
                </small>
              </div>

              <dl className="dl-list">
                <div className="dl-row">
                  <dt>نوع انتقال</dt>
                  <dd>{props.isExternal ? 'خارجی (شبا)' : 'داخلی (حساب به حساب)'}</dd>
                </div>
                <div className="dl-row">
                  <dt>حساب مبدأ</dt>
                  <dd className="mono">{props.sourceAccount}</dd>
                </div>
                <div className="dl-row">
                  <dt>شبای مبدأ</dt>
                  <dd className="mono">{formatShebaGrouped(props.sourceSheba)}</dd>
                </div>
                {!props.isExternal && (
                  <div className="dl-row">
                    <dt>حساب مقصد</dt>
                    <dd className="mono">{props.destAccount}</dd>
                  </div>
                )}
                <div className="dl-row">
                  <dt>شبای مقصد</dt>
                  <dd className="mono">
                    {formatShebaGrouped(props.isExternal ? props.destIban : props.destinationSheba)}
                  </dd>
                </div>
                {props.description.trim() && (
                  <div className="dl-row">
                    <dt>شرح</dt>
                    <dd>{props.description.trim()}</dd>
                  </div>
                )}
                <div className="dl-row">
                  <dt>کلید یکتا (Idempotency)</dt>
                  <dd className="mono">{props.idempotencyKey}</dd>
                </div>
              </dl>

              <div className="field">
                <label htmlFor="w-token">توکن دسترسی مشتری S1</label>
                <div className="input-with-btn">
                  <input
                    id="w-token"
                    type={showToken ? 'text' : 'password'}
                    autoComplete="off"
                    className="input"
                    value={props.customerToken}
                    disabled={props.completed || props.loading}
                    onChange={(event) => props.onCustomerTokenChange(event.target.value)}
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
                  توکن هرگز در مرورگر ذخیره نمی‌شود. در صورت انقضای توکن پس از خطای نامشخص، توکن تازه همان حساب را وارد کنید.
                </span>
              </div>

              <div className="wizard-footer">
                {!formLocked ? (
                  <button type="button" className="btn btn-secondary" onClick={() => goToStep(2)}>
                    <IconArrowRight size={16} />
                    <span>ویرایش مبلغ</span>
                  </button>
                ) : (
                  <span className="field-hint">
                    {props.completed ? 'ثبت با موفقیت انجام شد.' : 'برای جلوگیری از انتقال تکراری، فرم قفل است.'}
                  </span>
                )}

                <div style={{ display: 'flex', gap: '8px', flexWrap: 'wrap' }}>
                  {props.completed && (
                    <>
                      <button type="button" className="btn btn-secondary" onClick={props.onOpenReceipt}>
                        مشاهده رسید
                      </button>
                      <button
                        type="button"
                        className="btn btn-primary"
                        onClick={() => {
                          props.onStartNew()
                          setStep(1)
                        }}
                      >
                        شروع انتقال جدید
                      </button>
                    </>
                  )}
                  {!props.completed && (
                    <button type="submit" className="btn btn-primary" disabled={props.loading}>
                      {props.loading
                        ? 'در حال ارسال...'
                        : props.unknownOutcome
                          ? 'تلاش مجدد با همان درخواست'
                          : 'ایجاد انتقال'}
                    </button>
                  )}
                </div>
              </div>
            </div>
          </div>
        )}
      </form>
    </div>
  )
}
