import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import { useState } from 'react'
import { Dialog } from './index.ts'

afterEach(cleanup)

function Harness() {
  const [open, setOpen] = useState(false)
  return (
    <>
      <button onClick={() => setOpen(true)}>Open</button>
      <Dialog open={open} onOpenChange={setOpen} title="Create" footer={<button onClick={() => setOpen(false)}>Cancel</button>}>
        <input aria-label="Name" autoFocus />
      </Dialog>
    </>
  )
}

describe('Dialog with an auto-focused field', () => {
  async function openDialog() {
    render(<Harness />)
    const opener = screen.getByRole('button', { name: 'Open' })
    opener.focus()
    fireEvent.click(opener)
    await screen.findByRole('dialog', { name: 'Create' })
    return opener
  }

  async function expectClosedWithFocusOn(opener: HTMLElement) {
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    await waitFor(() => expect(opener).toHaveFocus())
  }

  it('returns focus to the opener on Escape', async () => {
    const opener = await openDialog()
    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' })
    await expectClosedWithFocusOn(opener)
  })

  it('returns focus to the opener on the X button', async () => {
    const opener = await openDialog()
    fireEvent.click(screen.getByRole('button', { name: 'Close' }))
    await expectClosedWithFocusOn(opener)
  })

  it('returns focus to the opener on Cancel', async () => {
    const opener = await openDialog()
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    await expectClosedWithFocusOn(opener)
  })
})
