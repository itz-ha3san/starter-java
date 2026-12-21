import { useEffect, useId, useRef, useState } from 'react'
import {
  formatJalaliDisplay,
  gregorianToJalali,
  isSameJalali,
  JALALI_MONTHS,
  JALALI_WEEKDAYS_SHORT,
  jalaliMonthLength,
  jalaliMonthStartWeekday,
  jalaliToLocalIso,
  toPersianDigits,
  type JalaliDate,
} from '../lib/jalali'
import { IconArrowLeft, IconArrowRight, IconClose } from './Icons'

type JalaliDatePickerProps = {
  label: string
  value: string
  onChange: (localIso: string) => void
  placeholder?: string
  endOfDay?: boolean
}

export default function JalaliDatePicker({
  label,
  value,
  onChange,
  placeholder = 'انتخاب تاریخ شمسی',
  endOfDay = false,
}: JalaliDatePickerProps) {
  const id = useId()
  const rootRef = useRef<HTMLDivElement | null>(null)
  const [open, setOpen] = useState(false)

  const todayJalali = gregorianToJalali(new Date())
  const parsedValue = value ? new Date(value) : null
  const selectedJalali: JalaliDate | null =
    parsedValue && !Number.isNaN(parsedValue.getTime()) ? gregorianToJalali(parsedValue) : null

  const [viewYear, setViewYear] = useState(selectedJalali?.jy ?? todayJalali.jy)
  const [viewMonth, setViewMonth] = useState(selectedJalali?.jm ?? todayJalali.jm)

  useEffect(() => {
    if (!open) return

    function onClickOutside(event: MouseEvent) {
      if (rootRef.current && !rootRef.current.contains(event.target as Node)) {
        setOpen(false)
      }
    }

    function onKeyDown(event: KeyboardEvent) {
      if (event.key === 'Escape') {
        setOpen(false)
      }
    }

    document.addEventListener('mousedown', onClickOutside)
    document.addEventListener('keydown', onKeyDown)
    return () => {
      document.removeEventListener('mousedown', onClickOutside)
      document.removeEventListener('keydown', onKeyDown)
    }
  }, [open])

  function openCalendar() {
    if (selectedJalali) {
      setViewYear(selectedJalali.jy)
      setViewMonth(selectedJalali.jm)
    } else {
      setViewYear(todayJalali.jy)
      setViewMonth(todayJalali.jm)
    }
    setOpen((prev) => !prev)
  }

  function prevMonth() {
    if (viewMonth === 1) {
      setViewYear((y) => y - 1)
      setViewMonth(12)
    } else {
      setViewMonth((m) => m - 1)
    }
  }

  function nextMonth() {
    if (viewMonth === 12) {
      setViewYear((y) => y + 1)
      setViewMonth(1)
    } else {
      setViewMonth((m) => m + 1)
    }
  }

  function pickDay(jd: number) {
    onChange(jalaliToLocalIso(viewYear, viewMonth, jd, endOfDay))
    setOpen(false)
  }

  const startOffset = jalaliMonthStartWeekday(viewYear, viewMonth)
  const daysInMonth = jalaliMonthLength(viewYear, viewMonth)
  const cells: Array<number | null> = [
    ...Array.from({ length: startOffset }, () => null),
    ...Array.from({ length: daysInMonth }, (_, i) => i + 1),
  ]

  const displayText = formatJalaliDisplay(value)

  return (
    <div className="field jalali-picker" ref={rootRef}>
      <label htmlFor={id}>{label}</label>
      <div className="jalali-trigger-wrap">
        <button
          id={id}
          type="button"
          className={`jalali-trigger${displayText ? ' has-value' : ''}`}
          aria-expanded={open}
          aria-haspopup="dialog"
          onClick={openCalendar}
        >
          <span>{displayText || placeholder}</span>
          <span className="jalali-cal-glyph" aria-hidden="true">
            <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
              <rect x="3" y="4" width="18" height="17" rx="2.5" />
              <path d="M8 2.5v3M16 2.5v3M3 9.5h18" />
            </svg>
          </span>
        </button>

        {value && (
          <button
            type="button"
            className="jalali-clear-btn"
            aria-label={`پاک کردن ${label}`}
            onClick={() => onChange('')}
          >
            <IconClose size={13} />
          </button>
        )}
      </div>

      {open && (
        <div className="jalali-popover" role="dialog" aria-label={`تقویم شمسی ${label}`}>
          <div className="jalali-head">
            <button
              type="button"
              className="jalali-nav-btn"
              onClick={prevMonth}
              aria-label="ماه قبل"
            >
              <IconArrowRight size={15} />
            </button>

            <div className="jalali-title">
              <strong>{JALALI_MONTHS[viewMonth - 1]}</strong>
              <span>{toPersianDigits(viewYear)}</span>
            </div>

            <button
              type="button"
              className="jalali-nav-btn"
              onClick={nextMonth}
              aria-label="ماه بعد"
            >
              <IconArrowLeft size={15} />
            </button>
          </div>

          <div className="jalali-weekdays" aria-hidden="true">
            {JALALI_WEEKDAYS_SHORT.map((day) => (
              <span key={day}>{day}</span>
            ))}
          </div>

          <div className="jalali-days" role="grid">
            {cells.map((day, idx) => {
              if (day === null) {
                return <span key={`empty-${idx}`} className="jalali-day-empty" />
              }
              const candidate: JalaliDate = { jy: viewYear, jm: viewMonth, jd: day }
              const isSelected = isSameJalali(selectedJalali, candidate)
              const isToday = isSameJalali(todayJalali, candidate)
              return (
                <button
                  key={day}
                  type="button"
                  className={`jalali-day${isSelected ? ' selected' : ''}${isToday ? ' today' : ''}`}
                  aria-pressed={isSelected}
                  onClick={() => pickDay(day)}
                >
                  {toPersianDigits(day)}
                </button>
              )
            })}
          </div>

          <div className="jalali-footer">
            <button
              type="button"
              className="btn btn-ghost btn-compact"
              onClick={() => {
                onChange(jalaliToLocalIso(todayJalali.jy, todayJalali.jm, todayJalali.jd, endOfDay))
                setOpen(false)
              }}
            >
              امروز ({toPersianDigits(`${todayJalali.jm}/${todayJalali.jd}`)})
            </button>
            <button
              type="button"
              className="btn btn-ghost btn-compact"
              onClick={() => {
                onChange('')
                setOpen(false)
              }}
            >
              پاک کردن
            </button>
          </div>
        </div>
      )}
    </div>
  )
}
