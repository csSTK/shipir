import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { LogLine } from './logStream.ts'

const findMatchesSpy = vi.hoisted(() => vi.fn())
vi.mock('./logSearch.ts', async (importOriginal) => {
  const actual = await importOriginal<typeof import('./logSearch.ts')>()
  findMatchesSpy.mockImplementation(actual.findMatches)
  return {
    ...actual,
    MatchCache: class extends actual.MatchCache {
      constructor() {
        super(findMatchesSpy)
      }
    },
  }
})

const rowRenders = vi.hoisted(() => ({ count: 0 }))
vi.mock('./Highlighted.tsx', async (importOriginal) => {
  const actual = await importOriginal<typeof import('./Highlighted.tsx')>()
  return {
    Highlighted: (props: Parameters<typeof actual.Highlighted>[0]) => {
      rowRenders.count++
      return actual.Highlighted(props)
    },
  }
})

import { LogView } from './LogView.tsx'

const mk = (n: number, from = 0): LogLine[] =>
  Array.from({ length: n }, (_, i) => ({ seq: from + i, stream: 'STDOUT' as const, text: `entry ${from + i} ${(from + i) % 100 === 0 ? 'needle' : ''}` }))

beforeEach(() => {
  vi.useFakeTimers()
  findMatchesSpy.mockClear()
  rowRenders.count = 0
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
})

function view(lines: LogLine[]) {
  const props = { label: 'log', emptyText: 'none' }
  const r = render(<LogView lines={lines} {...props} />)
  return (next: LogLine[]) => r.rerender(<LogView lines={next} {...props} />)
}
const search = (q: string) => {
  fireEvent.change(screen.getByLabelText('Search logs'), { target: { value: q } })
  act(() => void vi.advanceTimersByTime(300))
}

describe('LogView with a full 5000-line buffer', () => {
  it('searches only the new line when a line arrives with a search active', () => {
    const lines = mk(5000)
    const rerender = view(lines)
    search('needle')
    expect(findMatchesSpy).toHaveBeenCalledTimes(5000)
    expect(screen.getByText('1 of 50')).toBeInTheDocument()

    findMatchesSpy.mockClear()
    rerender([...lines.slice(1), ...mk(1, 5001)]) // buffer stays at 5000: one in, one out
    expect(findMatchesSpy).toHaveBeenCalledTimes(1)
    expect(screen.getByText('1 of 49')).toBeInTheDocument() // seq 0 dropped out
  })

  it('re-renders only the rows whose match is active when stepping through matches', () => {
    view(mk(5000))
    search('needle')
    expect(document.querySelectorAll('mark[data-active="true"]')).toHaveLength(1)
    findMatchesSpy.mockClear()
    rowRenders.count = 0
    fireEvent.click(screen.getByLabelText('Next match'))
    expect(findMatchesSpy).not.toHaveBeenCalled()
    expect(rowRenders.count).toBeLessThanOrEqual(2) // the previously and the newly active row
    expect(screen.getByText('2 of 50')).toBeInTheDocument()
    const active = document.querySelector('mark[data-active="true"]')
    expect(active?.closest('.logv__line')).toHaveTextContent('entry 100')
  })

  it('renders only the new row when a line arrives', () => {
    const lines = mk(5000)
    const rerender = view(lines)
    search('needle')
    rowRenders.count = 0
    rerender([...lines, ...mk(1, 5001)])
    expect(rowRenders.count).toBeLessThanOrEqual(1)
    expect(screen.getByRole('log').children).toHaveLength(5001)
  })

  it('searches the whole buffer again for a new query', () => {
    view(mk(5000))
    search('needle')
    findMatchesSpy.mockClear()
    search('entry 4')
    expect(findMatchesSpy).toHaveBeenCalledTimes(5000)
  })
})

describe('LogView autoscroll at the buffer cap', () => {
  it('keeps following when the buffer is full and the oldest line is dropped for each new one', () => {
    const rerender = view(mk(5000))
    const log = screen.getByRole('log')
    let height = 1000
    Object.defineProperty(log, 'scrollHeight', { configurable: true, get: () => height })
    log.scrollTop = 0
    height = 1100
    rerender(mk(5000, 1)) // same length, shifted window
    expect(log.scrollTop).toBe(1100)
  })
})

describe('LogView scrolling to the active match', () => {
  const scrollIntoView = vi.fn()
  beforeEach(() => {
    scrollIntoView.mockClear()
    Element.prototype.scrollIntoView = scrollIntoView
  })
  afterEach(() => {
    delete (Element.prototype as Partial<Element>).scrollIntoView
  })

  const line = (seq: number, text: string): LogLine => ({ seq, stream: 'STDOUT', text })
  const errors = [line(0, 'error one'), line(1, 'ok'), line(2, 'error two')]

  it('does not scroll back to the match when a new matching line arrives', () => {
    const rerender = view(errors)
    search('error')
    scrollIntoView.mockClear()
    rerender([...errors, line(3, 'error three')])
    expect(screen.getByText('1 of 3')).toBeInTheDocument()
    expect(scrollIntoView).not.toHaveBeenCalled()
  })

  it('scrolls to the match when the query changes', () => {
    view(errors)
    search('error')
    expect(scrollIntoView).toHaveBeenCalledTimes(1)
    search('error two')
    expect(scrollIntoView).toHaveBeenCalledTimes(2)
  })

  it('scrolls when the user presses next or previous', () => {
    view(errors)
    search('error')
    scrollIntoView.mockClear()
    fireEvent.click(screen.getByLabelText('Next match'))
    expect(scrollIntoView).toHaveBeenCalledTimes(1)
    fireEvent.click(screen.getByLabelText('Previous match'))
    expect(scrollIntoView).toHaveBeenCalledTimes(2)
  })

  it('scrolls back to the only match when the user presses next', () => {
    view([line(0, 'error one')])
    search('error')
    scrollIntoView.mockClear()
    fireEvent.click(screen.getByLabelText('Next match'))
    expect(scrollIntoView).toHaveBeenCalledTimes(1)
  })

  it('scrolls once to the first match that arrives after the query was typed', () => {
    const lines = [line(0, 'ok')]
    const rerender = view(lines)
    search('error')
    expect(scrollIntoView).not.toHaveBeenCalled()
    const first = [...lines, line(1, 'error one')]
    rerender(first)
    expect(scrollIntoView).toHaveBeenCalledTimes(1)
    rerender([...first, line(2, 'error two')])
    expect(scrollIntoView).toHaveBeenCalledTimes(1)
  })

  it('does not jump to a late first match after the user chose to jump to the latest line', () => {
    const lines = [line(0, 'ok')]
    const rerender = view(lines)
    search('error')
    fireEvent.click(screen.getByRole('button', { name: 'Jump to latest' }))
    rerender([...lines, line(1, 'error one')])
    expect(scrollIntoView).not.toHaveBeenCalled()
  })

  it('does not scroll when old lines are trimmed while a match is active', () => {
    const rerender = view(errors)
    search('error')
    fireEvent.click(screen.getByLabelText('Next match'))
    scrollIntoView.mockClear()
    rerender(errors.slice(1))
    expect(screen.getByText('1 of 1')).toBeInTheDocument()
    expect(scrollIntoView).not.toHaveBeenCalled()
  })
})
