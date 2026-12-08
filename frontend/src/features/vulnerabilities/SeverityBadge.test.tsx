import { cleanup, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, describe, expect, it } from 'vitest'
import type { SummaryEntry } from './api.ts'
import { SeverityBadge } from './SeverityBadge.tsx'

afterEach(cleanup)

const none = { critical: 0, high: 0, medium: 0, low: 0, unknown: 0 }
const entry = (patch: Partial<SummaryEntry>): SummaryEntry => ({ status: 'OK', errorCode: null, counts: none, ...patch })

function renderBadge(e: SummaryEntry | undefined, target?: { kind: 'container' | 'image' | 'deployment'; id: string }) {
  return render(
    <MemoryRouter>
      <SeverityBadge hostId="h1" entry={e} subject="web" target={target} />
    </MemoryRouter>,
  )
}

describe('SeverityBadge', () => {
  it('shows the highest severity with its count and links to the Vulnerabilities page', () => {
    renderBadge(entry({ counts: { ...none, critical: 2, high: 5, low: 9 } }))
    const link = screen.getByRole('link', { name: 'Critical 2, 2 vulnerabilities in web, open the vulnerability report' })
    expect(link).toHaveAttribute('href', '/environments/h1/vulnerabilities')
    expect(link).toHaveTextContent('Critical 2')
  })

  it('deep-links to the container, image or deployment it stands for', () => {
    renderBadge(entry({ counts: { ...none, high: 1 } }), { kind: 'image', id: 'sha256:abc' })
    expect(screen.getByRole('link')).toHaveAttribute('href', '/environments/h1/vulnerabilities?image=sha256%3Aabc')
  })

  it('uses the singular for one vulnerability', () => {
    renderBadge(entry({ counts: { ...none, high: 1 } }))
    expect(screen.getByRole('link', { name: 'High 1, 1 vulnerability in web, open the vulnerability report' })).toBeInTheDocument()
  })

  it('falls back to lower severities when there is nothing worse', () => {
    renderBadge(entry({ counts: { ...none, medium: 4, low: 1 } }))
    expect(screen.getByRole('link')).toHaveTextContent('Medium 4')
  })

  it('shows a neutral scan failed badge for FAILED', () => {
    renderBadge(entry({ status: 'FAILED', errorCode: 'SCAN_TIMEOUT', counts: { ...none, high: 3 } }))
    expect(screen.getByRole('link', { name: 'Scan failed for web, open the vulnerability report' })).toHaveTextContent('Scan failed')
  })

  it.each([
    ['NOT_SCANNED', entry({ status: 'NOT_SCANNED' })],
    ['an OK scan without findings', entry({})],
    ['no entry', undefined],
  ])('shows nothing for %s', (_name, e) => {
    renderBadge(e)
    expect(screen.queryByRole('link')).toBeNull()
  })
})
