import { useEffect, useState } from 'react'

export type AppRoute =
  | { page: 'home' }
  | { page: 'new' }
  | { page: 'history' }
  | { page: 'track'; transferId?: string }
  | { page: 'session' }
  | { page: 'operator' }

export function parseHashRoute(hash: string): AppRoute {
  const cleaned = hash.replace(/^#/, '') || '/'
  if (cleaned === '/' || cleaned === '') return { page: 'home' }
  if (cleaned === '/new') return { page: 'new' }
  if (cleaned === '/history') return { page: 'history' }
  if (cleaned === '/track') return { page: 'track' }
  if (cleaned === '/session') return { page: 'session' }
  if (cleaned === '/operator') return { page: 'operator' }

  const transferMatch = cleaned.match(/^\/transfers\/([^/?#]+)$/)
  if (transferMatch) {
    return { page: 'track', transferId: decodeURIComponent(transferMatch[1]) }
  }

  return { page: 'home' }
}

export function routeToHash(route: AppRoute): string {
  switch (route.page) {
    case 'home':
      return '#/'
    case 'new':
      return '#/new'
    case 'history':
      return '#/history'
    case 'track':
      return route.transferId ? `#/transfers/${encodeURIComponent(route.transferId)}` : '#/track'
    case 'session':
      return '#/session'
    case 'operator':
      return '#/operator'
  }
}

export function navigateTo(route: AppRoute) {
  const next = routeToHash(route)
  if (window.location.hash !== next) {
    window.location.hash = next
  }
}

export function useHashRoute(): [AppRoute, (route: AppRoute) => void] {
  const [route, setRoute] = useState<AppRoute>(() => parseHashRoute(window.location.hash))

  useEffect(() => {
    const onHashChange = () => setRoute(parseHashRoute(window.location.hash))
    window.addEventListener('hashchange', onHashChange)
    return () => window.removeEventListener('hashchange', onHashChange)
  }, [])

  const go = (next: AppRoute) => {
    navigateTo(next)
    setRoute(next)
    window.scrollTo({ top: 0, behavior: 'auto' })
  }

  return [route, go]
}
