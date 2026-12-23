import type { Page } from '@playwright/test'

// The app uses the system font, whose width differs between machines. Layout checks widen all text with letter
// spacing, so a layout that only fits a narrow font fails everywhere and not first on a runner with a wider one.
// Call it before `page.goto`: the text must be wide from the first render, as with a real font.
export async function widenText(page: Page): Promise<void> {
  await page.addInitScript(() => {
    document.addEventListener('DOMContentLoaded', () => {
      const style = document.createElement('style')
      style.textContent = '* { letter-spacing: 0.1em !important; }'
      document.head.append(style)
    })
  })
}
