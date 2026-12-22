import { afterEach, describe, expect, it, vi } from 'vitest'
import { newUuid } from './uuid'

const UUID_V4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

describe('newUuid', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('uses crypto.randomUUID when available', () => {
    const fixed = '0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a01'
    vi.stubGlobal('crypto', { randomUUID: () => fixed })
    expect(newUuid()).toBe(fixed)
  })

  it('falls back to crypto.getRandomValues on insecure HTTP origins', () => {
    let counter = 0
    const getRandomValues = vi.fn((bytes: Uint8Array) => {
      counter += 1
      for (let i = 0; i < bytes.length; i += 1) bytes[i] = (i + counter) % 256
      return bytes
    })
    vi.stubGlobal('crypto', { getRandomValues })

    const id = newUuid()
    expect(getRandomValues).toHaveBeenCalledTimes(1)
    expect(id).toMatch(UUID_V4)
    expect(newUuid()).not.toBe(id)
  })
})
