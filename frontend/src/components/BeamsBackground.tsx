import { useEffect, useRef } from 'react'

type Beam = {
  x: number
  y: number
  width: number
  length: number
  angle: number
  speed: number
  opacity: number
  hue: number
  pulse: number
  pulseSpeed: number
}

function createBeam(width: number, height: number, isDark: boolean): Beam {
  const angle = -34 + Math.random() * 10
  // Dark mode mixes warm amber-gold and deep slate-blue beams; Light mode stays airy sky/cobalt.
  const hue = isDark
    ? Math.random() > 0.48
      ? 34 + Math.random() * 16
      : 198 + Math.random() * 24
    : 208 + Math.random() * 28

  return {
    x: Math.random() * width * 1.4 - width * 0.2,
    y: Math.random() * height * 1.4 - height * 0.2,
    width: 48 + Math.random() * 90,
    length: height * 2.2,
    angle,
    speed: 0.35 + Math.random() * 0.65,
    opacity: isDark ? 0.1 + Math.random() * 0.1 : 0.06 + Math.random() * 0.07,
    hue,
    pulse: Math.random() * Math.PI * 2,
    pulseSpeed: 0.012 + Math.random() * 0.018,
  }
}

export default function BeamsBackground({ theme }: { theme: 'dark' | 'light' }) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null)

  useEffect(() => {
    const canvas = canvasRef.current
    if (!canvas) return
    const ctx = canvas.getContext('2d')
    if (!ctx) return

    const isDark = theme === 'dark'
    const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    const beamCount = 16
    let beams: Beam[] = []
    let frameId = 0

    const resize = () => {
      const dpr = Math.min(window.devicePixelRatio || 1, 2)
      const w = window.innerWidth
      const h = window.innerHeight
      canvas.width = w * dpr
      canvas.height = h * dpr
      canvas.style.width = `${w}px`
      canvas.style.height = `${h}px`
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
      beams = Array.from({ length: beamCount }, () => createBeam(w, h, isDark))
    }

    const drawBeam = (beam: Beam) => {
      ctx.save()
      ctx.translate(beam.x, beam.y)
      ctx.rotate((beam.angle * Math.PI) / 180)

      const pulsingOpacity = beam.opacity * (0.78 + Math.sin(beam.pulse) * 0.22)
      const sat = isDark ? '88%' : '82%'
      const light = isDark ? '62%' : '56%'

      const gradient = ctx.createLinearGradient(0, 0, 0, beam.length)
      gradient.addColorStop(0, `hsla(${beam.hue}, ${sat}, ${light}, 0)`)
      gradient.addColorStop(0.2, `hsla(${beam.hue}, ${sat}, ${light}, ${pulsingOpacity * 0.6})`)
      gradient.addColorStop(0.5, `hsla(${beam.hue}, ${sat}, ${light}, ${pulsingOpacity})`)
      gradient.addColorStop(0.8, `hsla(${beam.hue}, ${sat}, ${light}, ${pulsingOpacity * 0.6})`)
      gradient.addColorStop(1, `hsla(${beam.hue}, ${sat}, ${light}, 0)`)

      ctx.fillStyle = gradient
      ctx.fillRect(-beam.width / 2, 0, beam.width, beam.length)
      ctx.restore()
    }

    const renderFrame = () => {
      const w = window.innerWidth
      const h = window.innerHeight
      ctx.clearRect(0, 0, w, h)
      ctx.filter = 'blur(36px)'

      for (const beam of beams) {
        if (!reduceMotion) {
          beam.y -= beam.speed
          beam.pulse += beam.pulseSpeed
          if (beam.y + beam.length < -120) {
            beam.y = h + 120
            beam.x = Math.random() * w * 1.4 - w * 0.2
          }
        }
        drawBeam(beam)
      }

      if (!reduceMotion) {
        frameId = window.requestAnimationFrame(renderFrame)
      }
    }

    resize()
    renderFrame()
    window.addEventListener('resize', resize)

    return () => {
      window.removeEventListener('resize', resize)
      if (frameId) window.cancelAnimationFrame(frameId)
    }
  }, [theme])

  return (
    <canvas
      ref={canvasRef}
      className="beams-canvas"
      aria-hidden="true"
    />
  )
}
