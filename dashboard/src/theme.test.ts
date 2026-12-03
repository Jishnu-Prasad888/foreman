import { describe, expect, it, vi } from 'vitest'

vi.stubGlobal('document', { documentElement: { dataset: { theme: 'light' } } })
vi.stubGlobal('window', { matchMedia: () => ({ matches: false }) })
const { agentColor, registerAgents } = await import('./theme')

describe('agent colors', () => {
  it('follow the agent, not its position in a filtered list', () => {
    registerAgents(['rpi5', 'rpi4', 'x86'])
    const before = ['rpi4', 'rpi5', 'x86'].map(agentColor)
    expect(new Set(before).size).toBe(3)
    // Seeing a subset (a filter), or a newly registered agent, changes nobody's color.
    registerAgents(['x86'])
    registerAgents(['a-new-agent', 'rpi5', 'rpi4', 'x86'])
    expect(['rpi4', 'rpi5', 'x86'].map(agentColor)).toEqual(before)
    expect(agentColor('rpi5')).toBe('#257de0')
    expect(agentColor('a-new-agent')).toBe('#f2a600')
  })
})
