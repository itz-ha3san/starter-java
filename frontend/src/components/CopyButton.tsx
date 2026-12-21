import { useEffect, useState } from 'react'
import { IconCheck, IconCopy } from './Icons'

type CopyButtonProps = {
  value: string
  label?: string
  showText?: boolean
}

export default function CopyButton({ value, label = 'کپی شناسه', showText = false }: CopyButtonProps) {
  const [copied, setCopied] = useState(false)

  useEffect(() => {
    if (!copied) return
    const timer = window.setTimeout(() => setCopied(false), 1800)
    return () => window.clearTimeout(timer)
  }, [copied])

  async function handleCopy() {
    try {
      await navigator.clipboard.writeText(value)
      setCopied(true)
    } catch {
      const textarea = document.createElement('textarea')
      textarea.value = value
      textarea.setAttribute('readonly', '')
      textarea.style.position = 'fixed'
      textarea.style.opacity = '0'
      document.body.appendChild(textarea)
      textarea.select()
      try {
        document.execCommand('copy')
        setCopied(true)
      } finally {
        document.body.removeChild(textarea)
      }
    }
  }

  return (
    <button
      type="button"
      className={showText ? 'btn btn-secondary btn-compact' : 'btn btn-ghost btn-compact'}
      onClick={handleCopy}
      aria-label={copied ? 'کپی شد' : label}
      title={copied ? 'کپی شد' : label}
    >
      {copied ? <IconCheck size={15} /> : <IconCopy size={15} />}
      {showText && <span>{copied ? 'کپی شد' : label}</span>}
    </button>
  )
}
