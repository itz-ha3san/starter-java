import { getStatusLabel, getStatusTone } from '../lib/transfers'

export default function StatusBadge({ status }: { status: string }) {
  return (
    <span className={`status-badge tone-${getStatusTone(status)}`}>
      <span className="dot" aria-hidden="true" />
      {getStatusLabel(status)}
    </span>
  )
}
