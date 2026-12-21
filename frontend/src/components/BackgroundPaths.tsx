const PATHS = Array.from({ length: 14 }, (_, i) => {
  const offset = i * 16
  return {
    id: i,
    d: `M ${-120 + offset * 0.7} ${380 - offset} C ${140 + offset * 1.1} ${220 - offset * 0.4}, ${320 + offset * 0.9} ${340 + offset * 0.2}, ${720 + offset} ${-40 + offset * 0.6}`,
    width: 0.65 + (i % 4) * 0.28,
    opacity: 0.08 + (i / 14) * 0.14,
  }
})

export default function BackgroundPaths() {
  return (
    <svg
      className="hero-bg-paths"
      viewBox="0 0 680 420"
      preserveAspectRatio="xMidYMid slice"
      fill="none"
      aria-hidden="true"
    >
      {PATHS.map((path) => (
        <path
          key={path.id}
          d={path.d}
          stroke="currentColor"
          strokeWidth={path.width}
          strokeOpacity={path.opacity}
          className="hero-path-line"
          style={{ animationDelay: `${path.id * -0.9}s` }}
        />
      ))}
    </svg>
  )
}
