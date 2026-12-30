import { describe, expect, it } from 'vitest'
import { sample } from './containerFixture.ts'
import { joinCommand, splitCommand } from './api.ts'
import { anonymousVolumeTargets, buildContainerSpec, formFromDetails, validateContainerForm } from './containerForm.ts'

describe('formFromDetails', () => {
  const withImageEnv = {
    ...sample,
    env: [{ key: 'PATH', value: '/usr/bin' }, { key: 'VERSION', value: '1.0' }, { key: 'MODE', value: 'prod' }, { key: 'LEVEL', value: 'debug' }, { key: 'TWEAK', value: 'mine' }],
    imageEnv: [{ key: 'PATH', value: '/usr/bin' }, { key: 'VERSION', value: '1.0' }, { key: 'LEVEL', value: 'info' }, { key: 'TWEAK', value: 'default' }],
  }

  it('leaves image-baked variables out of the form but keeps added and changed ones', () => {
    expect(formFromDetails(withImageEnv, 'edit').env).toEqual([
      { key: 'MODE', value: 'prod' },
      { key: 'LEVEL', value: 'debug' },
      { key: 'TWEAK', value: 'mine' },
    ])
  })

  it('an untouched edit sends no image default, so a newer image default takes effect on recreate', () => {
    const spec = buildContainerSpec(formFromDetails(withImageEnv, 'edit'), false)
    expect(spec.env).toEqual({ MODE: 'prod', LEVEL: 'debug', TWEAK: 'mine' })
    expect(spec.env).not.toHaveProperty('VERSION')
    expect(spec.env).not.toHaveProperty('PATH')
  })

  it('sends no env at all when only image defaults were set', () => {
    const d = { ...sample, env: [{ key: 'PATH', value: '/usr/bin' }], imageEnv: [{ key: 'PATH', value: '/usr/bin' }] }
    expect(buildContainerSpec(formFromDetails(d, 'edit'), false).env).toBeUndefined()
  })

  it('prefills an edit from inspect with the cmd only, without tmpfs mounts or duplicate port bindings', () => {
    const f = formFromDetails(sample, 'edit')
    expect(f.name).toBe('web')
    expect(f.image).toBe('nginx:1')
    expect(f.command).toBe('nginx -g "daemon off;"')
    expect(f.mounts).toEqual([
      { type: 'VOLUME', source: 'data', target: '/data', readOnly: false },
      { type: 'BIND', source: '/srv/conf', target: '/conf', readOnly: true },
    ])
    expect(f.ports).toEqual([{ hostPort: '8080', containerPort: '80', protocol: 'tcp', hostIp: '' }])
    expect(f.networks).toEqual([{ name: 'shop_net', aliases: '' }])
    expect(f.restartPolicy).toBe('unless-stopped')
    expect(f.env).toEqual([{ key: 'MODE', value: 'prod' }])
    expect(f.start).toBe(true)
  })

  it('clears the name and published host ports for a duplicate', () => {
    const f = formFromDetails(sample, 'duplicate')
    expect(f.name).toBe('')
    expect(f.ports).toEqual([{ hostPort: '', containerPort: '80', protocol: 'tcp', hostIp: '' }])
  })

  it('carries over privileged and host network, and no network name for host mode', () => {
    const f = formFromDetails({ ...sample, privileged: true, hostNetwork: true, networks: [{ ...sample.networks[0], name: 'host' }], ports: [] }, 'edit')
    expect(f.privileged).toBe(true)
    expect(f.hostNetwork).toBe(true)
    expect(f.networks).toEqual([])
  })
})

const net = (name: string, aliases: string[] = []) => ({ name, ipAddress: null, gateway: null, macAddress: null, aliases })

