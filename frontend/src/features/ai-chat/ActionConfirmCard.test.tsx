import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import { ActionConfirmCard } from './ActionConfirmCard.tsx'
import type { ToolCall } from './api.ts'

function card(args: unknown) {
  const call = { id: 'c1', name: 'rename_host', arguments: args } as unknown as ToolCall
  render(<ActionConfirmCard call={call} status="PENDING" />)
}

describe('ActionConfirmCard arguments', () => {
  it('lists parsed arguments', () => {
    card('{"name":"web","count":2}')
    expect(screen.getByText('name')).toBeInTheDocument()
    expect(screen.getByText('web')).toBeInTheDocument()
    expect(screen.getByText('2')).toBeInTheDocument()
  })

  it('shows the raw text when the arguments are not valid JSON', () => {
    card('{"name": broken')
    expect(screen.getByText('{"name": broken')).toBeInTheDocument()
  })

  it('shows the raw text when the arguments are valid JSON but not an object', () => {
    card('"just text"')
    expect(screen.getByText('"just text"')).toBeInTheDocument()
  })
})

describe('ActionConfirmCard targets', () => {
  afterEach(cleanup)

  const base = { id: 'c1', name: 'delete_deployment', arguments: '{"hostId":"h-1","deploymentId":"d-1"}' }

  it('names the environment and deployment the action acts on', () => {
    const call = { ...base, targets: { host: 'Production', deployment: 'shop' } } as ToolCall
    render(<ActionConfirmCard call={call} status="PENDING" />)
    expect(screen.getByText('Environment')).toBeInTheDocument()
    expect(screen.getByText('Production')).toBeInTheDocument()
    expect(screen.getByText('Deployment')).toBeInTheDocument()
    expect(screen.getByText('shop')).toBeInTheDocument()
  })

  it('shows variable names without values', () => {
    const call = { ...base, targets: { deployment: 'shop', variables: 'API_TOKEN, DEBUG' } } as ToolCall
    render(<ActionConfirmCard call={call} status="PENDING" />)
    expect(screen.getByText('Variables')).toBeInTheDocument()
    expect(screen.getByText('API_TOKEN, DEBUG')).toBeInTheDocument()
  })

  it('still renders a card for older messages without targets', () => {
    render(<ActionConfirmCard call={base as ToolCall} status="PENDING" />)
    expect(screen.queryByText('Environment')).not.toBeInTheDocument()
    expect(screen.getByText('deploymentId')).toBeInTheDocument()
  })
})

describe('ActionConfirmCard version target', () => {
  afterEach(cleanup)

  it('shows the version date formatted for the reader, with the commit', () => {
    const call = { id: 'c1', name: 'rollback_deployment', arguments: {}, targets: { version: '2026-10-23T10:00:00Z (abc1234)' } } as ToolCall
    render(<ActionConfirmCard call={call} status="PENDING" />)
    expect(screen.queryByText(/2026-10-23T10:00:00Z/)).not.toBeInTheDocument()
    expect(screen.getByText(/2026.*\(abc1234\)|Oct 23, 2026.*\(abc1234\)/)).toBeInTheDocument()
  })

  it('marks the raw ids as secondary only when targets exist', () => {
    const args = '{"hostId":"h-1"}'
    const { container } = render(<ActionConfirmCard call={{ id: 'c', name: 'stop_deployment', arguments: args, targets: { host: 'Prod' } } as ToolCall} status="PENDING" />)
    expect(container.querySelector('.chat-card__args--secondary')).not.toBeNull()
    cleanup()
    const plain = render(<ActionConfirmCard call={{ id: 'c', name: 'stop_deployment', arguments: args } as ToolCall} status="PENDING" />)
    expect(plain.container.querySelector('.chat-card__args--secondary')).toBeNull()
  })
})
