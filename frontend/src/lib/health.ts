export type ProbeState = 'checking' | 'online' | 'degraded' | 'offline'

export type ServiceHealth = {
  liveness: ProbeState
  readiness: ProbeState
  checkedAt: string | null
  detail: string
}

async function ping(path: string): Promise<{ ok: boolean; status: number }> {
  const controller = new AbortController()
  const timeout = window.setTimeout(() => controller.abort(), 3500)
  try {
    const response = await fetch(path, {
      method: 'GET',
      cache: 'no-store',
      signal: controller.signal,
    })
    const contentType = response.headers.get('content-type') ?? ''
    if (!contentType.includes('application/json')) {
      return { ok: false, status: response.status }
    }
    return { ok: response.ok, status: response.status }
  } catch {
    return { ok: false, status: 0 }
  } finally {
    window.clearTimeout(timeout)
  }
}

export async function checkServiceHealth(): Promise<ServiceHealth> {
  const [live, ready] = await Promise.all([ping('/health'), ping('/ready')])
  const checkedAt = new Date().toLocaleTimeString('fa-IR', { hour: '2-digit', minute: '2-digit', second: '2-digit' })

  if (live.ok && ready.ok) {
    return {
      liveness: 'online',
      readiness: 'online',
      checkedAt,
      detail: 'سرویس S3 و پایگاه‌داده PostgreSQL آماده‌اند.',
    }
  }

  if (live.ok && !ready.ok) {
    return {
      liveness: 'online',
      readiness: 'degraded',
      checkedAt,
      detail: `سرویس زنده است اما /ready پاسخ ${ready.status || 'خطا'} داد.`,
    }
  }

  return {
    liveness: 'offline',
    readiness: 'offline',
    checkedAt,
    detail: 'بک‌اند S3 روی پورت 8083 در دسترس نیست.',
  }
}
