/**
 * Generates a RFC 4122 version-4 UUID in every browser context.
 *
 * `crypto.randomUUID()` is only exposed in secure contexts (HTTPS or localhost),
 * so a test/dev deployment served over plain HTTP on a LAN or staging hostname
 * would otherwise throw before a transfer can even be created.
 * `crypto.getRandomValues()` is available on insecure origins as well.
 */
export function newUuid(): string {
  const webCrypto = globalThis.crypto
  if (webCrypto && typeof webCrypto.randomUUID === 'function') {
    return webCrypto.randomUUID()
  }
  const bytes = new Uint8Array(16)
  if (webCrypto && typeof webCrypto.getRandomValues === 'function') {
    webCrypto.getRandomValues(bytes)
  } else {
    // Only reachable in legacy/non-browser test runtimes without Web Crypto.
    for (let i = 0; i < bytes.length; i += 1) {
      bytes[i] = Math.floor(Math.random() * 256)
    }
  }
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}
