import { useEffect, useMemo, useRef, useState } from 'react'
import type { AppRoute } from '../lib/router'
import type { CurrencyUnit } from '../lib/transfers'
import {
  IconHistory,
  IconHome,
  IconMoon,
  IconSend,
  IconSettings,
  IconSun,
  IconSwap,
  IconTrack,
} from './Icons'

type CommandPaletteProps = {
  open: boolean
  onClose: () => void
  onNavigate: (route: AppRoute) => void
  theme: 'dark' | 'light'
  onToggleTheme: () => void
  currencyUnit: CurrencyUnit
  onToggleCurrency: () => void
}

type CommandEntry = {
  id: string
  group: 'عملیات اصلی' | 'تنظیمات و ظاهر'
  label: string
  hint: string
  icon: typeof IconHome
  run: () => void
}

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const QUICK_TERMS = ['انتقال', 'تاریخچه', 'پیگیری', 'توکن', 'پوسته']

export default function CommandPalette({
  open,
  onClose,
  onNavigate,
  theme,
  onToggleTheme,
  currencyUnit,
  onToggleCurrency,
}: CommandPaletteProps) {
  const [query, setQuery] = useState('')
  const [activeIndex, setActiveIndex] = useState(0)
  const inputRef = useRef<HTMLInputElement | null>(null)

  useEffect(() => {
    if (!open) return
    setQuery('')
    setActiveIndex(0)
    const frame = window.requestAnimationFrame(() => inputRef.current?.focus())
    return () => window.cancelAnimationFrame(frame)
  }, [open])

  const entries = useMemo<CommandEntry[]>(() => {
    const base: CommandEntry[] = [
      { id: 'home', group: 'عملیات اصلی', label: 'رفتن به خانه', hint: 'نمای اصلی', icon: IconHome, run: () => onNavigate({ page: 'home' }) },
      { id: 'new', group: 'عملیات اصلی', label: 'شروع انتقال جدید', hint: 'ویزارد ۳ مرحله‌ای', icon: IconSend, run: () => onNavigate({ page: 'new' }) },
      { id: 'history', group: 'عملیات اصلی', label: 'مرور دفتر تاریخچه', hint: 'فهرست انتقال‌ها', icon: IconHistory, run: () => onNavigate({ page: 'history' }) },
      { id: 'track', group: 'عملیات اصلی', label: 'پیگیری و رسید انتقال', hint: 'جست‌وجو با UUID', icon: IconTrack, run: () => onNavigate({ page: 'track' }) },
      { id: 'session', group: 'تنظیمات و ظاهر', label: 'نشست S1 و وضعیت سرویس', hint: 'توکن و سلامت', icon: IconSettings, run: () => onNavigate({ page: 'session' }) },
      {
        id: 'theme',
        group: 'تنظیمات و ظاهر',
        label: theme === 'dark' ? 'تغییر به پوسته روشن' : 'تغییر به پوسته گرافیت تیره',
        hint: 'تنظیم ظاهر',
        icon: theme === 'dark' ? IconSun : IconMoon,
        run: onToggleTheme,
      },
      {
        id: 'currency',
        group: 'تنظیمات و ظاهر',
        label: currencyUnit === 'IRR' ? 'نمایش مبالغ به تومان' : 'نمایش مبالغ به ریال',
        hint: 'واحد نمایش',
        icon: IconSwap,
        run: onToggleCurrency,
      },
    ]

    const trimmed = query.trim()
    if (UUID_PATTERN.test(trimmed)) {
      return [
        {
          id: 'open-uuid',
          group: 'عملیات اصلی',
          label: `مشاهده رسید ${trimmed}`,
          hint: 'پرش مستقیم',
          icon: IconTrack,
          run: () => onNavigate({ page: 'track', transferId: trimmed }),
        },
        ...base,
      ]
    }

    if (!trimmed) return base
    const lower = trimmed.toLowerCase()
    return base.filter(
      (item) => item.label.toLowerCase().includes(lower) || item.hint.toLowerCase().includes(lower),
    )
  }, [query, onNavigate, theme, onToggleTheme, currencyUnit, onToggleCurrency])

  useEffect(() => {
    setActiveIndex(0)
  }, [entries.length])

  if (!open) return null

  function execute(entry: CommandEntry | undefined) {
    if (!entry) return
    entry.run()
    onClose()
  }

  const primary = entries.filter((item) => item.group === 'عملیات اصلی')
  const secondary = entries.filter((item) => item.group === 'تنظیمات و ظاهر')

  function renderItem(item: CommandEntry) {
    const idx = entries.indexOf(item)
    const Icon = item.icon
    return (
      <button
        key={item.id}
        type="button"
        role="option"
        aria-selected={idx === activeIndex}
        data-active={idx === activeIndex}
        className="cmd-item"
        onMouseEnter={() => setActiveIndex(idx)}
        onClick={() => execute(item)}
      >
        <span className="cmd-item-start">
          <Icon size={16} />
          <span>{item.label}</span>
        </span>
        <span className="cmd-hint">{item.hint}</span>
      </button>
    )
  }

  return (
    <div
      className="dialog-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label="پالت فرمان سریع"
      onClick={onClose}
    >
      <div className="dialog-card" onClick={(event) => event.stopPropagation()}>
        <div className="cmd-input-row">
          <IconTrack size={17} />
          <input
            ref={inputRef}
            className="cmd-input"
            value={query}
            onChange={(event) => setQuery(event.target.value)}
            placeholder="نام صفحه، فرمان، یا یک UUID بچسبانید..."
            onKeyDown={(event) => {
              if (event.key === 'Escape') {
                event.preventDefault()
                onClose()
              } else if (event.key === 'ArrowDown') {
                event.preventDefault()
                setActiveIndex((idx) => (idx + 1) % Math.max(entries.length, 1))
              } else if (event.key === 'ArrowUp') {
                event.preventDefault()
                setActiveIndex((idx) => (idx - 1 + Math.max(entries.length, 1)) % Math.max(entries.length, 1))
              } else if (event.key === 'Enter') {
                event.preventDefault()
                execute(entries[activeIndex])
              }
            }}
          />
          <span className="kbd">Esc</span>
        </div>

        <div className="cmd-chips" aria-label="جست‌وجوهای سریع">
          {QUICK_TERMS.map((term) => (
            <button
              key={term}
              type="button"
              className="cmd-chip"
              onClick={() => {
                setQuery(term)
                inputRef.current?.focus()
              }}
            >
              {term}
            </button>
          ))}
        </div>

        <div className="cmd-list" role="listbox">
          {entries.length === 0 ? (
            <div className="empty-state" style={{ border: 0, padding: '24px' }}>
              <p>موردی با این عبارت پیدا نشد.</p>
            </div>
          ) : (
            <>
              {primary.length > 0 && (
                <>
                  <div className="cmd-group-label">عملیات اصلی</div>
                  {primary.map(renderItem)}
                </>
              )}
              {secondary.length > 0 && (
                <>
                  <div className="cmd-group-label">تنظیمات و ظاهر</div>
                  {secondary.map(renderItem)}
                </>
              )}
            </>
          )}
        </div>

        <div className="cmd-footer">
          <div className="cmd-footer-keys">
            <span className="cmd-footer-item">
              <span className="kbd">↑↓</span>
              <span>حرکت</span>
            </span>
            <span className="cmd-footer-item">
              <span className="kbd">↵</span>
              <span>بازکردن</span>
            </span>
          </div>
          <span>جست‌وجوی مستقیم UUID پشتیبانی می‌شود</span>
        </div>
      </div>
    </div>
  )
}
