import { useRef, useState, type MouseEvent } from 'react'

const MATRIX_CHARS = 'ABCDEF0123456789IRXY-S3-S1-S2-S4-S5'

function generateMatrix(length = 420): string {
  let out = ''
  for (let i = 0; i < length; i += 1) {
    out += MATRIX_CHARS[Math.floor(Math.random() * MATRIX_CHARS.length)]
  }
  return out
}

type EvervaultCardProps = {
  title: string
  subtitle: string
  activeLabel: string
}

export default function EvervaultCard({ title, subtitle, activeLabel }: EvervaultCardProps) {
  const boxRef = useRef<HTMLDivElement | null>(null)
  const [pos, setPos] = useState({ x: 140, y: 70, hovered: false })
  const [matrix, setMatrix] = useState(() => generateMatrix())

  function handleMove(event: MouseEvent<HTMLDivElement>) {
    const rect = boxRef.current?.getBoundingClientRect()
    if (!rect) return
    setPos({
      x: event.clientX - rect.left,
      y: event.clientY - rect.top,
      hovered: true,
    })
    setMatrix(generateMatrix())
  }

  function handleLeave() {
    setPos((prev) => ({ ...prev, hovered: false }))
  }

  const maskValue = `radial-gradient(190px at ${pos.x}px ${pos.y}px, white, transparent)`

  return (
    <div
      ref={boxRef}
      className="evervault-frame"
      onMouseMove={handleMove}
      onMouseLeave={handleLeave}
    >
      <span className="crosshair tl" aria-hidden="true">+</span>
      <span className="crosshair tr" aria-hidden="true">+</span>
      <span className="crosshair bl" aria-hidden="true">+</span>
      <span className="crosshair br" aria-hidden="true">+</span>

      <div
        className="evervault-gradient"
        style={{
          opacity: pos.hovered ? 0.92 : 0,
          maskImage: maskValue,
          WebkitMaskImage: maskValue,
        }}
        aria-hidden="true"
      />
      <div
        className="evervault-matrix"
        style={{
          opacity: pos.hovered ? 0.85 : 0.14,
          maskImage: maskValue,
          WebkitMaskImage: maskValue,
        }}
        aria-hidden="true"
      >
        {matrix}
      </div>

      <div className="evervault-content">
        <span className="evervault-pill">{activeLabel}</span>
        <strong>{title}</strong>
        <p>{subtitle}</p>
      </div>
    </div>
  )
}
