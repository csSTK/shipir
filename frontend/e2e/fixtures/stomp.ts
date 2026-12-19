import type { Page } from '@playwright/test'

const stompFrame = (command: string, headers: Record<string, string>, body = '') =>
  `${command}\n${Object.entries(headers).map(([k, v]) => `${k}:${v}`).join('\n')}\n\n${body}\0`

/** Lets a test cut the broker's current connection; the client then reconnects and subscribes again. */
export interface BrokerConnection {
  drop(): void
}

/**
 * Minimal STOMP broker: records SUBSCRIBE headers and lets the test push frames. Every SUBSCRIBE calls `onSubscribe`
 * again, also after the client reconnected, so a test can answer a re-subscribe with a different stream. Pass
 * `connection` to get a handle that drops the live connection.
 */
export async function mockBroker(
  page: Page,
  onSubscribe: (send: (body: object) => void, headers: Record<string, string>) => void,
  options: { refuse?: boolean; connection?: BrokerConnection } = {},
) {
  const subscribes: Record<string, string>[] = []
  await page.routeWebSocket('**/ws', (ws) => {
    if (options.connection) options.connection.drop = () => void ws.close()
    ws.onMessage((raw) => {
      const text = String(raw)
      if (text.startsWith('CONNECT') || text.startsWith('STOMP')) {
        ws.send(stompFrame('CONNECTED', { version: '1.2', 'heart-beat': '0,0' }))
      } else if (text.startsWith('SUBSCRIBE') && !text.includes('/events') && !text.includes('/stats')) {
        const headers = Object.fromEntries(
          text.split('\n').slice(1).map((l) => l.split(':')).filter((p) => p.length >= 2).map(([k, ...v]) => [k, v.join(':')]),
        )
        subscribes.push(headers)
        if (options.refuse) {
          ws.send(stompFrame('ERROR', { message: 'Access denied' }))
          return
        }
        onSubscribe(
          (body) => ws.send(stompFrame('MESSAGE', { subscription: headers.id ?? '0', destination: headers.destination ?? '', 'message-id': String(Math.random()) }, JSON.stringify(body))),
          headers,
        )
      }
    })
  })
  return subscribes
}

