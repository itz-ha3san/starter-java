export type Transfer = {
  id: string
  source_account_number?: string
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

export type StatusTone = 'success' | 'info' | 'warning' | 'danger' | 'neutral'
export type CurrencyUnit = 'IRR' | 'IRT'

export type SagaStageState = 'done' | 'active' | 'waiting' | 'failed' | 'pending'

export type SagaStep = {
  id: string
  title: string
  subtitle: string
  state: SagaStageState
}

export const STATUS_OPTIONS = [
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
] as const

export const STATUS_LABELS: Record<string, string> = {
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

export const STATUS_TONES: Record<string, StatusTone> = {
  PENDING: 'neutral',
  RISK_CHECKING: 'info',
  RISK_APPROVED: 'info',
  RISK_REJECTED: 'danger',
  RISK_MANUAL_REVIEW: 'warning',
  HOLDING: 'info',
  HOLD_FAILED: 'danger',
  FUNDS_RESERVED: 'info',
  EXECUTING: 'info',
  CLEARING: 'info',
  COMPENSATING: 'warning',
  SETTLED: 'success',
  FAILED: 'danger',
  REVERSED: 'neutral',
}

export type StatusFilterChip = {
  id: string
  label: string
  statuses: string[]
}

export const STATUS_FILTER_CHIPS: StatusFilterChip[] = [
  { id: 'all', label: 'همه', statuses: [] },
  { id: 'settled', label: 'موفق', statuses: ['SETTLED'] },
  { id: 'review', label: 'نیازمند بررسی', statuses: ['RISK_MANUAL_REVIEW', 'COMPENSATING'] },
  {
    id: 'active',
    label: 'در جریان',
    statuses: ['PENDING', 'RISK_CHECKING', 'RISK_APPROVED', 'HOLDING', 'FUNDS_RESERVED', 'EXECUTING', 'CLEARING'],
  },
  { id: 'failed', label: 'ناموفق و ردشده', statuses: ['RISK_REJECTED', 'HOLD_FAILED', 'FAILED', 'REVERSED'] },
]

export function getStatusLabel(status: string): string {
  return STATUS_LABELS[status] ?? status
}

export function getStatusTone(status: string): StatusTone {
  return STATUS_TONES[status] ?? 'neutral'
}

export function formatProblemDetails(error: unknown, fallback: string): string {
  const problem = error as {
    code?: string
    title?: string
    detail?: string
  }

  return [problem.code, problem.title, problem.detail].filter(Boolean).join(' : ') || fallback
}

export function formatRialAmount(value: number): string {
  return Number.isFinite(value) ? value.toLocaleString('fa-IR') : '۰'
}

export function formatMoney(amountRial: number, unit: CurrencyUnit): { value: string; label: string } {
  if (!Number.isFinite(amountRial)) {
    return { value: '۰', label: unit === 'IRT' ? 'تومان' : 'ریال' }
  }
  if (unit === 'IRT') {
    const toman = amountRial / 10
    const formatted = Number.isInteger(toman)
      ? toman.toLocaleString('fa-IR')
      : toman.toLocaleString('fa-IR', { maximumFractionDigits: 1 })
    return { value: formatted, label: 'تومان' }
  }
  return { value: amountRial.toLocaleString('fa-IR'), label: 'ریال' }
}

export function formatDateTimeFa(value: string): string {
  const date = new Date(value)
  return Number.isNaN(date.getTime())
    ? value
    : date.toLocaleString('fa-IR', {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
      })
}

export function formatShebaProgress(value: string): { count: number; valid: boolean } {
  const normalized = value.trim().toUpperCase()
  const valid = /^IR[0-9]{24}$/.test(normalized)
  const digits = normalized.startsWith('IR')
    ? normalized.slice(2).replace(/\D/g, '')
    : normalized.replace(/\D/g, '')
  return { count: digits.length, valid }
}

export function formatShebaGrouped(value: string): string {
  const clean = value.replace(/\s+/g, '').toUpperCase()
  return clean.replace(/(.{4})(?=.)/g, '$1 ')
}

// Clearly labeled local sample rows used only when the user enables Demo Preview mode.
export const DEMO_TRANSFERS: Transfer[] = [
  {
    id: '0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a01',
    source_account_number: '001200456789',
    dest_account_number: '001200987654',
    amount: 25000000,
    currency: 'IRR',
    status: 'SETTLED',
    is_internal: true,
    description: '[داده نمونه] تسویه صورت‌حساب',
    idempotency_key: 'demo-idem-0001',
    created_at: '2026-12-20T09:15:00Z',
    updated_at: '2026-12-20T09:15:18Z',
  },
  {
    id: '0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a02',
    source_account_number: '001200456789',
    dest_iban: 'IR430120000000000000000001',
    amount: 185000000,
    currency: 'IRR',
    status: 'RISK_MANUAL_REVIEW',
    is_internal: false,
    description: '[داده نمونه] انتقال بین‌بانکی نیازمند بررسی',
    idempotency_key: 'demo-idem-0002',
    created_at: '2026-12-20T11:40:00Z',
    updated_at: '2026-12-20T11:40:04Z',
  },
  {
    id: '0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a03',
    source_account_number: '001200456789',
    dest_iban: 'IR620170000000000000000009',
    amount: 42000000,
    currency: 'IRR',
    status: 'CLEARING',
    is_internal: false,
    description: '[داده نمونه] پرداخت اجاره دفتر',
    idempotency_key: 'demo-idem-0003',
    created_at: '2026-12-20T14:22:00Z',
    updated_at: '2026-12-20T14:22:41Z',
  },
  {
    id: '0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a04',
    source_account_number: '001200456789',
    dest_account_number: '001200555111',
    amount: 12000000,
    currency: 'IRR',
    status: 'HOLD_FAILED',
    is_internal: true,
    description: '[داده نمونه] عدم موفقیت رزرو وجه',
    idempotency_key: 'demo-idem-0004',
    created_at: '2026-12-19T18:05:00Z',
    updated_at: '2026-12-19T18:05:09Z',
  },
  {
    id: '0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a05',
    source_account_number: '001200456789',
    dest_iban: 'IR180560000000000000000044',
    amount: 8750000,
    currency: 'IRR',
    status: 'REVERSED',
    is_internal: false,
    description: '[داده نمونه] برگشت وجه به حساب مبدأ',
    idempotency_key: 'demo-idem-0005',
    created_at: '2026-12-18T16:30:00Z',
    updated_at: '2026-12-18T16:34:12Z',
  },
]

export function buildSagaSteps(status: string, isInternal: boolean): SagaStep[] {
  const settleSubtitle = isInternal ? 'ثبت داخلی در دفتر کل S2' : 'تسویه بین‌بانکی با سرویس S5'

  const states: Record<string, SagaStageState[]> = {
    PENDING: ['active', 'pending', 'pending', 'pending', 'pending'],
    RISK_CHECKING: ['done', 'active', 'pending', 'pending', 'pending'],
    RISK_MANUAL_REVIEW: ['done', 'waiting', 'pending', 'pending', 'pending'],
    RISK_APPROVED: ['done', 'done', 'pending', 'pending', 'pending'],
    RISK_REJECTED: ['done', 'failed', 'pending', 'pending', 'failed'],
    HOLDING: ['done', 'done', 'active', 'pending', 'pending'],
    HOLD_FAILED: ['done', 'done', 'failed', 'pending', 'failed'],
    FUNDS_RESERVED: ['done', 'done', 'done', 'pending', 'pending'],
    EXECUTING: ['done', 'done', 'done', 'active', 'pending'],
    CLEARING: ['done', 'done', 'done', 'active', 'pending'],
    COMPENSATING: ['done', 'done', 'waiting', 'failed', 'waiting'],
    SETTLED: ['done', 'done', 'done', 'done', 'done'],
    FAILED: ['done', 'done', 'done', 'failed', 'failed'],
    REVERSED: ['done', 'done', 'done', 'waiting', 'neutral' as SagaStageState],
  }

  const row = states[status] ?? ['done', 'pending', 'pending', 'pending', 'pending']
  const finalSubtitle =
    status === 'SETTLED'
      ? 'انتقال با موفقیت نهایی شد'
      : status === 'REVERSED'
        ? 'مبلغ به حساب مبدأ برگشت داده شد'
        : status === 'COMPENSATING'
          ? 'در حال آزادسازی یا جبران وجه'
          : row[4] === 'failed'
            ? `متوقف‌شده در وضعیت ${getStatusLabel(status)}`
            : 'در انتظار تکمیل مراحل قبلی'

  return [
    {
      id: 'received',
      title: 'ثبت درخواست',
      subtitle: 'احراز مالکیت S1 و ذخیره یکتا با Idempotency-Key',
      state: row[0] === ('neutral' as SagaStageState) ? 'done' : row[0],
    },
    {
      id: 'risk',
      title: 'ارزیابی ریسک (S4)',
      subtitle:
        status === 'RISK_MANUAL_REVIEW'
          ? 'در انتظار تصمیم انسانی سرویس ریسک'
          : status === 'RISK_REJECTED'
            ? 'ردشده توسط کنترل ریسک'
            : 'بررسی خودکار ریسک انتقال',
      state: row[1],
    },
    {
      id: 'hold',
      title: 'رزرو وجه (S2)',
      subtitle: status === 'HOLD_FAILED' ? 'بلوکه‌سازی مبلغ ناموفق بود' : 'نگهداری امن مبلغ در دفتر کل',
      state: row[2],
    },
    {
      id: 'settle',
      title: isInternal ? 'انتقال داخلی' : 'تسویه خارجی (S5)',
      subtitle: settleSubtitle,
      state: row[3],
    },
    {
      id: 'final',
      title: 'وضعیت نهایی',
      subtitle: finalSubtitle,
      state: status === 'REVERSED' ? 'waiting' : row[4],
    },
  ]
}
