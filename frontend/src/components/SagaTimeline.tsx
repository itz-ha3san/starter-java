import { buildSagaSteps } from '../lib/transfers'
import { IconAlert, IconCheck } from './Icons'

export default function SagaTimeline({
  status,
  isInternal,
}: {
  status: string
  isInternal: boolean
}) {
  const steps = buildSagaSteps(status, isInternal)

  return (
    <ol className="saga-timeline" aria-label="خط‌زمان پردازش انتقال">
      {steps.map((step, index) => (
        <li key={step.id} className={`saga-step state-${step.state}`}>
          <span className="saga-marker" aria-hidden="true">
            {step.state === 'done' ? (
              <IconCheck size={14} />
            ) : step.state === 'failed' ? (
              <IconAlert size={13} />
            ) : (
              (index + 1).toLocaleString('fa-IR')
            )}
          </span>
          <div className="saga-step-content">
            <strong>{step.title}</strong>
            <span>{step.subtitle}</span>
          </div>
        </li>
      ))}
    </ol>
  )
}
