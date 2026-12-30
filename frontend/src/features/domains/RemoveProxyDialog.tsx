import { useTranslation } from 'react-i18next'
import { ConfirmDialog } from '../../shared/ui/index.ts'
import { useRemoveProxy } from './api.ts'
import { describeRemoveError } from './domainErrors.ts'
import { useRoutes } from './routes/api.ts'

interface Props {
  hostId: string
  /** The proxy's deployment is already deleted. */
  deploymentMissing: boolean
  onClose: () => void
  onRemoved: () => void
}

/** Confirmation for removing the managed proxy: names what is deleted and what stays. Errors stay inline. */
export function RemoveProxyDialog({ hostId, deploymentMissing, onClose, onRemoved }: Props) {
  const { t } = useTranslation('domains')
  const { data: routes } = useRoutes(hostId)
  const remove = useRemoveProxy(hostId, onRemoved)
  const hostnames = routes?.flatMap((route) => [route.hostname, ...route.aliases])

  return (
    <ConfirmDialog
      open
      onOpenChange={(open) => !open && onClose()}
      title={t('RemoveProxyDialog.title')}
      confirmLabel={t('RemoveProxyDialog.confirm')}
      danger
      loading={remove.isPending}
      error={remove.isError ? describeRemoveError(remove.error) : null}
      onConfirm={() => remove.mutate()}
    >
      <p>{deploymentMissing ? t('RemoveProxyDialog.introMissing') : t('RemoveProxyDialog.intro')}</p>
      {!hostnames && <p>{t('RemoveProxyDialog.routesAll')}</p>}
      {hostnames?.length === 0 && <p>{t('RemoveProxyDialog.routesNone')}</p>}
      {hostnames && hostnames.length > 0 && (
        <>
          <p>{t('RemoveProxyDialog.routes')}</p>
          <ul className="domains__removed">
            {hostnames.map((name) => (
              <li key={name}>{name}</li>
            ))}
          </ul>
        </>
      )}
      <p>{t('RemoveProxyDialog.deleted')}</p>
      <p>{t('RemoveProxyDialog.kept')}</p>
    </ConfirmDialog>
  )
}
