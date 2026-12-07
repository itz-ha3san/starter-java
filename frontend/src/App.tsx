import { useState } from 'react'
import { api } from './api/client'
import TransferHistory from './components/TransferHistory'

type Transfer = {
  id: string
  source_account_number: string
  dest_account_number?: string | null
  dest_iban?: string | null
  amount: number
  currency: string
  status: string
  is_internal: boolean
  description?: string | null
  created_at: string
  updated_at: string
}

type TransferSubmission = {
  idempotencyKey: string
  correlationId: string
  body: Record<string, unknown>
}

const UNKNOWN_OUTCOME_MESSAGE =
  'Outcome unknown: S3 did not confirm the result before the deadline. Retry the same request to safely retrieve its original response; do not create a new transfer.'

const STATUS_LABELS: Record<string, string> = {
  PENDING: 'RECEIVED',
  RISK_CHECKING: 'RECEIVED',
  RISK_APPROVED: 'RECEIVED',
  HOLDING: 'RECEIVED',
  RISK_MANUAL_REVIEW: 'PENDING_REVIEW',
  FUNDS_RESERVED: 'FUNDS_RESERVED',
  CLEARING: 'CLEARING',
  EXECUTING: 'CLEARING',
  SETTLED: 'COMPLETED',
  RISK_REJECTED: 'REJECTED',
  HOLD_FAILED: 'FAILED',
  FAILED: 'FAILED',
  REVERSED: 'REVERSED',
  COMPENSATING: 'COMPENSATING',
}

function displayStatus(status: string) {
  return STATUS_LABELS[status] ?? status
}

