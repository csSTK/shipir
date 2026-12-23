import { Fragment, useId, useState, type FormEvent } from 'react'
import { MoreHorizontal, Pencil, ShieldCheck, Tag, Trash2 } from 'lucide-react'
import { ApiError } from '../../shared/api/client.ts'
import { Button, Checkbox, ConfirmDialog, Dialog, IconButton, Menu, TextField } from '../../shared/ui/index.ts'
import { useManagedProxy } from '../domains/api.ts'
import { useDeleteHost, useHosts, useInvalidateHostData, useRenameHost, type HostOverview } from './api.ts'
import { VulnerabilityScanDialog } from './VulnerabilityScanDialog.tsx'
import { EditTagsDialog } from './EditTagsDialog.tsx'
import { useNavigate } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import i18n, { type TFunction } from 'i18next'
import './EnvironmentActions.css'

const NAME_MAX = 100

/** Leftover entry of an asked proxy removal that could not look at the Docker host. */
const VOLUMES_UNCHECKED = 'proxy volumes not checked'

/** Leftovers the backend reports for files on the Shipir server; anything else is a part of the proxy on the Docker host. */
function serverLeftoverLabel(item: string, t: TFunction): string | null {
  if (item === 'deployment directories') return t('EnvironmentActions.leftoverDeploymentDirectories')
  if (item === 'volume backups') return t('EnvironmentActions.leftoverVolumeBackups')
  return null
}

function renameMessage(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.code === 'HOST_NAME_TAKEN') return i18n.t('hosts:EnvironmentActions.thisNameIsAlreadyIn')
    if (error.code === 'HOST_NOT_FOUND') return i18n.t('hosts:EnvironmentActions.thisEnvironmentNoLongerExists')
    if (error.code === 'VALIDATION_ERROR' && error.details?.length) return error.details.join(' ')
  }
  return i18n.t('hosts:EnvironmentActions.couldNotRenameTheEnvironment')
}

function RenameDialog({ env, open, onClose }: { env: HostOverview; open: boolean; onClose: () => void }) {
  const { t } = useTranslation('hosts')
  const formId = useId()
  const [name, setName] = useState(env.name)
  const [problem, setProblem] = useState<string | null>(null)
  const rename = useRenameHost()

  function submit(e: FormEvent) {
    e.preventDefault()
    const trimmed = name.trim()
    if (trimmed.length < 1 || trimmed.length > NAME_MAX) {
      setProblem(t('EnvironmentActions.theNameMustBe1', { NAME_MAX }))
      return
    }
    setProblem(null)
    rename.mutate({ id: env.id, name: trimmed }, { onSuccess: onClose, onError: (err) => setProblem(renameMessage(err)) })
  }

  return (
    <Dialog
      open={open}
      onOpenChange={(next) => !next && onClose()}
      title={t('EnvironmentActions.renameEnvironment')}
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>
            {t('EnvironmentActions.cancel')}
          </Button>
          <Button variant="primary" type="submit" form={formId} loading={rename.isPending}>
            {t('EnvironmentActions.save')}
          </Button>
        </>
      }
    >
      <form id={formId} onSubmit={submit} className="ui-form">
        <TextField label={t('EnvironmentActions.name')} value={name} onChange={(e) => setName(e.target.value)} error={problem} autoFocus autoComplete="off" />
      </form>
    </Dialog>
  )
}

