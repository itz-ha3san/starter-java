import { describe, expect, it } from 'vitest'
import { buildSagaSteps, STATUS_OPTIONS, type SagaStageState } from './transfers'

const VALID_STATES: SagaStageState[] = ['done', 'active', 'waiting', 'failed', 'pending']

describe('buildSagaSteps', () => {
  it('renders only valid stage states for every transfer status', () => {
    for (const status of STATUS_OPTIONS) {
      for (const isInternal of [true, false]) {
        const steps = buildSagaSteps(status, isInternal)
        expect(steps).toHaveLength(5)
        for (const step of steps) {
          expect(VALID_STATES).toContain(step.state)
        }
      }
    }
  })

  it('marks the reversed final step as waiting rather than an unknown neutral CSS class', () => {
    const steps = buildSagaSteps('REVERSED', false)
    expect(steps[4].state).toBe('waiting')
    expect(steps.map((step) => `state-${step.state}`)).not.toContain('state-neutral')
  })
})
