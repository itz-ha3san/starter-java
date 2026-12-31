import { afterEach, describe, expect, it, vi } from 'vitest'
import { checkServiceHealth } from './health'

afterEach(() => vi.unstubAllGlobals())

describe('checkServiceHealth', () => {
  it('reports online when both probes succeed', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } }))
      .mockResolvedValueOnce(new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    const result = await checkServiceHealth()
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(fetchMock).toHaveBeenCalledWith('/health', expect.objectContaining({ method: 'GET' }))
    expect(fetchMock).toHaveBeenCalledWith('/ready', expect.objectContaining({ method: 'GET' }))
    expect(result.liveness).toBe('online')
    expect(result.readiness).toBe('online')
  })

  it('reports degraded readiness when S3 is alive but not ready', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } }))
      .mockResolvedValueOnce(new Response('{}', { status: 503, headers: { 'content-type': 'application/json' } })))
    const result = await checkServiceHealth()
    expect(result.liveness).toBe('online')
    expect(result.readiness).toBe('degraded')
    expect(result.detail).toContain('503')
  })

  it('reports offline when the backend cannot be reached', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('connection refused')))
    const result = await checkServiceHealth()
    expect(result.liveness).toBe('offline')
    expect(result.readiness).toBe('offline')
    expect(result.detail).toContain('8083')
  })
})