function DeleteDialog({ env, open, onClose, onDeleted }: { env: HostOverview; open: boolean; onClose: () => void; onDeleted?: () => void }) {
  const { t } = useTranslation('hosts')
  const [problem, setProblem] = useState<string | null>(null)
  const [removeProxy, setRemoveProxy] = useState(false)
  const [leftovers, setLeftovers] = useState<{ items: string[]; removalAsked: boolean } | null>(null)
  const remove = useDeleteHost()
  const invalidate = useInvalidateHostData()
  const proxy = useManagedProxy(env.id, { enabled: open, retry: false, refetchOnWindowFocus: false })
  const hasProxy = Boolean(proxy.data?.instance)
  const hasKeptVolumes = Boolean(proxy.data?.keptVolumes?.length)
  const canRemoveProxy = hasProxy || hasKeptVolumes

  function confirm() {
    setProblem(null)
    const removalAsked = canRemoveProxy && removeProxy
    remove.mutate(
      { id: env.id, removeProxy: removalAsked },
      {
        onSuccess: (result) => {
          if (result?.leftovers?.length) {
            setLeftovers({ items: result.leftovers, removalAsked })
            return
          }
          onClose()
          onDeleted?.()
        },
        onError: (err) =>
          setProblem(
            err instanceof ApiError && err.code === 'HOST_NOT_FOUND'
              ? t('EnvironmentActions.thisEnvironmentNoLongerExists')
              : t('EnvironmentActions.couldNotDeleteTheEnvironment'),
          ),
      },
    )
  }

  function finish() {
    void invalidate()
    onClose()
    onDeleted?.()
  }

  if (leftovers) {
    const { items, removalAsked } = leftovers
    const serverItems = items.filter((item) => serverLeftoverLabel(item, t) !== null)
    const hostItems = items.filter((item) => item !== VOLUMES_UNCHECKED && serverLeftoverLabel(item, t) === null)
    // A volume named without an asked removal is certificate storage that a removed proxy kept on purpose.
    const keptItems = removalAsked ? [] : hostItems.filter((item) => item.startsWith('volume '))
    const failedItems = hostItems.filter((item) => !keptItems.includes(item))
    const mustRemove = serverItems.length > 0 || failedItems.length > 0
    return (
      <Dialog
        open={open}
        onOpenChange={(next) => !next && finish()}
        title={t('EnvironmentActions.environmentDeleted')}
        description={mustRemove ? t('EnvironmentActions.leftovers', { name: env.name }) : t('EnvironmentActions.deletedName', { name: env.name })}
        footer={
          <Button variant="primary" onClick={finish}>
            {t('EnvironmentActions.done')}
          </Button>
        }
      >
        {[
          { note: t('EnvironmentActions.proxyLeftovers'), list: failedItems },
          { note: t('EnvironmentActions.keptCertificates'), list: keptItems },
        ].map(
          ({ note, list }) =>
            list.length > 0 && (
              <Fragment key={note}>
                <p>{note}</p>
                <ul className="env-leftovers">
                  {list.map((item) => (
                    <li key={item}>
                      <code>{item}</code>
                    </li>
                  ))}
                </ul>
              </Fragment>
            ),
        )}
        {items.includes(VOLUMES_UNCHECKED) && <p>{t('EnvironmentActions.proxyVolumesUnchecked')}</p>}
        {serverItems.length > 0 && (
          <>
            <p>{t('EnvironmentActions.serverLeftovers')}</p>
            <ul className="env-leftovers">
              {serverItems.map((item) => (
                <li key={item}>{serverLeftoverLabel(item, t)}</li>
              ))}
            </ul>
          </>
        )}
      </Dialog>
    )
  }

  return (
    <ConfirmDialog
      open={open}
      onOpenChange={(next) => !next && onClose()}
      title={t('EnvironmentActions.deleteEnvironment')}
      description={t('EnvironmentActions.deleteNameItsDeploymentsAre', { name: env.name })}
      confirmLabel={t('EnvironmentActions.delete')}
      danger
      loading={remove.isPending}
      onConfirm={confirm}
    >
      {canRemoveProxy && (
        <Checkbox
          className="env-delete__check"
          label={hasProxy ? t('EnvironmentActions.alsoRemoveTheManagedProxy') : t('EnvironmentActions.alsoDeleteTheKeptCertificates')}
          checked={removeProxy}
          onChange={(e) => setRemoveProxy(e.target.checked)}
        />
      )}
      {problem && (
        <p role="alert" className="ui-error">
          {problem}
        </p>
      )}
    </ConfirmDialog>
  )
}

/**
 * Overflow menu with Rename, Edit tags, Vulnerability scanning (opens the report once turned on) and Delete (ADMIN only; the caller decides). Dialogs stay mounted so
 * they animate out; `session` gives every opening fresh form state.
 */
export function EnvironmentActions({ env, onDeleted }: { env: HostOverview; onDeleted?: () => void }) {
  const { t } = useTranslation('hosts')
  const navigate = useNavigate()
  const [dialog, setDialog] = useState<'rename' | 'tags' | 'scan' | 'delete' | null>(null)
  const [session, setSession] = useState(0)
  const scanEnabled = useHosts().data?.find((h) => h.id === env.id)?.vulnerabilityScanEnabled === true
  const show = (which: 'rename' | 'tags' | 'scan' | 'delete') => {
    setSession((s) => s + 1)
    setDialog(which)
  }
  const close = () => setDialog(null)
  return (
    <>
      <Menu
        trigger={<IconButton icon={MoreHorizontal} aria-label={t('EnvironmentActions.actionsForName', { name: env.name })} />}
        items={[
          { label: t('EnvironmentActions.rename'), icon: <Pencil size={16} strokeWidth={1.75} />, onSelect: () => show('rename') },
          { label: t('EnvironmentActions.editTags'), icon: <Tag size={16} strokeWidth={1.75} />, onSelect: () => show('tags') },
          {
            label: scanEnabled ? t('EnvironmentActions.disableVulnerabilityScanning') : t('EnvironmentActions.enableVulnerabilityScanning'),
            icon: <ShieldCheck size={16} strokeWidth={1.75} />,
            onSelect: () => show('scan'),
          },
          { type: 'separator' },
          { label: t('EnvironmentActions.delete'), icon: <Trash2 size={16} strokeWidth={1.75} />, danger: true, onSelect: () => show('delete') },
        ]}
      />
      <RenameDialog key={`rename-${session}`} env={env} open={dialog === 'rename'} onClose={close} />
      <EditTagsDialog key={`tags-${session}`} env={env} open={dialog === 'tags'} onClose={close} />
      <VulnerabilityScanDialog
        key={`scan-${session}`}
        env={env}
        enabled={scanEnabled}
        open={dialog === 'scan'}
        onClose={close}
        onChanged={(nowEnabled) => nowEnabled && navigate(`/environments/${env.id}/vulnerabilities`)}
      />
      <DeleteDialog key={`delete-${session}`} env={env} open={dialog === 'delete'} onClose={close} onDeleted={onDeleted} />
    </>
  )
}
