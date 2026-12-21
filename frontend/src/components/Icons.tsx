type IconProps = {
  size?: number
  className?: string
}

function p(size = 18, className?: string) {
  return {
    width: size,
    height: size,
    viewBox: '0 0 24 24',
    fill: 'none',
    stroke: 'currentColor',
    strokeWidth: 1.75,
    strokeLinecap: 'round' as const,
    strokeLinejoin: 'round' as const,
    className,
    'aria-hidden': true as const,
  }
}

export function IconHome({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M3 10.5 12 3l9 7.5" />
      <path d="M5 9.5V20a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1V9.5" />
    </svg>
  )
}

export function IconSend({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M21 3 10 14" />
      <path d="m21 3-7 18-4-7-7-4 18-7Z" />
    </svg>
  )
}

export function IconHistory({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M4 12a8 8 0 1 0 2.3-5.7L4 8.6" />
      <path d="M4 4v4.6h4.6" />
      <path d="M12 7.5V12l3 2" />
    </svg>
  )
}

export function IconTrack({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <circle cx="11" cy="11" r="6.5" />
      <path d="m16 16 4.5 4.5" />
    </svg>
  )
}

export function IconSettings({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <circle cx="12" cy="12" r="3" />
      <path d="M12 2.5v2.2M12 19.3v2.2M4.7 4.7l1.6 1.6M17.7 17.7l1.6 1.6M2.5 12h2.2M19.3 12h2.2M4.7 19.3l1.6-1.6M17.7 6.3l1.6-1.6" />
    </svg>
  )
}

export function IconCommand({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M18 3a3 3 0 0 0-3 3v12a3 3 0 1 0 3-3H6a3 3 0 1 0 3 3V6a3 3 0 1 0-3 3h12a3 3 0 0 0 0-6Z" />
    </svg>
  )
}

export function IconSun({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <circle cx="12" cy="12" r="4" />
      <path d="M12 3v2M12 19v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M3 12h2M19 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4" />
    </svg>
  )
}

export function IconMoon({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M20 14.5A8 8 0 0 1 9.5 4a8 8 0 1 0 10.5 10.5Z" />
    </svg>
  )
}

export function IconMenu({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M4 6h16M4 12h16M4 18h16" />
    </svg>
  )
}

export function IconClose({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M6 6l12 12M18 6 6 18" />
    </svg>
  )
}

export function IconPanelRight({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <rect x="3" y="4" width="18" height="16" rx="2" />
      <path d="M15 4v16" />
    </svg>
  )
}

export function IconEye({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M2 12s3.5-6 10-6 10 6 10 6-3.5 6-10 6S2 12 2 12Z" />
      <circle cx="12" cy="12" r="2.75" />
    </svg>
  )
}

export function IconEyeOff({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M3 3l18 18" />
      <path d="M10.6 6.2A10.7 10.7 0 0 1 12 6c6.5 0 10 6 10 6a16.7 16.7 0 0 1-3.2 3.8" />
      <path d="M6.4 8.2C3.8 10.1 2 12 2 12s3.5 6 10 6c1.5 0 2.9-.3 4.2-.8" />
    </svg>
  )
}

export function IconCopy({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <rect x="9" y="9" width="11" height="11" rx="2" />
      <path d="M5 15H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v1" />
    </svg>
  )
}

export function IconCheck({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M5 12.5 9.5 17 19 7" />
    </svg>
  )
}

export function IconAlert({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M12 4 3 19h18L12 4Z" />
      <path d="M12 10v4M12 16.8v.1" />
    </svg>
  )
}

export function IconArrowLeft({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M19 12H5M11 6l-6 6 6 6" />
    </svg>
  )
}

export function IconArrowRight({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M5 12h14M13 6l6 6-6 6" />
    </svg>
  )
}

export function IconRefresh({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M20 12a8 8 0 1 1-2.3-5.7L20 8.6" />
      <path d="M20 4v4.6h-4.6" />
    </svg>
  )
}

export function IconKey({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <circle cx="8" cy="12" r="4" />
      <path d="M12 12h9M18 12v3M21 12v2" />
    </svg>
  )
}

export function IconSwap({ size, className }: IconProps) {
  return (
    <svg {...p(size, className)}>
      <path d="M4 8h13l-3.5-3.5" />
      <path d="M20 16H7l3.5 3.5" />
    </svg>
  )
}
