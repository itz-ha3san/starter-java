import { useRef, useState, type CSSProperties, type MouseEvent } from 'react'
import type { ServiceHealth } from '../lib/health'
import { IconRefresh, IconSettings } from './Icons'

type InteractiveBankCardProps = {
  hasToken: boolean
  health: ServiceHealth
  onManageSession: () => void
  onRefreshHealth: () => void
}

function probeLabel(state: ServiceHealth['liveness']): string {
  if (state === 'online') return 'فعال'
  if (state === 'degraded') return 'ناپایدار'
  if (state === 'offline') return 'آفلاین'
  return 'بررسی...'
}

export default function InteractiveBankCard({
  hasToken,
  health,
  onManageSession,
  onRefreshHealth,
}: InteractiveBankCardProps) {
  const cardRef = useRef<HTMLDivElement | null>(null)
  const [state, setState] = useState({
    rx: 0,
    ry: 0,
    mx: 50,
    my: 30,
    bgx: 50,
    bgy: 50,
    active: false,
  })

  function handleMove(event: MouseEvent<HTMLDivElement>) {
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) return
    const rect = cardRef.current?.getBoundingClientRect()
    if (!rect) return
    const px = ((event.clientX - rect.left) / rect.width) * 100
    const py = ((event.clientY - rect.top) / rect.height) * 100
    setState({
      rx: -((py - 50) / 50) * 9,
      ry: ((px - 50) / 50) * 11,
      mx: px,
      my: py,
      bgx: 50 + px / 4 - 12.5,
      bgy: 50 + py / 3 - 16.67,
      active: true,
    })
  }

  function handleLeave() {
    setState({ rx: 0, ry: 0, mx: 50, my: 30, bgx: 50, bgy: 50, active: false })
  }

  const vars = {
    '--m-x': `${state.mx}%`,
    '--m-y': `${state.my}%`,
    '--bg-x': `${state.bgx}%`,
    '--bg-y': `${state.bgy}%`,
    transform: `perspective(720px) rotateX(${state.rx}deg) rotateY(${state.ry}deg)`,
  } as CSSProperties

  return (
    <div className="bank-card-stage">
      <div
        ref={cardRef}
        className={`bank-card-3d${state.active ? ' is-tilted' : ''}`}
        onMouseMove={handleMove}
        onMouseLeave={handleLeave}
        style={vars}
      >
        {/* Dual-layer holographic glare foil (Aceternity / 21st.dev GlareCard pattern) */}
        <div
          className="bank-card-glare"
          aria-hidden="true"
          style={{ opacity: state.active ? 1 : 0.35 }}
        />
        <div
          className="bank-card-foil"
          aria-hidden="true"
          style={{ opacity: state.active ? 0.55 : 0.14 }}
        />

        <div className="bank-card-top">
          <div className="bank-card-brand">
            <span className="bank-card-chip" aria-hidden="true" />
            <div>
              <strong>LabBank S3</strong>
              <span>Payment Orchestration</span>
            </div>
          </div>
          <span className={`bank-live-tag ${health.readiness}`}>
            <span className={`status-dot ${health.readiness}`} aria-hidden="true" />
            {probeLabel(health.readiness)}
          </span>
        </div>

        <div className="bank-card-metrics">
          <div className="bank-metric-row">
            <span>نشست S1</span>
            <strong>
              <span className={`status-dot ${hasToken ? 'online' : 'degraded'}`} aria-hidden="true" />
              {hasToken ? 'متصل' : 'نیازمند توکن'}
            </strong>
          </div>
          <div className="bank-metric-row">
            <span>سرویس <code className="mono" dir="ltr">/health</code></span>
            <strong>{probeLabel(health.liveness)}</strong>
          </div>
          <div className="bank-metric-row">
            <span>آمادگی <code className="mono" dir="ltr">/ready</code></span>
            <strong>{probeLabel(health.readiness)}</strong>
          </div>
        </div>

        <div className="bank-card-bottom">
          <button
            type="button"
            className="bank-card-action"
            onClick={onManageSession}
          >
            <IconSettings size={14} />
            <span>مدیریت نشست</span>
          </button>
          <button
            type="button"
            className="bank-card-action"
            onClick={onRefreshHealth}
          >
            <IconRefresh size={14} />
            <span>بررسی مجدد</span>
          </button>
        </div>
      </div>
    </div>
  )
}