export default function App() {
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [message, setMessage] = useState('')
  const [unknownOutcome, setUnknownOutcome] = useState(false)
  const [completed, setCompleted] = useState(false)

  const [customerToken, setCustomerToken] = useState('')
  const [sourceAccount, setSourceAccount] = useState('001200456789')
  const [sourceSheba, setSourceSheba] = useState('IR120990000000000000000001')
  const [destAccount, setDestAccount] = useState('001200987654')
  const [destinationSheba, setDestinationSheba] = useState('IR330990000000000000000002')
  const [destIban, setDestIban] = useState('')
  const [amount, setAmount] = useState('2500000')
  const [isExternal, setIsExternal] = useState(false)

  // A key belongs to a form, not to an individual click. Keep the whole
  // request snapshot while the outcome is ambiguous so retry cannot mutate it.
  const [idempotencyKey, setIdempotencyKey] = useState(() => crypto.randomUUID())
  const [correlationId, setCorrelationId] = useState(() => crypto.randomUUID())
  const [submission, setSubmission] = useState<TransferSubmission | null>(null)

  const [transfer, setTransfer] = useState<Transfer | null>(null)
  const [queryId, setQueryId] = useState('')

  function buildTransferBody(): Record<string, unknown> {
    const parsedAmount = Number(amount)
    if (!Number.isSafeInteger(parsedAmount) || parsedAmount <= 0) {
      throw new Error('Amount must be a positive safe integer in IRR.')
    }
    if (!customerToken.trim()) {
      throw new Error('An active S1 customer access token is required.')
    }
    if (!/^[0-9]{10,12}$/.test(sourceAccount)) {
      throw new Error('Source account number must contain 10 to 12 digits.')
    }
    if (!/^IR[0-9]{24}$/.test(sourceSheba)) {
      throw new Error('Source Sheba must be IR followed by 24 digits.')
    }
    if (isExternal && !/^IR[0-9]{24}$/.test(destIban)) {
      throw new Error('Destination IBAN must be IR followed by 24 digits.')
    }
    if (!isExternal && (!/^[0-9]{10,12}$/.test(destAccount)
      || !/^IR[0-9]{24}$/.test(destinationSheba))) {
      throw new Error('Internal destination account number and Sheba are required.')
    }

    const body: Record<string, unknown> = {
      source_account_number: sourceAccount,
      source_sheba: sourceSheba,
      amount: parsedAmount,
      currency: 'IRR',
    }

    if (isExternal) {
      body.dest_iban = destIban
    } else {
      body.dest_account_number = destAccount
      body.destination_sheba = destinationSheba
    }
    return body
  }

  async function createTransfer() {
    if (loading || completed) return
    setLoading(true)
    setError('')
    setMessage('')

    let currentSubmission: TransferSubmission
    try {
      currentSubmission = submission ?? {
        idempotencyKey,
        correlationId,
        body: buildTransferBody(),
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Invalid transfer request')
      setLoading(false)
      return
    }

    try {
      if (!submission) setSubmission(currentSubmission)

      const { data, error: apiError } = await api.POST('/transfers', {
        params: {
          header: {
            'Idempotency-Key': currentSubmission.idempotencyKey,
            'X-Correlation-ID': currentSubmission.correlationId,
          },
        },
        headers: {
          Authorization: `Bearer ${customerToken.trim()}`,
        },
        body: currentSubmission.body as never,
      })

      if (apiError) {
        const problem = apiError as {
          status?: number
          code?: string
          title?: string
          detail?: string
        }
        if (problem.status === 503 || problem.status === 504) {
          setUnknownOutcome(true)
          setMessage(UNKNOWN_OUTCOME_MESSAGE)
          return
        }
        setUnknownOutcome(false)
        setError(`${problem.code ?? 'ERROR'}: ${problem.title ?? ''} — ${problem.detail ?? ''}`)
        // A definitive 4xx is not an ambiguous transfer. A corrected/new
        // form receives a fresh identity instead of reusing this snapshot.
        setSubmission(null)
        setIdempotencyKey(crypto.randomUUID())
        setCorrelationId(crypto.randomUUID())
      } else if (data) {
        const created = data as unknown as Transfer
        setTransfer(created)
        setQueryId(created.id)
        setUnknownOutcome(false)
        setCompleted(true)
        setMessage(`Transfer created. Current state: ${displayStatus(created.status)}.`)
      }
    } catch {
      // A network failure has the same ambiguity as HTTP 504: the server may
      // have committed before the response was lost. Keep the original key/body.
      setUnknownOutcome(true)
      setMessage(UNKNOWN_OUTCOME_MESSAGE)
      setError('')
    } finally {
      setLoading(false)
    }
  }

  function startNewTransfer() {
    setLoading(false)
    setError('')
    setMessage('')
    setUnknownOutcome(false)
    setCompleted(false)
    setTransfer(null)
    setSubmission(null)
    setQueryId('')
    setIdempotencyKey(crypto.randomUUID())
    setCorrelationId(crypto.randomUUID())
  }

  async function getTransfer() {
    if (!queryId.trim()) {
      setError('Enter a transfer ID.')
      return
    }
    setLoading(true)
    setError('')
    setMessage('')

    try {
      const { data, error: apiError } = await api.GET('/transfers/{id}', {
        params: { path: { id: queryId.trim() } },
      })

      if (apiError) {
        const problem = apiError as {
          status?: number
          code?: string
          title?: string
          detail?: string
        }
        if (problem.status === 503 || problem.status === 504) {
          setUnknownOutcome(true)
          setMessage(UNKNOWN_OUTCOME_MESSAGE)
        } else {
          setError(`${problem.code ?? 'ERROR'}: ${problem.title ?? ''} — ${problem.detail ?? ''}`)
        }
      } else if (data) {
        const current = data as unknown as Transfer
        setTransfer(current)
        setUnknownOutcome(false)
        setMessage(`Latest transfer state: ${displayStatus(current.status)}.`)
      }
    } catch {
      setUnknownOutcome(true)
      setMessage(UNKNOWN_OUTCOME_MESSAGE)
      setError('')
    } finally {
      setLoading(false)
    }
  }

  const formLocked = unknownOutcome || completed

  return (
    <main
      style={{
        maxWidth: 720,
        margin: '64px auto',
        padding: 24,
        fontFamily: 'system-ui, Arial, sans-serif',
        color: '#17212b',
      }}
    >
      <h1>S3 — Payment Orchestration</h1>
      <p>Frontend connected to <code>openapi/Payment.yaml</code> via openapi-fetch.</p>

      <TransferHistory accessToken={customerToken} />

      <hr style={{ margin: '24px 0' }} />

      <h2>Create Transfer</h2>
      <div style={{ display: 'grid', gap: 8, marginBottom: 16 }}>
        <label>
          S1 customer access token:
          <input
            type="password"
            autoComplete="off"
            value={customerToken}
            disabled={formLocked || loading}
            onChange={(e) => setCustomerToken(e.target.value)}
            placeholder="Paste an active S1 access token"
            style={{ width: '100%', padding: 6 }}
          />
        </label>
        <label>
          Source account number:
          <input
            value={sourceAccount}
            disabled={formLocked || loading}
            onChange={(e) => setSourceAccount(e.target.value)}
            style={{ width: '100%', padding: 6 }}
          />
        </label>
        <label>
          Source Sheba:
          <input
            value={sourceSheba}
            disabled={formLocked || loading}
            onChange={(e) => setSourceSheba(e.target.value.toUpperCase())}
            placeholder="IR + 24 digits"
            style={{ width: '100%', padding: 6 }}
          />
        </label>
        <label>
          <input
            type="checkbox"
            checked={isExternal}
            disabled={formLocked || loading}
            onChange={(e) => setIsExternal(e.target.checked)}
          />
          {' '}External transfer (use IBAN instead of account number)
        </label>
        {isExternal ? (
          <label>
            Destination IBAN:
            <input
              value={destIban}
              disabled={formLocked || loading}
              onChange={(e) => setDestIban(e.target.value.toUpperCase())}
              placeholder="IR430120000000000000000001"
              style={{ width: '100%', padding: 6 }}
            />
          </label>
        ) : (
          <>
            <label>
              Destination account number:
              <input
                value={destAccount}
                disabled={formLocked || loading}
                onChange={(e) => setDestAccount(e.target.value)}
                style={{ width: '100%', padding: 6 }}
              />
            </label>
            <label>
              Destination Sheba:
              <input
                value={destinationSheba}
                disabled={formLocked || loading}
                onChange={(e) => setDestinationSheba(e.target.value.toUpperCase())}
                placeholder="IR + 24 digits"
                style={{ width: '100%', padding: 6 }}
              />
            </label>
          </>
        )}
        <label>
          Amount (IRR):
          <input
            type="number"
            min="1"
            step="1"
            value={amount}
            disabled={formLocked || loading}
            onChange={(e) => setAmount(e.target.value)}
            style={{ width: '100%', padding: 6 }}
          />
        </label>
        <button
          onClick={createTransfer}
          disabled={loading || completed}
          style={{ padding: '8px 16px', fontSize: 16, cursor: 'pointer' }}
        >
          {loading ? 'Sending…' : unknownOutcome ? 'Retry same request' : 'Create Transfer'}
        </button>
        {(unknownOutcome || completed) && (
          <button onClick={startNewTransfer} disabled={loading}>
            Start a new transfer form
          </button>
        )}
      </div>

      <hr style={{ margin: '24px 0' }} />

      <h2>Query Transfer</h2>
      <div style={{ display: 'flex', gap: 8, marginBottom: 16 }}>
        <input
          value={queryId}
          onChange={(e) => setQueryId(e.target.value)}
          placeholder="Transfer UUID"
          style={{ flex: 1, padding: 6 }}
        />
        <button
          onClick={getTransfer}
          disabled={loading}
          style={{ padding: '8px 16px', cursor: 'pointer' }}
        >
          Get
        </button>
      </div>

      {message && <p role="status" aria-live="polite">{message}</p>}
      {unknownOutcome && (
        <p role="status" aria-live="polite">
          Retry is safe because it uses the original Idempotency-Key and identical request body.
        </p>
      )}
      {error && <p role="alert" style={{ color: '#b42318' }}>{error}</p>}

      {transfer && (
        <div>
          <h3>Transfer</h3>
          <dl>
            <dt>Transfer ID</dt>
            <dd>{transfer.id}</dd>
            <dt>Current state</dt>
            <dd role="status">{displayStatus(transfer.status)}</dd>
            <dt>Amount</dt>
            <dd>{transfer.amount.toLocaleString()} {transfer.currency}</dd>
          </dl>
          <details>
            <summary>Technical response</summary>
            <pre
              style={{
                padding: 20,
                background: '#eef2f6',
                borderRadius: 8,
                whiteSpace: 'pre-wrap',
                overflowX: 'auto',
              }}
            >
              {JSON.stringify(transfer, null, 2)}
            </pre>
          </details>
        </div>
      )}
    </main>
  )
}
