import { describe, expect, it } from 'vitest'
import { csv, csvCell, num, params, reportCsv, typedValue } from './format'

describe('format', () => {
  it('types parameter values like the CLI', () => {
    expect(typedValue('30')).toBe(30)
    expect(typedValue('0.5')).toBe(0.5)
    expect(typedValue('false')).toBe(false)
    expect(typedValue(' randrw ')).toBe('randrw')
    expect(typedValue('4k')).toBe('4k')
    expect(typedValue('1234567890')).toBe('1234567890')
  })

  it('quotes CSV cells only when needed', () => {
    expect(csvCell('a,b')).toBe('"a,b"')
    expect(csvCell('say "hi"')).toBe('"say ""hi"""')
    expect(csvCell(null)).toBe('')
    expect(csvCell({ duration: 30 })).toBe('"{""duration"":30}"')
    expect(csv(['a', 'b'], [[1, 'x']])).toBe('a,b\n1,x\n')
  })

  it('writes report CSV in the CLI layout', () => {
    const out = reportCsv({
      experiment: { experiment_id: 'exp-1' },
      runs: [
        { round: 0, repetition: 0, agent_id: 'rpi5', run_id: 'r1', state: 'COMPLETED', started_at: 't', start_error_ms: 0.5,
          measurements: { ops: { value: 2, unit: 'ops/s' } } },
        { round: 0, repetition: 0, agent_id: 'rpi4', run_id: 'r2', state: 'FAILED', started_at: null, start_error_ms: null, measurements: {} },
      ],
    })
    expect(out.split('\n')).toEqual([
      'experiment_id,round,repetition,agent_id,run_id,state,started_at,start_error_ms,metric,value,unit',
      'exp-1,0,0,rpi5,r1,COMPLETED,t,0.5,ops,2,ops/s',
      'exp-1,0,0,rpi4,r2,FAILED,,,,,',
      '',
    ])
  })

  it('formats numbers and parameters', () => {
    expect(num(null)).toBe('–')
    expect(num(0)).toBe('0')
    expect(params({})).toBe('defaults')
    expect(params({ duration: 30, workers: 'all' })).toBe('duration=30 workers=all')
  })
})