describe('networks', () => {
  it('keeps every network with its aliases, minus the container id alias', () => {
    const id = 'a1b2c3d4e5f6a7b8c9d0'
    const f = formFromDetails({ ...sample, id, networks: [net('back'), net('front', ['a1b2c3d4e5f6', 'www', 'shop'])] }, 'edit')
    expect(f.networks).toEqual([
      { name: 'back', aliases: '' },
      { name: 'front', aliases: 'www, shop' },
    ])
  })

  it('treats a container only on the default bridge as having no network', () => {
    expect(formFromDetails({ ...sample, networks: [net('bridge')] }, 'edit').networks).toEqual([])
  })

  it('keeps bridge when another network is attached too', () => {
    const f = formFromDetails({ ...sample, networks: [net('bridge'), net('shop_net')] }, 'edit')
    expect(f.networks.map((n) => n.name)).toEqual(['bridge', 'shop_net'])
  })

  it('builds the spec with all networks and split aliases', () => {
    const f = { ...formFromDetails(sample, 'edit'), networks: [{ name: ' a ', aliases: 'x, y ,,' }, { name: 'b', aliases: '' }] }
    expect(buildContainerSpec(f, false).networks).toEqual([{ name: 'a', aliases: ['x', 'y'] }, { name: 'b', aliases: [] }])
  })

  it('rejects empty and duplicate network names', () => {
    const f = { ...formFromDetails(sample, 'edit'), networks: [{ name: '', aliases: '' }] }
    expect(validateContainerForm(f, false).network).toBeTruthy()
    const dup = { ...f, networks: [{ name: 'a', aliases: '' }, { name: 'a', aliases: '' }] }
    expect(validateContainerForm(dup, false).network).toBeTruthy()
  })

  it('still gates the host network and refuses it with other networks', () => {
    const host = { ...formFromDetails(sample, 'edit'), networks: [{ name: 'host', aliases: '' }] }
    expect(validateContainerForm(host, false).network).toBeTruthy()
    expect(validateContainerForm(host, true).network).toBeUndefined()
    expect(validateContainerForm({ ...host, networks: [{ name: 'host', aliases: '' }, { name: 'a', aliases: '' }] }, true).network).toBeTruthy()
  })
})

describe('anonymous volumes', () => {
  const hash = 'a'.repeat(64)
  const withAnon = { ...sample, mounts: [...sample.mounts, { type: 'volume', name: hash, source: '/var/lib/docker/volumes/x/_data', destination: '/var/lib/x', readOnly: false }] }

  it('are not offered as named mounts, but listed by their path', () => {
    expect(formFromDetails(withAnon, 'edit').mounts.map((m) => m.target)).toEqual(['/data', '/conf'])
    expect(anonymousVolumeTargets(withAnon)).toEqual(['/var/lib/x'])
  })

  it('a named volume is not anonymous', () => {
    expect(anonymousVolumeTargets(sample)).toEqual([])
  })
})

describe('command round trip', () => {
  const cases: [string, string[]][] = [
    ['embedded double quotes', ['sh', '-c', 'echo "hi" && x']],
    ['embedded single quotes', ['sh', '-c', "echo 'hi there'"]],
    ['an empty argument', ['sh', '-c', '']],
    ['a quoted-looking argument', ['\'a\'', '"b"']],
    ['backslashes', ['C:\\dir\\x', 'a\\ b', 'end\\']],
    ['plain words', ['nginx', '-g', 'daemon off;']],
  ]
  it.each(cases)('splitCommand inverts joinCommand for %s', (_name, args) => {
    expect(splitCommand(joinCommand(args))).toEqual(args)
  })

  it.each(cases)('an unchanged edit keeps the cmd for %s', (_name, args) => {
    expect(splitCommand(formFromDetails({ ...sample, cmd: args }, 'edit').command)).toEqual(args)
  })
})

describe('host address of a published port', () => {
  const published = (...ports: [string | null, number?, string?][]) => ({
    ...sample,
    ports: ports.map(([hostIp, hostPort = 5432, protocol = 'tcp']) => ({ containerPort: 5432, protocol, hostIp, hostPort })),
  })

  it.each(['edit', 'duplicate'] as const)('keeps 127.0.0.1 through prefill and spec on %s', (mode) => {
    const f = formFromDetails(published(['127.0.0.1']), mode)
    expect(f.ports[0].hostIp).toBe('127.0.0.1')
    expect(buildContainerSpec(f, false).ports).toEqual([
      { hostPort: mode === 'edit' ? 5432 : null, containerPort: 5432, protocol: 'tcp', hostIp: '127.0.0.1' },
    ])
  })

  it('shows the pair Docker reports for every interface as no address, sent as empty', () => {
    const f = formFromDetails(published(['0.0.0.0'], ['::']), 'edit')
    expect(f.ports).toEqual([{ hostPort: '5432', containerPort: '5432', protocol: 'tcp', hostIp: '' }])
    expect(buildContainerSpec(f, false).ports?.[0].hostIp).toBe('')
  })

  it('keeps an address family on its own, so an edit never adds the other one', () => {
    expect(formFromDetails(published(['0.0.0.0']), 'edit').ports.map((p) => p.hostIp)).toEqual(['0.0.0.0'])
    expect(formFromDetails(published(['::']), 'edit').ports.map((p) => p.hostIp)).toEqual(['::'])
  })

  it('keeps one row per address of the same port, on edit and duplicate', () => {
    const d = published(['127.0.0.1'], ['::1'])
    expect(formFromDetails(d, 'edit').ports.map((p) => p.hostIp)).toEqual(['127.0.0.1', '::1'])
    expect(formFromDetails(d, 'duplicate').ports.map((p) => p.hostIp)).toEqual(['127.0.0.1', '::1'])
  })

  it('keeps an sctp port as sctp', () => {
    const f = formFromDetails(published([null, 5432, 'sctp']), 'edit')
    expect(f.ports[0].protocol).toBe('sctp')
    expect(buildContainerSpec(f, false).ports?.[0].protocol).toBe('sctp')
  })

  const problems = (hostIp: string) =>
    validateContainerForm({ ...formFromDetails(sample, 'edit'), ports: [{ hostPort: '', containerPort: '80', protocol: 'tcp', hostIp }] }, false)

  it.each(['', '127.0.0.1', '10.1.2.3', '::1', '[::1]', 'fd00::5', ' 127.0.0.1 '])('accepts the address %j', (ip) => {
    expect(problems(ip).port0ip).toBeUndefined()
  })

  it.each(['localhost', '127.1', '999.0.0.1', '010.0.0.1', '127.0.0.1:80', '10.0.0.0/8', ':::', '[127.0.0.1]', '::1%eth0'])('rejects %j', (ip) => {
    expect(problems(ip).port0ip).toBeTruthy()
  })
})

describe('published ports of a stopped container', () => {
  const stopped = {
    ...sample,
    state: 'exited',
    ports: [
      { containerPort: 80, protocol: 'tcp', hostIp: null, hostPort: 8080 },
      { containerPort: 80, protocol: 'tcp', hostIp: '127.0.0.1', hostPort: 8081 },
      { containerPort: 81, protocol: 'udp', hostIp: null, hostPort: null, dynamic: true },
      { containerPort: 443, protocol: 'tcp', hostIp: null, hostPort: null },
    ],
  }

  it('lists them in the edit form, a dynamic one without a host port', () => {
    expect(formFromDetails(stopped, 'edit').ports).toEqual([
      { hostPort: '8080', containerPort: '80', protocol: 'tcp', hostIp: '' },
      { hostPort: '8081', containerPort: '80', protocol: 'tcp', hostIp: '127.0.0.1' },
      { hostPort: '', containerPort: '81', protocol: 'udp', hostIp: '' },
    ])
  })

  it('does not pin the port Docker chose for a running container', () => {
    const running = {
      ...sample,
      ports: ['0.0.0.0', '::'].map((hostIp) => ({ containerPort: 80, protocol: 'tcp', hostIp, hostPort: 32768, dynamic: true })),
    }
    expect(formFromDetails(running, 'edit').ports).toEqual([{ hostPort: '', containerPort: '80', protocol: 'tcp', hostIp: '' }])
  })
})
